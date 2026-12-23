// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Problem-report logging that costs nothing in the background:
 *  - crashes are written (stack trace) only when they happen;
 *  - [snapshot] copies the system's own log buffer for this app once, when a report is made (Android only lets an
 *    app read its own logs; the buffer covers roughly the last minutes, and the previous run if it just crashed);
 *  - the continuous recorder (this app's logcat copied to rotating files) runs only while "Detailed logging" is on,
 *    for reproducing a problem that the short system buffer would lose.
 * Everything is scrubbed of secrets ([Redact]) before it is written. [DiagnosticsReport] bundles it.
 */
object Diagnostics {
    private const val TAG = "Diagnostics"
    private const val DIR = "diagnostics"
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 24L * 1024 * 1024
    private const val MAX_CRASH_FILES = 10
    private const val FLUSH_MS = 3000L

    private val stampFormat = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
    private val lock = Any()
    @Volatile private var started = false
    private var writer: Writer? = null
    private var dirty = false   // lines buffered but not yet on disk
    private var recorder: Process? = null
    private var flushTimer: java.util.Timer? = null
    private lateinit var appContext: Context

    val dir: File get() = File(appContext.filesDir, DIR).apply { mkdirs() }

    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        prune()
        installCrashHandler()
        // the same switch as Settings > About > Detailed logging (read directly: no full Preferences at app start)
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        if (prefs.getBoolean(appContext.getString(com.pylux.stream.R.string.preferences_log_verbose_key), false)) setRecording(true)
    }

    /** Continuous recorder on / off (Detailed logging). */
    fun setRecording(on: Boolean) {
        synchronized(lock) {
            if (on == (recorder != null)) return
            if (!on) {
                recorder?.destroy(); recorder = null
                flushTimer?.cancel(); flushTimer = null
                return
            }
            val proc = runCatching {
                ProcessBuilder("logcat", "-v", "threadtime", "--pid=${android.os.Process.myPid()}").redirectErrorStream(true).start()
            }.getOrElse { Log.w(TAG, "logcat unavailable: ${it.message}"); return }
            recorder = proc
            Thread({ pump(proc) }, "DiagnosticsLog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
            // disk writes in one batch every few seconds, not per log burst (the TV stick's storage is slow)
            flushTimer = java.util.Timer("DiagnosticsFlush", true).apply {
                schedule(object : java.util.TimerTask() {
                    override fun run() { synchronized(lock) { if (dirty) { runCatching { writer?.flush() }; dirty = false } } }
                }, FLUSH_MS, FLUSH_MS)
            }
        }
    }

    /** Writes buffered recorder lines out (before a report is built). */
    fun flush() { synchronized(lock) { runCatching { writer?.flush() }; dirty = false } }

    /** This app's lines still in the system log buffer, scrubbed. One short read: costs nothing until a report. */
    fun snapshot(): String = runCatching {
        val proc = ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().use { r -> r.lineSequence().joinToString("\n", transform = Redact::line) }
        proc.waitFor()
        text
    }.getOrElse { "(system log unavailable: ${it.message})" }

    /** Run header: which build on which device, so every file stands on its own. */
    fun header(): String = buildString {
        val pkg = runCatching { appContext.packageManager.getPackageInfo(appContext.packageName, 0) }.getOrNull()
        append("Chiaki TV ").append(pkg?.versionName).append(" (")
            .append(if (Build.VERSION.SDK_INT >= 28) pkg?.longVersionCode else @Suppress("DEPRECATION") pkg?.versionCode)
            .append(", ").append(com.pylux.stream.BuildConfig.BUILD_TYPE).append(") ").append(appContext.packageName).append('\n')
        append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" (").append(Build.DEVICE).append(") · Android ")
            .append(Build.VERSION.RELEASE).append(" / API ").append(Build.VERSION.SDK_INT).append(" · ")
            .append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
    }

    private fun stamp() = stampFormat.format(Date())

    private fun pump(proc: Process) {
        val runStamp = stamp()
        var part = 1
        var written = 0L
        fun open(): Writer = File(dir, "app_${runStamp}_p$part.log").bufferedWriter().also {
            it.write(header()); it.write("Detailed log started ${Date()}\n\n")
        }
        synchronized(lock) { writer = open() }
        runCatching {
            proc.inputStream.bufferedReader().use { reader ->
                while (true) {
                    // ends when the recorder is switched off (process destroyed -> stream closed)
                    val line = reader.readLine() ?: break
                    val clean = Redact.line(line)
                    synchronized(lock) {
                        val w = writer ?: return@use
                        w.write(clean); w.write('\n'.code)
                        written += clean.length + 1
                        dirty = true   // the flush timer writes it out
                        if (written > MAX_FILE_BYTES) {
                            w.close(); part++; written = 0
                            writer = open()
                            prune()
                        }
                    }
                }
            }
        }
        synchronized(lock) { runCatching { writer?.close() }; writer = null; dirty = false }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        // not Log.getStackTraceString: it returns "" for anything caused by UnknownHostException, so a crash from a failed
        // DNS lookup left a report with no stack at all (three of them from the Shield)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                File(dir, "crash_${stamp()}.txt").writeText(Redact.text(
                    header() + "Crash ${Date()} on thread \"${thread.name}\"\n\n" + error.stackTraceToString()))
                flush()
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Keeps the newest recorder logs within [MAX_TOTAL_BYTES] and the newest [MAX_CRASH_FILES] crashes. */
    private fun prune() = runCatching {
        val files = dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        files.filter { it.name.startsWith("app_") }.forEach { f ->
            total += f.length()
            if (total > MAX_TOTAL_BYTES) f.delete()
        }
        files.filter { it.name.startsWith("crash_") }.drop(MAX_CRASH_FILES).forEach { it.delete() }
    }
}

/** Masks secrets in log text: tokens, sign-in codes, console keys, account ids, e-mail addresses. */
object Redact {
    private const val M = "***"
    private val keyValue = Regex(
        """(?i)\b(npsso|access_?token|refresh_?token|id_?token|auth_?code|authorization|password|passwd|client_?secret|""" +
            """secret|regist_?key|rp_?key|rpkey|morning|account_?id|accountid|duid|token)(["']?\s*[:=]\s*["']?)([^\s"',&;}\]]+)""")
    private val queryCode = Regex("""([?&](?:code|cid|npsso)=)[^&\s"]+""", RegexOption.IGNORE_CASE)
    private val bearer = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val jwt = Regex("""eyJ[\w-]{6,}\.[\w-]{6,}\.[\w-]*""")
    private val longHex = Regex("""\b[0-9a-fA-F]{32,}\b""")
    private val longB64 = Regex("""(?<![\w./])[A-Za-z0-9+/_-]{48,}={0,2}""")
    private val email = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")
    private val longNumber = Regex("""\b\d{15,20}\b""")   // PSN account ids

    fun line(s: String): String {
        var r = s
        r = jwt.replace(r, "<jwt>")
        r = bearer.replace(r) { "${it.groupValues[1]} $M" }
        r = keyValue.replace(r) { "${it.groupValues[1]}${it.groupValues[2]}$M" }
        r = queryCode.replace(r) { "${it.groupValues[1]}$M" }
        r = longHex.replace(r, "<hex>")
        r = longB64.replace(r, "<b64>")
        r = email.replace(r, "<email>")
        r = longNumber.replace(r, "<id>")
        return r
    }

    fun text(s: String): String = s.lineSequence().joinToString("\n", transform = ::line)
}
