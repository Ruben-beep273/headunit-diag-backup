package com.headunit.diagbackup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class BackupResult(
    val zipFile: File,
    val zipSizeBytes: Long,
    val includedPackages: Int,
    val includedOatFiles: Int,
    val skippedDueToCap: Int
)

object BackupEngine {

    const val BACKUP_FILENAME = "headunit_backup.zip"
    private const val MAX_TOTAL_BYTES = 150L * 1024L * 1024L // 150 MB cap
    private const val COPY_BUFFER_SIZE = 64 * 1024

    private val MATCH_KEYWORDS = listOf(
        "setting",
        "carset",
        "factory",
        "engineer",
        "zlink",
        "tlink"
    )

    fun getBackupFile(context: Context): File = File(context.cacheDir, BACKUP_FILENAME)

    suspend fun createBackupZip(
        context: Context,
        onLog: (String) -> Unit
    ): BackupResult = withContext(Dispatchers.IO) {
        onLog("=== Starting diagnostic backup ===")

        val deviceInfoText = collectDeviceInfo(context, onLog)
        val getpropText = collectGetprop(onLog)
        val installedApps = queryInstalledApplications(context, onLog)
        val packagesText = buildPackagesList(installedApps)

        val matchedApps = filterAndPrioritizePackages(installedApps)
        onLog("Matched ${matchedApps.size} priority package(s) out of ${installedApps.size} installed.")

        val targetFile = getBackupFile(context)
        val tempFile = File(context.cacheDir, "$BACKUP_FILENAME.tmp")
        if (tempFile.exists()) {
            try {
                tempFile.delete()
            } catch (_: Throwable) {
            }
        }

        var payloadBytesAdded = 0L
        var includedPackages = 0
        var includedOatFiles = 0
        var skippedDueToCap = 0
        val buffer = ByteArray(COPY_BUFFER_SIZE)

        ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile), COPY_BUFFER_SIZE)).use { zipOut ->
            zipOut.setLevel(Deflater.DEFAULT_COMPRESSION)

            payloadBytesAdded += writeTextEntry(zipOut, "device_info.txt", deviceInfoText)
            onLog("+ device_info.txt (${formatBytes(deviceInfoText.toByteArray(Charsets.UTF_8).size.toLong())})")

            payloadBytesAdded += writeTextEntry(zipOut, "getprop.txt", getpropText)
            onLog("+ getprop.txt (${formatBytes(getpropText.toByteArray(Charsets.UTF_8).size.toLong())})")

            payloadBytesAdded += writeTextEntry(zipOut, "packages.txt", packagesText)
            onLog("+ packages.txt (${formatBytes(packagesText.toByteArray(Charsets.UTF_8).size.toLong())})")

            val usedEntryNames = HashSet<String>().apply {
                add("device_info.txt")
                add("getprop.txt")
                add("packages.txt")
            }

            for (app in matchedApps) {
                val pkg = app.packageName ?: continue
                val sourcePath = app.sourceDir
                if (sourcePath.isNullOrBlank()) {
                    onLog("! $pkg | skipped: no sourceDir")
                    continue
                }

                val apkFile = File(sourcePath)
                val apkLength = try {
                    if (!apkFile.exists() || !apkFile.isFile) {
                        onLog("! $pkg | APK missing: $sourcePath")
                        continue
                    }
                    if (!apkFile.canRead()) {
                        onLog("! $pkg | APK unreadable (permission denied): $sourcePath")
                        continue
                    }
                    apkFile.length()
                } catch (e: Throwable) {
                    onLog("! $pkg | APK access error: ${e.message}")
                    continue
                }

                if (payloadBytesAdded + apkLength > MAX_TOTAL_BYTES) {
                    skippedDueToCap++
                    onLog("- $pkg | SKIPPED (150 MB cap reached; APK=${formatBytes(apkLength)}, used=${formatBytes(payloadBytesAdded)})")
                    continue
                }

                val apkEntryName = uniqueEntryName(usedEntryNames, "packages/$pkg/${apkFile.name}")
                val apkCopied = copyFileToZip(zipOut, apkFile, apkEntryName, buffer)
                if (apkCopied < 0L) {
                    onLog("! $pkg | APK copy failed: $sourcePath")
                    continue
                }
                payloadBytesAdded += apkCopied
                includedPackages++

                // Inspect sibling oat/ directory for readable .vdex / .odex files
                val oatSummary = collectAndZipOatFiles(
                    zipOut = zipOut,
                    pkg = pkg,
                    apkFile = apkFile,
                    usedEntryNames = usedEntryNames,
                    buffer = buffer,
                    currentPayloadBytes = payloadBytesAdded,
                    onBytesAdded = { added -> payloadBytesAdded += added },
                    onOatIncluded = { includedOatFiles++ },
                    onCapSkipped = { skippedDueToCap++ }
                )

                onLog("+ $pkg | APK: ${formatBytes(apkCopied)} | $oatSummary")
            }
        }

        // Atomically replace target ZIP
        try {
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
        } catch (e: Throwable) {
            onLog("! Failed to finalize ZIP rename: ${e.message}")
            throw e
        }

        val finalSize = targetFile.length()
        onLog("=== Backup complete ===")
        onLog("ZIP: ${targetFile.absolutePath}")
        onLog("Included: $includedPackages APK(s), $includedOatFiles oat file(s), $skippedDueToCap skipped (cap)")
        onLog("Final ZIP size: ${formatBytes(finalSize)} ($finalSize bytes)")

        BackupResult(
            zipFile = targetFile,
            zipSizeBytes = finalSize,
            includedPackages = includedPackages,
            includedOatFiles = includedOatFiles,
            skippedDueToCap = skippedDueToCap
        )
    }

    private fun collectDeviceInfo(context: Context, onLog: (String) -> Unit): String {
        val sb = StringBuilder()
        try {
            val now = Date()
            val tz = TimeZone.getDefault()
            val localFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z (z)", Locale.US).apply {
                timeZone = tz
            }
            val utcFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            sb.appendLine("=== DATE / TIME / TIMEZONE ===")
            sb.appendLine("Local Time: ${localFmt.format(now)}")
            sb.appendLine("UTC Time:   ${utcFmt.format(now)}")
            sb.appendLine("Epoch ms:   ${now.time}")
            sb.appendLine("Timezone:   ${tz.id} (${tz.displayName}, rawOffset=${tz.rawOffset / 60000} min)")
            sb.appendLine()

            sb.appendLine("=== DISPLAY METRICS ===")
            val resMetrics = context.resources.displayMetrics
            sb.appendLine("Resources DisplayMetrics:")
            sb.appendLine("  widthPixels:   ${resMetrics.widthPixels}")
            sb.appendLine("  heightPixels:  ${resMetrics.heightPixels}")
            sb.appendLine("  densityDpi:    ${resMetrics.densityDpi}")
            sb.appendLine("  density:       ${resMetrics.density}")
            sb.appendLine("  scaledDensity: ${resMetrics.scaledDensity}")
            sb.appendLine("  xdpi / ydpi:   ${resMetrics.xdpi} / ${resMetrics.ydpi}")

            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val realMetrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.getRealMetrics(realMetrics)
                if (realMetrics.widthPixels > 0 && realMetrics.heightPixels > 0) {
                    sb.appendLine("Real DisplayMetrics:")
                    sb.appendLine("  widthPixels:   ${realMetrics.widthPixels}")
                    sb.appendLine("  heightPixels:  ${realMetrics.heightPixels}")
                    sb.appendLine("  densityDpi:    ${realMetrics.densityDpi}")
                    sb.appendLine("  density:       ${realMetrics.density}")
                }
            } catch (e: Throwable) {
                sb.appendLine("Real DisplayMetrics error: ${e.message}")
            }
            sb.appendLine()

            sb.appendLine("=== ANDROID BUILD INFO ===")
            sb.appendLine("MANUFACTURER:   ${Build.MANUFACTURER}")
            sb.appendLine("BRAND:          ${Build.BRAND}")
            sb.appendLine("MODEL:          ${Build.MODEL}")
            sb.appendLine("DEVICE:         ${Build.DEVICE}")
            sb.appendLine("PRODUCT:        ${Build.PRODUCT}")
            sb.appendLine("BOARD:          ${Build.BOARD}")
            sb.appendLine("HARDWARE:       ${Build.HARDWARE}")
            sb.appendLine("BOOTLOADER:     ${Build.BOOTLOADER}")
            sb.appendLine("DISPLAY:        ${Build.DISPLAY}")
            sb.appendLine("ID:             ${Build.ID}")
            sb.appendLine("FINGERPRINT:    ${Build.FINGERPRINT}")
            sb.appendLine("HOST:           ${Build.HOST}")
            sb.appendLine("USER:           ${Build.USER}")
            sb.appendLine("TAGS:           ${Build.TAGS}")
            sb.appendLine("TYPE:           ${Build.TYPE}")
            sb.appendLine("TIME:           ${Build.TIME}")
            sb.appendLine("SUPPORTED_ABIS: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            sb.appendLine("RADIO_VERSION:  ${try { Build.getRadioVersion() ?: "unknown" } catch (_: Throwable) { "unknown" }}")
            sb.appendLine("VERSION.RELEASE:        ${Build.VERSION.RELEASE}")
            sb.appendLine("VERSION.SDK_INT:        ${Build.VERSION.SDK_INT}")
            sb.appendLine("VERSION.INCREMENTAL:    ${Build.VERSION.INCREMENTAL}")
            sb.appendLine("VERSION.CODENAME:       ${Build.VERSION.CODENAME}")
            sb.appendLine("VERSION.SECURITY_PATCH: ${Build.VERSION.SECURITY_PATCH}")
        } catch (e: Throwable) {
            onLog("! Error collecting device_info.txt: ${e.message}")
            sb.appendLine("ERROR: ${e.stackTraceToString()}")
        }
        return sb.toString()
    }

    private fun collectGetprop(onLog: (String) -> Unit): String {
        return try {
            val process = Runtime.getRuntime().exec("getprop")
            val stdout = StringBuilder()
            val stderr = StringBuilder()

            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            stderr.appendLine(line)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            errThread.start()

            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    stdout.appendLine(line)
                }
            }

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                stdout.appendLine("\n[WARN] getprop timed out after 15s")
            }
            errThread.join(1000)

            if (stderr.isNotEmpty()) {
                stdout.appendLine("\n=== STDERR ===")
                stdout.append(stderr)
            }
            val lines = stdout.lines().count { it.isNotBlank() }
            onLog("Captured getprop ($lines lines)")
            stdout.toString()
        } catch (e: Throwable) {
            onLog("! getprop failed: ${e.message}")
            "getprop execution failed: ${e.message}\n"
        }
    }

    private fun queryInstalledApplications(
        context: Context,
        onLog: (String) -> Unit
    ): List<ApplicationInfo> {
        return try {
            val apps = context.packageManager.getInstalledApplications(0)
            apps.sortedBy { it.packageName.orEmpty().lowercase(Locale.US) }
        } catch (e: Throwable) {
            onLog("! Failed to query installed packages: ${e.message}")
            emptyList()
        }
    }

    private fun buildPackagesList(apps: List<ApplicationInfo>): String {
        val sb = StringBuilder()
        sb.appendLine("# Installed Packages (${apps.size})")
        for (app in apps) {
            val pkg = app.packageName ?: "<unknown>"
            val dir = app.sourceDir ?: "<no sourceDir>"
            sb.appendLine("$pkg\t$dir")
        }
        return sb.toString()
    }

    private fun filterAndPrioritizePackages(apps: List<ApplicationInfo>): List<ApplicationInfo> {
        return apps
            .filter { app ->
                val pkg = app.packageName?.lowercase(Locale.US) ?: return@filter false
                pkg == "com.android.settings" || MATCH_KEYWORDS.any { kw -> pkg.contains(kw) }
            }
            .sortedWith(
                compareBy<ApplicationInfo> { priorityRank(it.packageName.orEmpty()) }
                    .thenBy { it.packageName.orEmpty().lowercase(Locale.US) }
            )
    }

    private fun priorityRank(packageName: String): Int {
        val lower = packageName.lowercase(Locale.US)
        return when {
            lower == "com.android.settings" -> 0
            lower.contains("carset") || lower.contains("factory") -> 1
            lower.contains("setting") -> 2
            lower.contains("engineer") -> 3
            lower.contains("zlink") || lower.contains("tlink") -> 4
            else -> 5
        }
    }

    private fun collectAndZipOatFiles(
        zipOut: ZipOutputStream,
        pkg: String,
        apkFile: File,
        usedEntryNames: MutableSet<String>,
        buffer: ByteArray,
        currentPayloadBytes: Long,
        onBytesAdded: (Long) -> Unit,
        onOatIncluded: () -> Unit,
        onCapSkipped: () -> Unit
    ): String {
        val parentDir = apkFile.parentFile ?: return "oat/: no parent dir"
        val oatDir = File(parentDir, "oat")

        val exists = try {
            oatDir.exists()
        } catch (_: Throwable) {
            false
        }
        if (!exists) {
            return "oat/: none"
        }

        val readableDir = try {
            oatDir.isDirectory && oatDir.canRead()
        } catch (_: Throwable) {
            false
        }
        if (!readableDir) {
            return "oat/: UNREADABLE (permission denied)"
        }

        val readableOatFiles = mutableListOf<File>()
        var unreadableCount = 0

        fun scanDir(dir: File, depth: Int) {
            if (depth > 3) return
            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                unreadableCount++
                null
            }
            if (children == null) {
                unreadableCount++
                return
            }
            for (child in children.sortedBy { it.name }) {
                try {
                    if (child.isDirectory) {
                        if (child.canRead()) {
                            scanDir(child, depth + 1)
                        } else {
                            unreadableCount++
                        }
                    } else if (child.isFile) {
                        val lower = child.name.lowercase(Locale.US)
                        if (lower.endsWith(".vdex") || lower.endsWith(".odex")) {
                            if (child.canRead()) {
                                readableOatFiles.add(child)
                            } else {
                                unreadableCount++
                            }
                        }
                    }
                } catch (_: Throwable) {
                    unreadableCount++
                }
            }
        }

        scanDir(oatDir, 0)

        if (readableOatFiles.isEmpty()) {
            return if (unreadableCount > 0) {
                "oat/: UNREADABLE ($unreadableCount denied)"
            } else {
                "oat/: present, no .vdex/.odex"
            }
        }

        var localPayloadBytes = currentPayloadBytes
        val includedNames = mutableListOf<String>()
        var failedCount = 0
        var capSkipped = 0

        val oatBasePath = oatDir.absolutePath
        for (oatFile in readableOatFiles) {
            val fileLen = try {
                oatFile.length()
            } catch (_: Throwable) {
                failedCount++
                continue
            }

            if (localPayloadBytes + fileLen > MAX_TOTAL_BYTES) {
                capSkipped++
                onCapSkipped()
                continue
            }

            val relPath = oatFile.absolutePath
                .removePrefix(oatBasePath)
                .trimStart('/', '\\')
                .replace('\\', '/')
            val entryName = uniqueEntryName(usedEntryNames, "packages/$pkg/oat/$relPath")
            val copied = copyFileToZip(zipOut, oatFile, entryName, buffer)
            if (copied >= 0L) {
                localPayloadBytes += copied
                onBytesAdded(copied)
                onOatIncluded()
                includedNames.add("${oatFile.name} (${formatBytes(copied)})")
            } else {
                failedCount++
            }
        }

        val parts = mutableListOf<String>()
        if (includedNames.isNotEmpty()) {
            parts.add("readable: ${includedNames.size} file(s) [${includedNames.joinToString(", ")}]")
        } else {
            parts.add("0 included")
        }
        if (unreadableCount > 0) parts.add("$unreadableCount unreadable")
        if (failedCount > 0) parts.add("$failedCount read error")
        if (capSkipped > 0) parts.add("$capSkipped skipped (cap)")
        return "oat/: ${parts.joinToString("; ")}"
    }

    private fun writeTextEntry(zipOut: ZipOutputStream, name: String, content: String): Long {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val entry = ZipEntry(name)
        zipOut.putNextEntry(entry)
        zipOut.write(bytes)
        zipOut.closeEntry()
        return bytes.size.toLong()
    }

    private fun copyFileToZip(
        zipOut: ZipOutputStream,
        file: File,
        entryName: String,
        buffer: ByteArray
    ): Long {
        var entryOpened = false
        return try {
            // Open FileInputStream before putNextEntry so unreadable files never corrupt the ZIP stream
            FileInputStream(file).use { input ->
                val entry = ZipEntry(entryName).apply {
                    time = file.lastModified()
                }
                zipOut.putNextEntry(entry)
                entryOpened = true
                var total = 0L
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    zipOut.write(buffer, 0, read)
                    total += read
                }
                zipOut.closeEntry()
                entryOpened = false
                total
            }
        } catch (_: Throwable) {
            if (entryOpened) {
                try {
                    zipOut.closeEntry()
                } catch (_: Throwable) {
                }
            }
            -1L
        }
    }

    private fun uniqueEntryName(used: MutableSet<String>, desired: String): String {
        if (used.add(desired)) return desired
        var index = 2
        while (true) {
            val candidate = "${desired}_$index"
            if (used.add(candidate)) return candidate
            index++
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
