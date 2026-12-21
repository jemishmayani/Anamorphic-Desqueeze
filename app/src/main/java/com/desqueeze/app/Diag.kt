package com.desqueeze.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Diagnostics so a crash can be fixed from one copied report:
 * - export breadcrumbs (which step was running),
 * - Java crashes (caught by MainActivity),
 * - native crashes and freezes (ANR), read back from Android itself.
 * Steps come from many threads (export, codecs, GL), so writes are serialized and the file is kept small.
 */
object Diag {
    private lateinit var dir: File
    /** Immutable and thread-safe (SimpleDateFormat isn't, and was shared by every thread). */
    private val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    /** steps.txt is trimmed back to its last [KEEP_BYTES] once it passes [MAX_BYTES]. */
    private const val MAX_BYTES = 256 * 1024L
    private const val KEEP_BYTES = 200 * 1024
    fun init(ctx: Context) { dir = ctx.filesDir }
    private val steps get() = File(dir, "steps.txt")

    @Synchronized fun start() { try { steps.writeText("") } catch (_: Throwable) {} }
    @Synchronized fun step(msg: String) {
        try {
            val f = steps
            f.appendText("${LocalTime.now().format(fmt)}  $msg\n")
            if (f.length() > MAX_BYTES) trim(f)
        } catch (_: Throwable) {}
    }
    @Synchronized fun lastSteps(): String = try { steps.readLines().takeLast(25).joinToString("\n") } catch (_: Throwable) { "" }

    /** Keeps the newest [KEEP_BYTES], starting at a whole line. */
    private fun trim(f: File) {
        val tail = RandomAccessFile(f, "r").use { raf ->
            val len = raf.length(); val n = minOf(len, KEEP_BYTES.toLong()).toInt()
            ByteArray(n).also { raf.seek(len - n); raf.readFully(it) }
        }
        val cut = tail.indexOf('\n'.code.toByte()) + 1
        f.writeBytes(if (cut in 1 until tail.size) tail.copyOfRange(cut, tail.size) else tail)
    }

    fun header(ctx: Context) = "Version ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName}, " +
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, $socModel"

    /**
     * Report for the previous run if Android says it crashed or froze (once per event). Low-memory and other system
     * kills aren't crashes and aren't reported. Reads files and may read an ANR trace: call off the main thread.
     */
    fun previousExit(ctx: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return null
            val prefs = ctx.getSharedPreferences("diag", Context.MODE_PRIVATE)
            if (info.timestamp <= prefs.getLong("seen", 0)) return null
            prefs.edit().putLong("seen", info.timestamp).apply()
            val reason = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH -> "Java crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash (system/codec level)"
                ApplicationExitInfo.REASON_ANR -> "App froze (ANR)"
                // Low memory, signals (often the system or the user ending the app), resource limits, updates and
                // swipe-aways are normal ways for Android to end an app, not crashes.
                else -> return null
            }
            val trace = if (info.reason == ApplicationExitInfo.REASON_ANR) try {
                info.traceInputStream?.bufferedReader()?.use { r ->
                    // Traces run to megabytes; the main thread is near the top, so 64 KB is plenty.
                    val buf = CharArray(64 * 1024); var n = 0
                    while (n < buf.size) { val k = r.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                    val t = String(buf, 0, n); val i = t.indexOf("\"main\"")
                    if (i >= 0) t.substring(i, minOf(t.length, i + 3500)) else t.take(3500)
                }
            } catch (_: Throwable) { null } else null
            buildString {
                appendLine(header(ctx)); appendLine()
                appendLine("Exit: $reason"); info.description?.let { appendLine("Detail: $it") }
                appendLine("Memory at exit: ${info.pss / 1024} MB"); appendLine()
                appendLine("Last export steps:"); appendLine(lastSteps().ifEmpty { "(none)" })
                trace?.let { appendLine(); appendLine("Main thread:"); appendLine(it) }
            }
        } catch (_: Throwable) { null }
    }
}

private val socModel: String get() = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else "SoC unknown"
