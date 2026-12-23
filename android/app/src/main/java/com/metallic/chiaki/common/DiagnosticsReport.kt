// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.app.Activity
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Display
import android.view.InputDevice
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Report a problem": one zip with everything needed to see what went wrong, and nothing secret —
 * report.txt (app, device, display, decoders, network, controllers, account state, settings), the app's scrubbed logs
 * from the last runs, the streaming library's session logs, crash stack traces and Android's record of how the app
 * last closed. Saved to Download/Chiaki TV and offered to the share sheet where the device has one.
 */
object DiagnosticsReport {
    private const val REPORTS_DIR = "reports"
    private val REPORT_ICON = com.pylux.stream.R.drawable.ic_set_dbg   // cache dir, shared through the FileProvider (filepaths.xml)

    /** Builds the report off the main thread, then shows where it went (with Share when the device can share). */
    fun createAndShow(activity: Activity) {
        com.metallic.chiaki.cloudpadui.data.Notices.info("Preparing report", "Collecting logs and device info", REPORT_ICON)
        Thread({
            val result = runCatching {
                val zip = build(activity)
                zip to saveToDownloads(activity, zip)
            }
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                result.onSuccess { (zip, location) ->
                    com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(activity,
                        title = "Report ready",
                        message = (location?.let { "Saved to $it\n\n" } ?: "") +
                            "Send this file to the developer. It has the app's logs, device details and settings — " +
                            "no passwords or sign-in tokens.\n\nReport right after a problem: the log only reaches back a few " +
                            "minutes. For problems that are hard to catch, turn on Detailed logging, repeat it, then report.",
                        primary = com.metallic.chiaki.cloudpadui.ui.DialogAction("Share") { share(activity, zip) },
                        secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction("Done") {})
                }.onFailure {
                    android.util.Log.w("DiagnosticsReport", "report failed", it)
                    com.metallic.chiaki.cloudpadui.data.Notices.info("Couldn't create the report", it.message ?: "Unknown error", REPORT_ICON, alert = true)
                }
            }
        }, "DiagnosticsReport").start()
    }

    private fun share(activity: Activity, zip: File) {
        val uri = FileProvider.getUriForFile(activity, fileProviderAuthority, zip)
        val send = Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "Chiaki TV problem report").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { activity.startActivity(Intent.createChooser(send, "Send report")) }.onFailure {
            com.metallic.chiaki.cloudpadui.data.Notices.info("Nothing to share with", "Copy the report from the Download folder instead", REPORT_ICON)
        }
    }

    fun build(context: Context): File {
        Diagnostics.flush()
        val dir = File(context.cacheDir, REPORTS_DIR).apply { deleteRecursively(); mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val zip = File(dir, "chiaki-tv-report-$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            fun put(name: String, text: String) {
                out.putNextEntry(ZipEntry(name)); out.write(text.toByteArray()); out.closeEntry()
            }
            put("report.txt", summary(context))
            // the system's log buffer for this app right now (the last minutes; free until a report is made)
            put("app-logs/system-log.txt", Diagnostics.header() + "System log copied ${Date()}\n\n" + Diagnostics.snapshot())
            exitReasons(context, ::put)
            // Detailed-logging recordings + crashes (already scrubbed when written), newest first
            Diagnostics.dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.forEach { f ->
                out.putNextEntry(ZipEntry((if (f.name.startsWith("crash_")) "crashes/" else "app-logs/") + f.name))
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
            // the streaming library's own per-session logs (scrubbed here)
            runCatching { LogManager(context).files.take(5) }.getOrDefault(emptyList()).forEach { lf ->
                out.putNextEntry(ZipEntry("session-logs/" + lf.filename))
                lf.file.bufferedReader().useLines { lines -> lines.forEach { out.write((Redact.line(it) + "\n").toByteArray()) } }
                out.closeEntry()
            }
        }
        return zip
    }

    /** Copies the report to the public Download/Chiaki TV folder; returns where it is, for the user. */
    private fun saveToDownloads(context: Context, zip: File): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, zip.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Chiaki TV")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
            context.contentResolver.openOutputStream(uri)?.use { o -> zip.inputStream().use { it.copyTo(o) } }
            "Download/Chiaki TV/${zip.name}"
        } else {
            // before Android 10 the public folder needs a storage permission: the app's own Download folder instead
            val target = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@runCatching null, zip.name)
            zip.copyTo(target, overwrite = true)
            target.absolutePath
        }
    }.getOrNull()

    // ---------------------------------------------------------------- report.txt

    private fun summary(context: Context): String = buildString {
        fun section(title: String, body: () -> String) {
            append("\n== ").append(title).append(" ==\n")
            append(runCatching(body).getOrElse { "(unavailable: ${it.message})\n" })
        }
        append("Chiaki TV problem report · ").append(Date()).append('\n')
        append(Diagnostics.header())
        section("Device") { device(context) }
        section("Display") { display(context) }
        section("Video decoders") { decoders() }
        section("Network") { network(context) }
        section("Controllers") { controllers() }
        section("App state") { appState(context) }
        section("Settings") { settings() }
    }

    private fun device(context: Context) = buildString {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        append("Manufacturer ${Build.MANUFACTURER} · brand ${Build.BRAND} · product ${Build.PRODUCT} · hardware ${Build.HARDWARE}\n")
        if (Build.VERSION.SDK_INT >= 31) append("SoC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}\n")
        append("Build ${Build.DISPLAY} · security patch ${if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else "?"}\n")
        append("RAM ${mem.totalMem / (1024 * 1024)} MB total, ${mem.availMem / (1024 * 1024)} MB free, low-RAM device ${am.isLowRamDevice}\n")
        val tv = context.packageManager.hasSystemFeature("android.software.leanback")
        append("TV (leanback) $tv · touchscreen ${context.packageManager.hasSystemFeature("android.hardware.touchscreen")}\n")
    }

    private fun display(context: Context) = buildString {
        val d = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = d.mode
        append("Current ${m.physicalWidth}x${m.physicalHeight} @ ${"%.3f".format(m.refreshRate)} Hz (mode ${m.modeId})\n")
        append("Modes: ").append(d.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.2f".format(it.refreshRate)}" }).append('\n')
        val hdr = d.hdrCapabilities?.supportedHdrTypes?.joinToString { when (it) { 1 -> "Dolby Vision"; 2 -> "HDR10"; 3 -> "HLG"; 4 -> "HDR10+"; else -> "type $it" } }
        append("HDR: ").append(hdr?.ifBlank { "none" } ?: "none").append('\n')
        if (Build.VERSION.SDK_INT >= 26) append("Wide colour gamut ${d.isWideColorGamut}\n")
    }

    private fun decoders() = buildString {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.forEach { info ->
            info.supportedTypes.filter { it == "video/avc" || it == "video/hevc" }.forEach { type ->
                val caps = info.getCapabilitiesForType(type)
                val v = caps.videoCapabilities
                val hw = if (Build.VERSION.SDK_INT >= 29) (if (info.isHardwareAccelerated) "hw" else "sw") else "?"
                val uhd60 = runCatching { v.areSizeAndRateSupported(3840, 2160, 60.0) }.getOrDefault(false)
                val fhd60 = runCatching { v.areSizeAndRateSupported(1920, 1080, 60.0) }.getOrDefault(false)
                val hdr10 = type == "video/hevc" && caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                append("${info.name} [$type, $hw] max ${v.supportedWidths.upper}x${v.supportedHeights.upper}" +
                    " · 1080p60 $fhd60 · 4K60 $uhd60" + (if (type == "video/hevc") " · Main10/HDR10 $hdr10" else "") + "\n")
            }
        }
    }

    private fun network(context: Context) = buildString {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (caps == null) { append("No active network\n"); return@buildString }
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            else -> "Other"
        }
        append("$kind · down ${caps.linkDownstreamBandwidthKbps / 1000} Mbps · up ${caps.linkUpstreamBandwidthKbps / 1000} Mbps (estimates)\n")
        if (Build.VERSION.SDK_INT >= 31) (caps.transportInfo as? android.net.wifi.WifiInfo)?.let {
            append("Wi-Fi ${it.frequency} MHz · link ${it.linkSpeed} Mbps · signal ${it.rssi} dBm\n")
        }
    }

    private fun controllers() = buildString {
        for (id in InputDevice.getDeviceIds()) {
            val d: InputDevice = InputDevice.getDevice(id) ?: continue
            // the app's own test: the tablet's buttons, touchscreen and pen also report a button source
            if (!com.metallic.chiaki.cloudpadui.data.Gamepads.isController(d)) continue
            append("${d.name} · vendor 0x${Integer.toHexString(d.vendorId)} product 0x${Integer.toHexString(d.productId)}")
            if (Build.VERSION.SDK_INT >= 29) append(" · external ${d.isExternal}")
            append('\n')
        }
        if (isEmpty()) append("No game controllers connected\n")
    }

    private fun appState(context: Context) = buildString {
        val p = Preferences(context)
        append("Signed in ${p.hasNpssoToken()} · profiles on this device ${com.metallic.chiaki.cloudpadui.data.Accounts.accounts.size}\n")
        append("Profile database ${activeDatabaseName(context)}\n")
        append("PS Plus Premium ${com.metallic.chiaki.cloudpadui.data.PremiumAccess.access ?: "not checked"}" +
            (com.metallic.chiaki.cloudpadui.data.PremiumAccess.tier?.let { " ($it)" } ?: "") + "\n")
        append("Registered consoles ${runCatching { com.metallic.chiaki.cloudpadui.data.Settings.item("acc", 2).value }.getOrNull() ?: "?"}\n")
    }

    private fun settings() = buildString {
        com.metallic.chiaki.cloudpadui.data.Settings.cats.filter { it.id !in setOf("dbx", "acc") }.forEach { c ->
            val rows = c.items.filter { it.kind != "go" && it.kind != "info" }
            if (rows.isEmpty()) return@forEach
            append(c.title).append(": ")
            // switches have no value text: on / off
            append(rows.joinToString(" · ") { "${it.title} = ${if (it.kind == "tg") (if (it.v == 1) "on" else "off") else it.valueText}" })
            append('\n')
        }
    }

    // ---------------------------------------------------------------- how the app last closed (Android 11+)

    private fun exitReasons(context: Context, put: (String, String) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) return
        val am = context.getSystemService(ActivityManager::class.java)
        val reasons = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 10) }.getOrDefault(emptyList())
        val names = mapOf(1 to "exited", 2 to "killed by signal", 3 to "low memory", 4 to "crash", 5 to "native crash", 6 to "ANR (froze)",
            7 to "start failed", 8 to "permission change", 9 to "too much resource use", 10 to "user request", 11 to "user stopped",
            12 to "dependency died", 13 to "other", 14 to "frozen", 15 to "package state change", 16 to "app updated")
        put("exit-reasons.txt", buildString {
            append("How the app's last processes ended (newest first)\n\n")
            reasons.forEachIndexed { i, r ->
                append("${Date(r.timestamp)} · ${names[r.reason] ?: "reason ${r.reason}"} · importance ${r.importance}" +
                    " · ${r.pss / 1024} MB PSS · ${r.description ?: ""}\n")
                // ANR traces are text: include them (native crash traces are binary tombstones)
                if (r.reason == 6) runCatching {
                    r.traceInputStream?.bufferedReader()?.use { put("anr-$i.txt", Redact.text(it.readText())) }
                }
            }
            if (reasons.isEmpty()) append("(none recorded)\n")
        })
    }
}
