# Doctor Appointments (Local Wi-Fi Sync Edition)

An offline-first Kotlin Android app for tracking shared doctor appointments with **zero cloud services, zero Firebase, and zero Room**. All phones on the same Wi-Fi network discover each other automatically and merge updates peer-to-peer.

## Features

- **6-column Table View & Card View**: Toggle smoothly between a scrollable 6-column table (`Date`, `Time`, `Place`, `Patient`, `Instructions`, `Doctor`) and Material 3 cards.
- **Search & Filters**: Search across all 6 columns and filter by `All`, `Upcoming`, `Today`, or `Past`.
- **Full CRUD + Tombstone Sync**: Add, edit, and delete appointments with floating action button and date/time pickers. Deletions are stored as tombstones so they propagate cleanly to other phones on the same Wi-Fi.
- **100% Cloud-Free Auto-Sync**:
  - Peer discovery via Android `NsdManager` (mDNS/DNS-SD, service type `_docappt._tcp.`)
  - Embedded **Ktor 3.0.3 CIO** HTTP server/client exchanging JSON over local Wi-Fi
  - Timestamp + device ID conflict resolution (`updatedAt`, then `updatedByDeviceId`)
  - Constant-time shared **Household PIN** header check (`X-Household-Pin`)
  - Automatically syncs on app open, immediately after local edits/deletes, when joining Wi-Fi (`ConnectivityManager.NetworkCallback`), and periodically via `WorkManager` (`NetworkType.UNMETERED`)
  - Safe for Android 12 (Pixel 3) through Android 15 (`minSdk 26`, `compileSdk 35`, `targetSdk 35`) — holds `MulticastLock`, serializes pre-API-34 `resolveService()`, and isolates API 34+ `ServiceInfoCallback`.
- **Local Notifications & Pinned Summary**:
  - Scheduled reminders via `AlarmManager` at **24 hours**, **2 hours**, **30 minutes**, and **exact appointment time** (with safe fallback if exact alarms are not enabled)
  - Reboot rescheduling via `BootReceiver`
  - Toggleable **expandable pinned summary notification** showing up to 5 upcoming visits in the notification shade
- **Lightweight Storage**: Stored locally in `SharedPreferences` as JSON (no Room database required).

## Build Instructions

### Option 1: GitHub Actions (Recommended)
1. Push this project to a GitHub repository (branch `main` or `master`).
2. Open the **Actions** tab — the included `.github/workflows/android-ci.yml` installs JDK 17, Android SDK 35, and Gradle 8.9, runs `gradle assembleDebug --no-daemon`, and uploads `DoctorAppointments-debug-apk`.
3. Download and sideload `app-debug.apk` on each phone.

*(Note: Because `gradle-wrapper.jar` is a binary excluded from generated archives, the GitHub Actions workflow uses `gradle/actions/setup-gradle@v4` with `gradle-version: "8.9"` directly.)*

### Option 2: Android Studio
1. Open the `DoctorAppointments` folder in Android Studio.
2. Let Android Studio sync Gradle 8.9 with JDK 17 (if prompted, allow it to generate the Gradle wrapper or point to Gradle 8.9).
3. Build & Run (`Shift+F10`).

## Quick Wi-Fi Sync Setup

1. Connect all phones to the **same main Wi-Fi SSID** (guest Wi-Fi networks often enable client/AP isolation that blocks phone-to-phone traffic).
2. Open **Wi-Fi sync settings** (tap the top Wi-Fi banner or overflow menu).
3. Default PIN is `123456` for quick testing — **change it to your own shared private PIN** on every phone.
4. Keep **Automatic date & time** enabled on all phones so last-write-wins timestamps stay aligned.
5. Add or edit an appointment on Phone A — Phone B automatically merges the update, refreshes the table/card view, reschedules reminder alarms, and updates its pinned notification.

## Excel Export & In-App File Sharing

- **Native `.xlsx` Workbook (`AppointmentExcelExporter.kt`)**: Zero extra Gradle dependencies (pure-Kotlin OOXML via `ZipOutputStream`).
  - **Appointments** sheet: `Date`, `Time`, `Place`, `Patient`, `Instructions`, `Doctor`, `Reminders`, `Status`, `Last Updated` + frozen header, AutoFilter, and live `COUNTA` total row.
  - **Summary** sheet: live `COUNTA`/`COUNTIF` metrics (`Total`, `Upcoming`, `Today`, `Past`) plus `Appointments by Doctor` and `Appointments by Patient` breakdowns.
- **File Sharing & Export Manager (`FileShareHelper.kt`)**: Tap the **Share** icon in the top toolbar to:
  1. Download `.xlsx` straight to `Downloads/DoctorAppointments/` (no storage permission prompt on Android 10–15).
  2. Share the current schedule immediately via Android's share sheet (`FileProvider`).
  3. Save As to any folder or Google Drive (Storage Access Framework).
  4. Manage, open, delete, or share all previously saved exports.
  5. Pick any file from the device to share.
