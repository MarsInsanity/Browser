package app.strata.browser.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.strata.browser.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Crash reports kept on this device only (never sent anywhere): Strata's own uncaught exceptions
 * with their stack traces, and what Android recorded about the app's last deaths (native crashes
 * in the blocker or WebView, freezes, being closed for memory). Settings > About lists them with
 * a Copy button, so a crash can come with its report.
 */
object CrashReports {
    data class Report(val time: Long, val kind: String, val text: String)

    private const val KEEP = 8
    private const val PREFS = "strata_crashes"
    private const val CLEARED = "cleared_before"

    private fun dir(context: Context) = File(context.filesDir, "crashes")

    /** Records uncaught exceptions, then lets the previous handler (Android's) end the app as before. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, thread.name, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    internal fun record(context: Context, thread: String, error: Throwable, now: Long = System.currentTimeMillis()) {
        val d = dir(context).apply { mkdirs() }
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        File(d, "$now.txt").writeText(header(context) + "Thread: $thread\n\n" + trace.take(MAX_TEXT))
        d.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
    }

    private fun header(context: Context): String {
        val webView = runCatching { androidx.webkit.WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull()
        return "Strata ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})" +
            (webView?.let { " · WebView $it" } ?: "") + "\n"
    }

    /** Newest first: Strata's own reports and Android's records of crashes it couldn't catch. */
    fun list(context: Context): List<Report> {
        val cleared = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(CLEARED, 0)
        val own = dir(context).listFiles().orEmpty().mapNotNull { f ->
            val time = f.name.removeSuffix(".txt").toLongOrNull() ?: return@mapNotNull null
            Report(time, "Crash", runCatching { f.readText() }.getOrDefault(""))
        }
        val system = if (Build.VERSION.SDK_INT >= 30) systemReports(context, cleared, own.map { it.time }) else emptyList()
        return (own + system).filter { it.time > cleared }.sortedByDescending { it.time }
    }

    private fun systemReports(context: Context, after: Long, own: List<Long>): List<Report> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val exits = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 32) }.getOrNull().orEmpty()
        return exits.filter { it.timestamp > after && it.processName == context.packageName }.mapNotNull { e ->
            // Strata's own report has the stack trace; Android's record only adds the message.
            if (e.reason == ApplicationExitInfo.REASON_CRASH && own.any { kotlin.math.abs(it - e.timestamp) < 15_000 }) return@mapNotNull null
            val kind = kindOf(e.reason, e.importance) ?: return@mapNotNull null
            val details = buildString {
                append(header(context))
                append("Reason: $kind")
                if (e.reason == ApplicationExitInfo.REASON_SIGNALED) append(" (signal ${e.status})")
                e.description?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                append(" · ").append(if (e.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) "in the foreground" else "in the background")
                append(" · ${e.pss / 1024} MB in use\n")
                traceOf(e)?.let { append("\n").append(it) }
            }
            Report(e.timestamp, kind, details.take(MAX_TEXT))
        }
    }

    /**
     * What to call a recorded death, or none when it isn't worth listing: the user or an update
     * closed the app, or Android ended it in the background, which is routine. While Strata was on
     * screen or playing, being killed looks like a crash that left no report (a WebView update ends
     * every app showing a page; some devices report memory kills only as a signal).
     */
    internal fun kindOf(reason: Int, importance: Int): String? {
        val inUse = importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        return when (reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
            ApplicationExitInfo.REASON_ANR -> "Not responding"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "Closed for memory"
            ApplicationExitInfo.REASON_CRASH -> "Crash"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Couldn't start"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Closed for using too much"
            ApplicationExitInfo.REASON_SIGNALED -> if (inUse) "Closed by the system" else null
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> if (inUse) "Closed by a WebView or system update" else null
            else -> null
        }
    }

    /** An ANR's thread dump, or a native crash's tombstone (protobuf) reduced to its readable strings. */
    private fun traceOf(e: ApplicationExitInfo): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val bytes = runCatching { e.traceInputStream?.use { it.readBytes() } }.getOrNull() ?: return null
        if (e.reason == ApplicationExitInfo.REASON_ANR) {
            return String(bytes).lineSequence().take(160).joinToString("\n")
        }
        return readableStrings(bytes).take(120).joinToString("\n")
    }

    /** Runs of printable text in binary data: the signal, abort message and backtrace symbols of a tombstone. */
    internal fun readableStrings(bytes: ByteArray, min: Int = 6): List<String> {
        val out = ArrayList<String>()
        val run = StringBuilder()
        fun flush() {
            if (run.length >= min) out += run.toString()
            run.setLength(0)
        }
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) run.append(c.toChar()) else flush()
        }
        flush()
        return out.distinct()
    }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
        // Android's records can't be deleted: hide the ones up to now.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(CLEARED, System.currentTimeMillis()).apply()
    }

    private const val MAX_TEXT = 60_000
}
