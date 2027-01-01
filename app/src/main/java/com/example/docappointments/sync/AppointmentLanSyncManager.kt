package com.example.docappointments.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.docappointments.data.AppointmentStore
import com.example.docappointments.model.DoctorAppointment
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class SyncStatus(
    val isEnabled: Boolean = true,
    val isOnWifi: Boolean = false,
    val isRunning: Boolean = false,
    val peerCount: Int = 0,
    val lastSyncEpochMs: Long = 0L,
    val statusText: String = "Idle"
)

/**
 * 100% cloud-free peer-to-peer Wi-Fi sync manager using Android NsdManager (mDNS/DNS-SD)
 * and an embedded Ktor CIO HTTP server. Every phone on the same Wi-Fi acts as an equal peer.
 */
class AppointmentLanSyncManager(
    context: Context,
    private val store: AppointmentStore,
    private val onDataChanged: (List<DoctorAppointment>) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val multicastLock = wifiManager.createMulticastLock("DocAppointmentsMdns").apply {
        setReferenceCounted(false)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val peers = ConcurrentHashMap<String, Pair<InetAddress, Int>>()

    // Service name <= 63 bytes for DNS-SD compliance
    private val serviceType = "_docappt._tcp."
    private val servicePrefix = "DocAppt-${store.deviceId.take(8)}"

    private val resolveLock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolving = false

    private val lifecycleLock = Any()
    private var isForegroundActive = false
    private val backgroundLeases = AtomicInteger(0)
    private val isNetworkCallbackRegistered = AtomicBoolean(false)

    private var server: EmbeddedServer<*, *>? = null
    private var client: HttpClient? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var api34Callbacks: Any? = null // Held as Any for safe class loading on API < 34

    private val _status = MutableStateFlow(
        SyncStatus(
            isEnabled = store.isLanSyncEnabled,
            isOnWifi = isCurrentlyOnWifi(),
            lastSyncEpochMs = store.lastSyncTimeMs,
            statusText = if (store.isLanSyncEnabled) "Waiting for Wi-Fi" else "Sync disabled"
        )
    )
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            _status.update { it.copy(isOnWifi = true) }
            if (store.isLanSyncEnabled && hasActiveInterest()) {
                scope.launch { startInternal() }
            }
        }

        override fun onLost(network: Network) {
            val stillOnWifi = isCurrentlyOnWifi()
            _status.update {
                it.copy(
                    isOnWifi = stillOnWifi,
                    statusText = if (stillOnWifi) it.statusText else "Waiting for Wi-Fi"
                )
            }
            if (!stillOnWifi) {
                scope.launch { stopInternal() }
            }
        }
    }

    fun registerWifiWatcher() {
        if (!isNetworkCallbackRegistered.compareAndSet(false, true)) return
        // Intentionally NOT requiring NET_CAPABILITY_INTERNET so LAN-only routers work too
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching { connectivityManager.registerNetworkCallback(request, wifiCallback) }
    }

    fun onForegroundStarted() {
        registerWifiWatcher()
        synchronized(lifecycleLock) { isForegroundActive = true }
        refreshFromSettings()
    }

    fun onForegroundStopped() {
        synchronized(lifecycleLock) { isForegroundActive = false }
        if (!hasActiveInterest()) {
            scope.launch { stopInternal() }
        }
    }

    fun refreshFromSettings() {
        val enabled = store.isLanSyncEnabled
        val onWifi = isCurrentlyOnWifi()
        _status.update { it.copy(isEnabled = enabled, isOnWifi = onWifi) }

        if (!enabled) {
            _status.update { it.copy(statusText = "Sync disabled", peerCount = 0) }
            scope.launch { stopInternal() }
        } else if (!onWifi) {
            _status.update { it.copy(statusText = "Waiting for Wi-Fi", peerCount = 0) }
            scope.launch { stopInternal() }
        } else if (hasActiveInterest()) {
            scope.launch {
                startInternal()
                pushUpdatesToAllPeers()
            }
        }
    }

    /** Call immediately after any local add, edit, or soft-delete. */
    fun pushUpdatesToAllPeers() {
        if (!store.isLanSyncEnabled || !isCurrentlyOnWifi()) return
        scope.launch {
            if (server == null) startInternal()
            val snapshot = peers.values.toList()
            if (snapshot.isEmpty()) {
                _status.update { it.copy(statusText = "Searching Wi-Fi peers…") }
                return@launch
            }
            snapshot.forEach { (host, port) -> syncWithPeer(host, port) }
        }
    }

    /** Used by WorkManager to briefly discover peers and exchange changes on unmetered Wi-Fi. */
    suspend fun runBackgroundSyncBurst(durationMs: Long = 8_000L) {
        if (!store.isLanSyncEnabled || !isCurrentlyOnWifi()) return
        backgroundLeases.incrementAndGet()
        try {
            startInternal()
            delay(durationMs)
            val snapshot = peers.values.toList()
            snapshot.forEach { (host, port) -> syncWithPeer(host, port) }
            delay(1_500L)
        } finally {
            backgroundLeases.decrementAndGet()
            if (!hasActiveInterest()) {
                stopInternal()
            }
        }
    }

    private fun hasActiveInterest(): Boolean = synchronized(lifecycleLock) {
        isForegroundActive || backgroundLeases.get() > 0
    }

    private fun isCurrentlyOnWifi(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun startInternal() {
        if (!store.isLanSyncEnabled) return
        if (!isCurrentlyOnWifi()) {
            _status.update { it.copy(isOnWifi = false, isRunning = false, statusText = "Waiting for Wi-Fi") }
            return
        }

        synchronized(lifecycleLock) {
            if (server != null) return
        }

        val port = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(8765)
        val newClient = HttpClient(ClientCIO) {
            engine {
                requestTimeout = 8_000
            }
        }

        val startedServer = runCatching {
            embeddedServer(ServerCIO, port = port, host = "0.0.0.0") {
                routing {
                    get("/ping") {
                        val payload = JSONObject()
                            .put("app", "docappointments")
                            .put("device", store.deviceId.take(8))
                            .toString()
                        call.respondText(payload, ContentType.Application.Json)
                    }

                    post("/sync") {
                        val expectedPin = store.householdPin
                        val providedPin = call.request.headers[HEADER_PIN] ?: ""
                        if (expectedPin.isBlank() || !constantTimeEquals(expectedPin, providedPin)) {
                            call.respond(HttpStatusCode.Unauthorized, "Invalid household PIN")
                            return@post
                        }

                        val incoming = runCatching {
                            AppointmentStore.fromJson(call.receiveText())
                        }.getOrElse {
                            call.respond(HttpStatusCode.BadRequest, "Malformed JSON")
                            return@post
                        }

                        val (changed, merged) = store.mergeAndSave(incoming)
                        val now = System.currentTimeMillis()
                        store.lastSyncTimeMs = now

                        if (changed) {
                            onDataChanged(merged)
                        }

                        _status.update {
                            it.copy(
                                lastSyncEpochMs = now,
                                statusText = if (changed) "Updated from Wi-Fi peer" else "Synced (up to date)"
                            )
                        }

                        call.respondText(
                            AppointmentStore.toJson(merged),
                            ContentType.Application.Json
                        )
                    }
                }
            }.start(wait = false)
        }.getOrNull()

        if (startedServer == null) {
            newClient.close()
            _status.update { it.copy(isRunning = false, statusText = "Failed to start local server") }
            return
        }

        synchronized(lifecycleLock) {
            client = newClient
            server = startedServer
        }

        _status.update {
            it.copy(isRunning = true, isOnWifi = true, statusText = "Searching Wi-Fi peers…")
        }

        registerService(port)
        startDiscovery()
    }

    private fun stopInternal() {
        val serverToStop: EmbeddedServer<*, *>?
        val clientToClose: HttpClient?
        val discListener: NsdManager.DiscoveryListener?
        val regListener: NsdManager.RegistrationListener?
        val savedApi34Callbacks: Any?

        synchronized(lifecycleLock) {
            serverToStop = server
            clientToClose = client
            discListener = discoveryListener
            regListener = registrationListener
            savedApi34Callbacks = api34Callbacks
            server = null
            client = null
            discoveryListener = null
            registrationListener = null
            api34Callbacks = null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && savedApi34Callbacks != null) {
            Api34NsdHelper.unregisterAll(nsdManager, savedApi34Callbacks)
        }

        synchronized(resolveLock) {
            resolveQueue.clear()
            isResolving = false
        }

        discListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        regListener?.let { runCatching { nsdManager.unregisterService(it) } }

        runCatching {
            if (multicastLock.isHeld) multicastLock.release()
        }

        peers.clear()
        runCatching { clientToClose?.close() }
        runCatching { serverToStop?.stop(300, 800) }

        _status.update {
            it.copy(
                isRunning = false,
                peerCount = 0,
                statusText = when {
                    !store.isLanSyncEnabled -> "Sync disabled"
                    !isCurrentlyOnWifi() -> "Waiting for Wi-Fi"
                    else -> "Paused"
                }
            )
        }
    }

    private fun registerService(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = servicePrefix
            serviceType = this@AppointmentLanSyncManager.serviceType
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        synchronized(lifecycleLock) { registrationListener = listener }
        runCatching { nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun startDiscovery() {
        runCatching {
            if (!multicastLock.isHeld) multicastLock.acquire()
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.trimEnd('.') != serviceType.trimEnd('.')) return
                if (service.serviceName.startsWith(servicePrefix)) return
                resolvePeer(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                peers.remove(service.serviceName)
                updatePeerStatus()
            }

            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _status.update { it.copy(statusText = "Discovery failed (code $errorCode)") }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        synchronized(lifecycleLock) { discoveryListener = listener }
        runCatching { nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun resolvePeer(service: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val holder = synchronized(lifecycleLock) {
                (api34Callbacks as? Api34NsdHelper.CallbackHolder)
                    ?: Api34NsdHelper.CallbackHolder().also { api34Callbacks = it }
            }
            Api34NsdHelper.registerCallback(
                nsdManager = nsdManager,
                service = service,
                holder = holder,
                onResolved = { host, port ->
                    peers[service.serviceName] = host to port
                    updatePeerStatus()
                    syncWithPeer(host, port)
                },
                onLost = {
                    peers.remove(service.serviceName)
                    updatePeerStatus()
                }
            )
        } else {
            synchronized(resolveLock) {
                resolveQueue.addLast(service)
                if (!isResolving) processNextResolve()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun processNextResolve() {
        val next = synchronized(resolveLock) {
            val item = resolveQueue.removeFirstOrNull()
            isResolving = item != null
            item
        } ?: return

        runCatching {
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host
                    if (host != null) {
                        peers[info.serviceName] = host to info.port
                        updatePeerStatus()
                        syncWithPeer(host, info.port)
                    }
                    processNextResolve()
                }

                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    processNextResolve()
                }
            })
        }.onFailure {
            processNextResolve()
        }
    }

    private fun updatePeerStatus() {
        val count = peers.size
        _status.update {
            it.copy(
                peerCount = count,
                statusText = if (count > 0) {
                    "Connected to $count Wi-Fi peer${if (count == 1) "" else "s"}"
                } else {
                    "Searching Wi-Fi peers…"
                }
            )
        }
    }

    private fun syncWithPeer(host: InetAddress, port: Int) {
        val http = synchronized(lifecycleLock) { client } ?: return
        val pin = store.householdPin
        if (pin.isBlank()) {
            _status.update { it.copy(statusText = "Set a household PIN in Sync Settings") }
            return
        }

        scope.launch {
            runCatching {
                val ip = host.hostAddress ?: return@launch
                val urlHost = if (ip.contains(':')) "[$ip]" else ip
                val response = http.post("http://$urlHost:$port/sync") {
                    header(HEADER_PIN, pin)
                    contentType(ContentType.Application.Json)
                    setBody(AppointmentStore.toJson(store.loadAllIncludingDeleted()))
                }
                when (response.status) {
                    HttpStatusCode.OK -> {
                        val remoteMerged = AppointmentStore.fromJson(response.bodyAsText())
                        val (changed, localMerged) = store.mergeAndSave(remoteMerged)
                        val now = System.currentTimeMillis()
                        store.lastSyncTimeMs = now

                        if (changed) {
                            onDataChanged(localMerged)
                        }
                        _status.update {
                            it.copy(
                                lastSyncEpochMs = now,
                                statusText = if (changed) "Synced new changes" else "Synced (up to date)"
                            )
                        }
                    }
                    HttpStatusCode.Unauthorized -> {
                        _status.update { it.copy(statusText = "PIN mismatch with Wi-Fi peer") }
                    }
                    else -> {
                        _status.update { it.copy(statusText = "Peer returned ${response.status.value}") }
                    }
                }
            }.onFailure {
                _status.update { it.copy(statusText = "Waiting for peer response…") }
            }
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val bytesA = a.toByteArray(StandardCharsets.UTF_8)
        val bytesB = b.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(bytesA, bytesB)
    }

    /** Isolated helper so API-34 classes are never resolved on older phones like Pixel 3 (Android 12). */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34NsdHelper {
        class CallbackHolder {
            val callbacks = mutableListOf<NsdManager.ServiceInfoCallback>()
        }

        fun registerCallback(
            nsdManager: NsdManager,
            service: NsdServiceInfo,
            holder: CallbackHolder,
            onResolved: (InetAddress, Int) -> Unit,
            onLost: () -> Unit
        ) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val host = info.hostAddresses.firstOrNull { it is Inet4Address }
                        ?: info.hostAddresses.firstOrNull { !it.isLinkLocalAddress }
                        ?: return
                    onResolved(host, info.port)
                }

                override fun onServiceLost() {
                    onLost()
                }

                override fun onServiceInfoCallbackUnregistered() {}
            }
            synchronized(holder.callbacks) { holder.callbacks.add(cb) }
            runCatching {
                nsdManager.registerServiceInfoCallback(service, { it.run() }, cb)
            }
        }

        fun unregisterAll(nsdManager: NsdManager, rawHolder: Any) {
            val holder = rawHolder as? CallbackHolder ?: return
            synchronized(holder.callbacks) {
                holder.callbacks.forEach {
                    runCatching { nsdManager.unregisterServiceInfoCallback(it) }
                }
                holder.callbacks.clear()
            }
        }
    }

    companion object {
        private const val HEADER_PIN = "X-Household-Pin"
    }
}
