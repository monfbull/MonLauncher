package mon.launcher

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.role.RoleManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import android.os.StrictMode

class MonApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        // Debug builds log disk and network access on the main thread (tag StrictMode), to find
        // work that should move off it. Release builds don't.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
        }
    }
}

/**
 * A home app that crashes on start makes the TV unusable.
 * So after a crash loop, a recovery screen is shown instead.
 */
object CrashLog {
    private const val KEEP = 10
    private const val LOOP_CRASHES = 3
    private const val LOOP_WINDOW_MS = 3 * 60_000L

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Newest first. */
    fun reports(context: Context): List<File> =
        dir(context).listFiles().orEmpty().filter { it.name.endsWith(".txt") }.sortedByDescending { it.name }

    fun lastCrashAt(context: Context): Long = reports(context).firstOrNull()?.let(::timeOf) ?: 0L

    /**
     * At least [LOOP_CRASHES] crashes in the last [LOOP_WINDOW_MS].
     * Crashes before the last [acknowledge] don't count.
     */
    fun inCrashLoop(context: Context): Boolean {
        val since = maxOf(System.currentTimeMillis() - LOOP_WINDOW_MS, prefs(context).getLong(ACKNOWLEDGED, 0L))
        return reports(context).count { timeOf(it) > since } >= LOOP_CRASHES
    }

    /** Crashes before now no longer count toward a crash loop. */
    fun acknowledge(context: Context) {
        prefs(context).edit().putLong(ACKNOWLEDGED, System.currentTimeMillis()).commit()
    }

    fun clear(context: Context) {
        dir(context).listFiles().orEmpty().forEach { it.delete() }
    }

    private fun record(context: Context, thread: Thread, error: Throwable) {
        val now = System.currentTimeMillis()
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val dir = dir(context).apply { mkdirs() }
        val file = File(dir, "crash-$now.txt")
        // The trace is saved first, so it's kept even if reading the log fails or never returns.
        file.writeText("Crash at ${stamp(now)} on thread \"${thread.name}\"\n${appVersion()}\n\n$trace\n")
        reports(context).drop(KEEP).forEach { it.delete() }
        // Capture the log now: after a restart only the new process's log is readable.
        file.appendText("--- Log before the crash ---\n${DiagnosticsReport.recentLog()}")
    }

    private fun timeOf(file: File) = file.name.removePrefix("crash-").removeSuffix(".txt").toLongOrNull() ?: 0L
    private fun dir(context: Context) = File(context.filesDir, "crashes")
    private fun prefs(context: Context) = context.getSharedPreferences("crashes", Context.MODE_PRIVATE)
    private const val ACKNOWLEDGED = "acknowledged_at"
}

/** Logs a recovered error as a warning so it appears in diagnostics reports. */
fun logProblem(what: String, error: Throwable? = null) {
    Log.w("MonLauncher", what, error)
}

/** From the build itself, so it needs no PackageManager call. */
fun appVersion(): String = "MonLauncher ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

object DiagnosticsReport {
    fun build(context: Context): String = buildString {
        appendLine(appVersion())
        appendLine("Report made ${stamp(System.currentTimeMillis())}")
        appendLine()
        appendLine("Device: ${deviceName()} (${Build.DEVICE})")
        appendLine("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), build ${Build.FINGERPRINT}")
        appendLine("Screen: ${screen(context)}")
        appendLine("Memory: ${"%.1f".format(totalMemory(context) / 1e9)} GB" + if (lowMemoryForVideo(context)) " (low for video wallpapers)" else "")
        appendLine("TV on for ${TimeUnit.MILLISECONDS.toMinutes(SystemClock.elapsedRealtime())} min (since it last restarted)")
        appendLine("Default home app: ${if (isDefaultHome(context)) "yes" else "no"}")
        val granted = mediaPermissions.filter { context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        appendLine("Photo access (wallpaper imports from Download): ${if (photoPermission in granted) "granted" else "not granted"}")
        if (mediaPermissions.size > 1) {
            appendLine("Video access (video wallpaper imports): ${if (granted.size == mediaPermissions.size) "granted" else "not granted"}")
        }
        appendLine()

        val crashes = CrashLog.reports(context)
        appendLine("=== Crashes (${crashes.size}) ===")
        if (crashes.isEmpty()) appendLine("None recorded.")
        crashes.forEach { appendLine(); appendLine(runCatching { it.readText() }.getOrDefault("(unreadable)")) }
        appendLine()

        appendLine("=== Recent exits ===")
        appendLine(recentExits(context))
        appendLine()

        appendLine("=== Recent log (warnings and errors) ===")
        appendLine(recentLog())
    }

    /** TVs often draw the UI at 1080p and upscale it, so both sizes are reported. */
    private fun screen(context: Context): String {
        val metrics = context.resources.displayMetrics
        val ui = "${metrics.widthPixels}x${metrics.heightPixels} @ ${metrics.densityDpi} dpi"
        val mode = runCatching {
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).mode
        }.getOrNull() ?: return ui
        val hz = String.format(Locale.US, "%.2f", mode.refreshRate).trimEnd('0').trimEnd('.')
        return "${mode.physicalWidth}x${mode.physicalHeight} @ $hz Hz (UI drawn at $ui)"
    }

    /** Includes ANRs and low-memory kills, which the crash handler doesn't see. */
    private fun recentExits(context: Context): String = runCatching {
        val exits = context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 8)
        if (exits.isEmpty()) return@runCatching "None recorded."
        exits.joinToString("\n") { exit ->
            val line = "${stamp(exit.timestamp)}  ${reasonName(exit.reason)}" +
                (exit.description?.let { "  ($it)" } ?: "") +
                (if (exit.pss > 0) "  memory ${exit.pss / 1024} MB" else "")
            if (exit.reason == ApplicationExitInfo.REASON_ANR) line + "\n" + frozenStack(exit) else line
        }
    }.getOrElse { "(couldn't read: ${it.message})" }

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "FROZE (not responding)"
        ApplicationExitInfo.REASON_CRASH -> "Crashed"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crashed (native)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Killed: low memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Killed: too many resources"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Failed to start"
        ApplicationExitInfo.REASON_SIGNALED -> "Killed by the system"
        ApplicationExitInfo.REASON_EXIT_SELF -> "Exited"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "Stopped (force stop / update)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "Stopped by the user"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "Stopped: permission changed"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "Stopped: something it relied on died"
        ApplicationExitInfo.REASON_FREEZER -> "Frozen in the background"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "Updated"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "Stopped: app state changed"
        ApplicationExitInfo.REASON_OTHER -> "Other"
        else -> "Unknown ($reason)"
    }

    private fun frozenStack(exit: ApplicationExitInfo): String = runCatching {
        val lines = exit.traceInputStream?.bufferedReader()?.use { it.readLines() } ?: return@runCatching "  (no trace)"
        val start = lines.indexOfFirst { it.startsWith("\"main\"") }
        if (start < 0) return@runCatching "  (main thread not in trace)"
        lines.drop(start).takeWhile { it.isNotBlank() }.take(40).joinToString("\n") { "  $it" }
    }.getOrElse { "  (couldn't read trace: ${it.message})" }

    private fun isDefaultHome(context: Context) = runCatching {
        context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)
    }.getOrDefault(false)

    /** Drops lines with install paths, which would list the user's other apps. */
    fun recentLog(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-t", "300", "--pid=${Process.myPid()}", "*:W")
            .redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().readLines()
        process.waitFor(3, TimeUnit.SECONDS)
        lines.filterNot { line -> PRIVATE.any { it in line } || NOISE.any { it in line } }
            .joinToString("\n").ifBlank { "(nothing)" }
    }.getOrElse { "(couldn't read the log: ${it.message})" }

    private val PRIVATE = listOf("/data/app/", "ApkAssets")

    /** Routine warnings logged on every start. */
    private val NOISE = listOf(
        "OnBackInvokedCallback", "enableOnBackInvokedCallback", "Unable to match the desired swap behavior",
        "Not starting debugger", "Codec2Client: query -- param skipped",
    )
}

private fun stamp(millis: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
