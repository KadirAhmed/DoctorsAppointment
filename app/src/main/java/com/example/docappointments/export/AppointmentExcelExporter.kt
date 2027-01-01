package com.example.docappointments.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.docappointments.model.DoctorAppointment
import com.example.docappointments.ui.DateTimeUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Dependency-free native Excel (.xlsx) generator for Doctor Appointments.
 * Builds a valid OOXML workbook using java.util.zip.ZipOutputStream:
 *   Sheet 1: Appointments (6 core columns + Reminders, Status, Last Updated + Total row)
 *   Sheet 2: Summary (live COUNTA/COUNTIF formulas + Doctor & Patient breakdowns)
 */
object AppointmentExcelExporter {

    const val MIME_XLSX =
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val DOWNLOAD_SUBFOLDER = "DoctorAppointments"

    data class ExportResult(
        val uri: Uri,
        val fileName: String,
        val displayLocation: String,
        val sizeBytes: Long,
        val mimeType: String = MIME_XLSX
    )

    fun buildFileName(now: Date = Date()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        return "DoctorAppointments_$stamp.xlsx"
    }

    /**
     * Saves the workbook to Downloads/DoctorAppointments/ using MediaStore on API 29+
     * (no storage permission required on Android 10-15, including Pixel 3 on Android 12).
     * Falls back to legacy public Downloads + FileProvider on API 26-28.
     */
    fun saveToDownloads(
        context: Context,
        appointments: List<DoctorAppointment>
    ): ExportResult {
        val fileName = buildFileName()
        val bytes = buildWorkbookBytes(appointments)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, MIME_XLSX)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUBFOLDER/"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create MediaStore entry in Downloads.")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("Could not open output stream for $fileName.")

                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }

            ExportResult(
                uri = uri,
                fileName = fileName,
                displayLocation = "Downloads/$DOWNLOAD_SUBFOLDER/$fileName",
                sizeBytes = bytes.size.toLong()
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DOWNLOAD_SUBFOLDER
            )
            if (!dir.exists() && !dir.mkdirs()) {
                throw IllegalStateException("Could not create folder ${dir.absolutePath}.")
            }
            val file = File(dir, fileName)
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            ExportResult(
                uri = uri,
                fileName = fileName,
                displayLocation = "Downloads/$DOWNLOAD_SUBFOLDER/$fileName",
                sizeBytes = bytes.size.toLong()
            )
        }
    }

    /**
     * Writes the workbook into cacheDir/exports/ and returns a FileProvider URI for instant sharing.
     */
    fun exportToCache(
        context: Context,
        appointments: List<DoctorAppointment>
    ): ExportResult {
        val fileName = buildFileName()
        val bytes = buildWorkbookBytes(appointments)
        val dir = File(context.cacheDir, "exports")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        // Keep cache tidy by keeping at most the 5 most recent temporary files
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }

        val file = File(dir, fileName)
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return ExportResult(
            uri = uri,
            fileName = fileName,
            displayLocation = fileName,
            sizeBytes = bytes.size.toLong()
        )
    }

    /**
     * Writes the workbook directly to a SAF CreateDocument URI (Drive, custom folder, etc.).
     */
    fun writeToUri(
        context: Context,
        uri: Uri,
        appointments: List<DoctorAppointment>
    ): Long {
        val bytes = buildWorkbookBytes(appointments)
        val out: OutputStream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Could not open selected destination for writing.")
        out.use {
            it.write(bytes)
            it.flush()
        }
        return bytes.size.toLong()
    }

    fun buildWorkbookBytes(appointments: List<DoctorAppointment>): ByteArray {
        val sorted = appointments
            .filter { !it.isDeleted }
            .sortedWith(compareBy({ it.date }, { it.time }, { it.patient.lowercase(Locale.US) }))

        val today = LocalDate.now()
        val generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            writeZipEntry(zip, "[Content_Types].xml", contentTypesXml())
            writeZipEntry(zip, "_rels/.rels", rootRelsXml())
            writeZipEntry(zip, "xl/workbook.xml", workbookXml())
            writeZipEntry(zip, "xl/_rels/workbook.xml.rels", workbookRelsXml())
            writeZipEntry(zip, "xl/styles.xml", stylesXml())
            writeZipEntry(zip, "xl/worksheets/sheet1.xml", buildAppointmentsSheetXml(sorted, today))
            writeZipEntry(zip, "xl/worksheets/sheet2.xml", buildSummarySheetXml(sorted, today, generatedAt))
        }
        return baos.toByteArray()
    }

    private fun writeZipEntry(zip: ZipOutputStream, entryName: String, content: String) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun contentTypesXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
    <Default Extension="xml" ContentType="application/xml"/>
    <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
    <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
    <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
    <Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>"""

    private fun rootRelsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    private fun workbookXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
    <sheets>
        <sheet name="Appointments" sheetId="1" r:id="rId1"/>
        <sheet name="Summary" sheetId="2" r:id="rId2"/>
    </sheets>
</workbook>"""

    private fun workbookRelsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
    <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
    <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

    /**
     * Style indices (cellXfs):
     * 0 = Default
     * 1 = Header (teal #006A6A bg, white bold text, centered)
     * 2 = Even row text (white bg, wrap)
     * 3 = Odd row text (zebra #EDF4F4 bg, wrap)
     * 4 = Even row date (dd/MM/yyyy)
     * 5 = Odd row date (dd/MM/yyyy)
     * 6 = Even row centered text (Time / Status)
     * 7 = Odd row centered text (Time / Status)
     * 8 = Total row label (bold, #E0EFEF bg)
     * 9 = Total row count (bold integer, #E0EFEF bg)
     * 10 = Summary Title (bold 14pt teal)
     * 11 = Summary Subtitle (italic grey)
     * 12 = Summary Section Header (teal #006A6A bg, white bold, left)
     * 13 = Summary Label (bordered text)
     * 14 = Summary Integer Value (bordered right-aligned integer)
     */
    private fun stylesXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
    <numFmts count="1">
        <numFmt numFmtId="164" formatCode="dd/mm/yyyy"/>
    </numFmts>
    <fonts count="6">
        <font><sz val="10"/><name val="Calibri"/><color rgb="FF162626"/></font>
        <font><b/><sz val="10"/><name val="Calibri"/><color rgb="FFFFFFFF"/></font>
        <font><b/><sz val="10"/><name val="Calibri"/><color rgb="FF162626"/></font>
        <font><b/><sz val="14"/><name val="Calibri"/><color rgb="FF006A6A"/></font>
        <font><i/><sz val="9"/><name val="Calibri"/><color rgb="FF546969"/></font>
        <font><b/><sz val="11"/><name val="Calibri"/><color rgb="FFFFFFFF"/></font>
    </fonts>
    <fills count="5">
        <fill><patternFill patternType="none"/></fill>
        <fill><patternFill patternType="gray125"/></fill>
        <fill><patternFill patternType="solid"><fgColor rgb="FF006A6A"/></patternFill></fill>
        <fill><patternFill patternType="solid"><fgColor rgb="FFEDF4F4"/></patternFill></fill>
        <fill><patternFill patternType="solid"><fgColor rgb="FFE0EFEF"/></patternFill></fill>
    </fills>
    <borders count="2">
        <border><left/><right/><top/><bottom/><diagonal/></border>
        <border>
            <left style="thin"><color rgb="FFCFDEDE"/></left>
            <right style="thin"><color rgb="FFCFDEDE"/></right>
            <top style="thin"><color rgb="FFCFDEDE"/></top>
            <bottom style="thin"><color rgb="FFCFDEDE"/></bottom>
            <diagonal/>
        </border>
    </borders>
    <cellStyleXfs count="1">
        <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
    </cellStyleXfs>
    <cellXfs count="15">
        <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
        <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
        <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>
        <xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>
        <xf numFmtId="164" fontId="0" fillId="0" borderId="1" xfId="0" applyNumberFormat="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
        <xf numFmtId="164" fontId="0" fillId="3" borderId="1" xfId="0" applyNumberFormat="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
        <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
        <xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
        <xf numFmtId="0" fontId="2" fillId="4" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center"/></xf>
        <xf numFmtId="3" fontId="2" fillId="4" borderId="1" xfId="0" applyNumberFormat="1" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="right" vertical="center"/></xf>
        <xf numFmtId="0" fontId="3" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1"><alignment vertical="center"/></xf>
        <xf numFmtId="0" fontId="4" fillId="0" borderId="0" xfId="0" applyFont="1" applyAlignment="1"><alignment vertical="center"/></xf>
        <xf numFmtId="0" fontId="5" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="left" vertical="center"/></xf>
        <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="center" wrapText="1"/></xf>
        <xf numFmtId="3" fontId="2" fillId="0" borderId="1" xfId="0" applyNumberFormat="1" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="right" vertical="center"/></xf>
    </cellXfs>
</styleSheet>"""

    private fun buildAppointmentsSheetXml(
        items: List<DoctorAppointment>,
        today: LocalDate
    ): String {
        val lastDataRow = if (items.isEmpty()) 2 else items.size + 1
        val totalRow = items.size + 2
        val sb = StringBuilder(4096)

        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        sb.append("""<sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>""")
        sb.append("""<cols>""")
        sb.append("""<col min="1" max="1" width="14" customWidth="1"/>""") // Date
        sb.append("""<col min="2" max="2" width="10" customWidth="1"/>""") // Time
        sb.append("""<col min="3" max="3" width="24" customWidth="1"/>""") // Place
        sb.append("""<col min="4" max="4" width="18" customWidth="1"/>""") // Patient
        sb.append("""<col min="5" max="5" width="38" customWidth="1"/>""") // Instructions
        sb.append("""<col min="6" max="6" width="22" customWidth="1"/>""") // Doctor
        sb.append("""<col min="7" max="7" width="20" customWidth="1"/>""") // Reminders
        sb.append("""<col min="8" max="8" width="13" customWidth="1"/>""") // Status
        sb.append("""<col min="9" max="9" width="20" customWidth="1"/>""") // Last Updated
        sb.append("""</cols>""")
        sb.append("""<sheetData>""")

        val headers = listOf(
            "Date",
            "Time",
            "Place",
            "Patient",
            "Instructions",
            "Doctor",
            "Reminders",
            "Status",
            "Last Updated"
        )
        sb.append("""<row r="1" ht="24" customHeight="1">""")
        headers.forEachIndexed { idx, label ->
            val col = ('A' + idx)
            sb.append(cellStr("${col}1", label, 1))
        }
        sb.append("""</row>""")

        items.forEachIndexed { index, appt ->
            val r = index + 2
            val isOdd = (index % 2 == 1)
            val sTxt = if (isOdd) 3 else 2
            val sDate = if (isOdd) 5 else 4
            val sCenter = if (isOdd) 7 else 6

            val parsedDate = DateTimeUtils.parseDate(appt.date)
            val dateCell = if (parsedDate != null) {
                cellLong("A$r", toExcelSerialDate(parsedDate), sDate)
            } else {
                cellStr("A$r", appt.date, sCenter)
            }
            val status = statusLabel(appt, today)
            val updatedText = DateTimeUtils.formatSyncTimestamp(appt.updatedAt)

            sb.append("""<row r="$r" ht="22" customHeight="1">""")
            sb.append(dateCell)
            sb.append(cellStr("B$r", appt.time, sCenter))
            sb.append(cellStr("C$r", appt.place, sTxt))
            sb.append(cellStr("D$r", appt.patient, sTxt))
            sb.append(cellStr("E$r", appt.instructions, sTxt))
            sb.append(cellStr("F$r", appt.doctor, sTxt))
            sb.append(cellStr("G$r", appt.reminderSummary(), sCenter))
            sb.append(cellStr("H$r", status, sCenter))
            sb.append(cellStr("I$r", updatedText, sCenter))
            sb.append("""</row>""")
        }

        // Total row
        sb.append("""<row r="$totalRow" ht="22" customHeight="1">""")
        sb.append(cellStr("A$totalRow", "Total Appointments", 8))
        val countCell = if (items.isNotEmpty()) {
            cellFormula("B$totalRow", "COUNTA(A2:A$lastDataRow)", 9)
        } else {
            cellLong("B$totalRow", 0L, 9)
        }
        sb.append(countCell)
        for (col in 'C'..'I') {
            sb.append(cellStr("$col$totalRow", "", 8))
        }
        sb.append("""</row>""")

        sb.append("""</sheetData>""")
        sb.append("""<autoFilter ref="A1:I$lastDataRow"/>""")
        sb.append("""</worksheet>""")
        return sb.toString()
    }

    private fun buildSummarySheetXml(
        items: List<DoctorAppointment>,
        today: LocalDate,
        generatedAt: String
    ): String {
        val lastDataRow = if (items.isEmpty()) 2 else items.size + 1
        val rangeA = "Appointments!\$A\$2:\$A\$$lastDataRow"
        val rangeH = "Appointments!\$H\$2:\$H\$$lastDataRow"
        val hasData = items.isNotEmpty()

        val sb = StringBuilder(2048)
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        sb.append("""<cols>""")
        sb.append("""<col min="1" max="1" width="32" customWidth="1"/>""")
        sb.append("""<col min="2" max="2" width="16" customWidth="1"/>""")
        sb.append("""</cols>""")
        sb.append("""<sheetData>""")

        sb.append("""<row r="1" ht="26" customHeight="1">${cellStr("A1", "Doctor Appointments Summary Report", 10)}</row>""")
        sb.append("""<row r="2" ht="18" customHeight="1">${cellStr("A2", "Generated: $generatedAt  |  Reference Date: $today", 11)}</row>""")
        sb.append("""<row r="4" ht="22" customHeight="1">${cellStr("A4", "Metric", 12)}${cellStr("B4", "Count", 1)}</row>""")

        fun metricRow(rowNum: Int, label: String, formula: String): String {
            val valCell = if (hasData) {
                cellFormula("B$rowNum", formula, 14)
            } else {
                cellLong("B$rowNum", 0L, 14)
            }
            return """<row r="$rowNum" ht="20" customHeight="1">${cellStr("A$rowNum", label, 13)}$valCell</row>"""
        }

        sb.append(metricRow(5, "Total Appointments", "COUNTA($rangeA)"))
        sb.append(metricRow(6, "Upcoming", "COUNTIF($rangeH,\"Upcoming\")"))
        sb.append(metricRow(7, "Today", "COUNTIF($rangeH,\"Today\")"))
        sb.append(metricRow(8, "Past", "COUNTIF($rangeH,\"Past\")"))

        var nextRow = 10
        val byDoctor = items
            .groupBy { it.doctor.trim().ifEmpty { "Unspecified" } }
            .entries
            .sortedByDescending { it.value.size }

        sb.append("""<row r="$nextRow" ht="22" customHeight="1">${cellStr("A$nextRow", "Appointments by Doctor", 12)}${cellStr("B$nextRow", "Count", 1)}</row>""")
        nextRow++
        if (byDoctor.isEmpty()) {
            sb.append("""<row r="$nextRow" ht="20" customHeight="1">${cellStr("A$nextRow", "None yet", 13)}${cellLong("B$nextRow", 0L, 14)}</row>""")
            nextRow++
        } else {
            for ((doctor, list) in byDoctor) {
                sb.append("""<row r="$nextRow" ht="20" customHeight="1">${cellStr("A$nextRow", doctor, 13)}${cellLong("B$nextRow", list.size.toLong(), 14)}</row>""")
                nextRow++
            }
        }

        nextRow++
        val byPatient = items
            .groupBy { it.patient.trim().ifEmpty { "Unspecified" } }
            .entries
            .sortedByDescending { it.value.size }

        sb.append("""<row r="$nextRow" ht="22" customHeight="1">${cellStr("A$nextRow", "Appointments by Patient", 12)}${cellStr("B$nextRow", "Count", 1)}</row>""")
        nextRow++
        if (byPatient.isEmpty()) {
            sb.append("""<row r="$nextRow" ht="20" customHeight="1">${cellStr("A$nextRow", "None yet", 13)}${cellLong("B$nextRow", 0L, 14)}</row>""")
        } else {
            for ((patient, list) in byPatient) {
                sb.append("""<row r="$nextRow" ht="20" customHeight="1">${cellStr("A$nextRow", patient, 13)}${cellLong("B$nextRow", list.size.toLong(), 14)}</row>""")
                nextRow++
            }
        }

        sb.append("""</sheetData>""")
        sb.append("""</worksheet>""")
        return sb.toString()
    }

    private fun statusLabel(appt: DoctorAppointment, today: LocalDate): String {
        val parsed = DateTimeUtils.parseDate(appt.date) ?: return "Scheduled"
        return when {
            parsed == today -> "Today"
            DateTimeUtils.isPast(appt) -> "Past"
            else -> "Upcoming"
        }
    }

    private fun toExcelSerialDate(date: LocalDate): Long {
        // Excel epoch: 1899-12-30 accounts for Excel's 1900 leap-year bug
        return ChronoUnit.DAYS.between(LocalDate.of(1899, 12, 30), date)
    }

    private fun cellStr(ref: String, value: String, style: Int): String =
        """<c r="$ref" s="$style" t="inlineStr"><is><t xml:space="preserve">${escapeXmlText(value)}</t></is></c>"""

    private fun cellLong(ref: String, value: Long, style: Int): String =
        """<c r="$ref" s="$style"><v>$value</v></c>"""

    private fun cellFormula(ref: String, formula: String, style: Int): String =
        """<c r="$ref" s="$style"><f>${escapeXmlText(formula)}</f></c>"""

    private fun escapeXmlText(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            val code = ch.code
            if (ch == '\t' || ch == '\n' || ch == '\r' || code in 0x20..0xD7FF || code in 0xE000..0xFFFD) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    '\'' -> sb.append("&apos;")
                    else -> sb.append(ch)
                }
            }
        }
        return sb.toString()
    }
}
