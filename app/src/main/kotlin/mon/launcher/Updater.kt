package mon.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import mon.launcher.core.Release
import mon.launcher.core.Updates
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Finds a newer release on GitHub, downloads its APK and hands it to Android's installer, which asks the
 * user to confirm. Only GitHub is contacted, and only to read the latest release and download its APK.
 */
class Updater(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val feed = BuildConfig.UPDATE_FEED_OVERRIDE.ifEmpty { Updates.LATEST_URL }
    private val apk get() = File(File(context.cacheDir, "update").apply { mkdirs() }, Updates.APK_NAME)

    /** The release found by the last check, if it's still newer than this build. */
    fun known(): Release? {
        // A test build's find isn't offered by a normal build, and the other way round.
        if (prefs.getString(FEED, null) != feed) return null
        val version = prefs.getString(VERSION, null) ?: return null
        val release = Release(
            version = version,
            notes = prefs.getString(NOTES, "").orEmpty(),
            apkUrl = prefs.getString(URL_KEY, null) ?: return null,
            apkSize = prefs.getLong(SIZE, 0),
        )
        return release.takeIf { Updates.isNewer(it, BuildConfig.VERSION_NAME) }
    }

    /** A check of another feed doesn't count, so switching builds checks straight away. */
    fun lastCheck(): Long = if (prefs.getString(FEED, null) == feed) prefs.getLong(LAST_CHECK, 0) else 0

    /** The newest release if it's newer than this build, otherwise null. Throws when GitHub can't be reached. */
    suspend fun check(): Release? = withContext(Dispatchers.IO) {
        val connection = URL(feed).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        val json = try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
        val release = Updates.parseLatest(json, allowHttp = BuildConfig.UPDATE_FEED_OVERRIDE.startsWith("http://"))
        prefs.edit().apply {
            putLong(LAST_CHECK, System.currentTimeMillis())
            putString(FEED, feed)
            if (release == null) {
                remove(VERSION)
            } else {
                putString(VERSION, release.version)
                putString(NOTES, release.notes)
                putString(URL_KEY, release.apkUrl)
                putLong(SIZE, release.apkSize)
            }
        }.apply()
        release?.takeIf { Updates.isNewer(it, BuildConfig.VERSION_NAME) }
    }

    /** Can Android's installer be asked? The user allows this once per app, in Android's settings. */
    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /**
     * Android's "Install unknown apps" switch for MonLauncher. False if the TV has no such screen.
     * Android 11 and older close MonLauncher when the switch is turned on, so the time is saved and
     * [resumesAfterPermission] reopens the update when MonLauncher starts again.
     */
    fun openInstallPermission(): Boolean = runCatching {
        prefs.edit().putLong(PERMISSION_ASKED, System.currentTimeMillis()).apply()
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { logProblem("Couldn't open the install permission screen", it) }.isSuccess

    /** True once, if MonLauncher was closed by Android while the user allowed installs a few minutes ago. */
    fun resumesAfterPermission(): Boolean {
        val asked = prefs.getLong(PERMISSION_ASKED, 0)
        if (asked == 0L) return false
        prefs.edit().remove(PERMISSION_ASKED).apply()
        val now = System.currentTimeMillis()
        return asked in (now - 10 * 60_000L)..now && canInstall()
    }

    /** Downloads the APK, reporting 0 to 1 as it goes, and checks it's a newer MonLauncher signed with the same key. */
    suspend fun download(release: Release, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val file = apk
        val partial = File(file.path + ".part")
        val connection = URL(release.apkUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
            connection.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) progress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        } catch (e: Exception) {
            partial.delete()
            throw e
        } finally {
            connection.disconnect()
        }
        file.delete()
        if (!partial.renameTo(file)) throw IOException("Couldn't save the download")
        verify(file)
        file
    }

    private fun verify(file: File) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val downloaded = pm.getPackageArchiveInfo(file.path, flags) ?: bad(file, "The download isn't an app")
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (downloaded.packageName != context.packageName) bad(file, "The download isn't MonLauncher")
        // Android installs the same version code again, but never an older one.
        if (downloaded.longVersionCode < installed.longVersionCode) bad(file, "The download is older than this version")
        val ours = installed.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()
        val theirs = downloaded.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()
        if (ours.isEmpty() || ours != theirs) bad(file, "The download isn't signed with MonLauncher's key")
    }

    private fun bad(file: File, message: String): Nothing {
        file.delete()
        throw UpdateException(message)
    }

    /** Hands the APK to Android, which asks the user to confirm. MonLauncher closes when the update installs. */
    fun install(file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            file.inputStream().use { input ->
                session.openWrite(Updates.APK_NAME, 0, file.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            prefs.edit().putLong(INSTALL_STARTED, System.currentTimeMillis()).remove(PERMISSION_ASKED).apply()
            val status = PendingIntent.getBroadcast(
                context, id,
                Intent(context, UpdateReceiver::class.java).setAction(ACTION_STATUS),
                // Mutable: the installer adds the result to it.
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(status.intentSender)
        }
        _state.value = InstallState.Waiting
    }

    /** Called once the new version runs. Returns true if the update was started from here, recently. */
    fun finishInstall(): Boolean {
        val started = prefs.getLong(INSTALL_STARTED, 0)
        prefs.edit().remove(INSTALL_STARTED).apply()
        apk.delete()
        val now = System.currentTimeMillis()
        return started in (now - 30 * 60_000L)..now
    }

    /** Removes a download left behind by an update that was cancelled or failed. */
    fun clearDownload() {
        apk.delete()
        File(apk.path + ".part").delete()
    }

    companion object {
        const val PREFS = "update"
        const val ACTION_STATUS = "mon.launcher.UPDATE_STATUS"
        private const val LAST_CHECK = "last_check"
        private const val VERSION = "version"
        private const val NOTES = "notes"
        private const val URL_KEY = "url"
        private const val SIZE = "size"
        private const val FEED = "feed"
        private const val INSTALL_STARTED = "install_started"
        private const val PERMISSION_ASKED = "permission_asked"

        private val _state = MutableStateFlow<InstallState>(InstallState.Idle)
        /** What Android's installer last reported, while this process lives. */
        val state: StateFlow<InstallState> = _state

        fun report(next: InstallState) {
            _state.value = next
        }
    }
}

class UpdateException(message: String) : Exception(message)

sealed interface InstallState {
    data object Idle : InstallState
    /** Handed to Android, which is asking the user or installing. */
    data object Waiting : InstallState
    data class Failed(val message: String) : InstallState
}

/**
 * Hears back from Android's installer, and from Android once the new version is in place.
 * After an update, Android brings back whatever app was open before, so this returns to the home screen.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Updater.ACTION_STATUS -> when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm == null) {
                        Updater.report(InstallState.Failed("Android didn't ask to confirm the update."))
                    } else {
                        runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .onFailure {
                                logProblem("Couldn't show Android's install screen", it)
                                Updater.report(InstallState.Failed("Couldn't show Android's install screen."))
                            }
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> Unit // MonLauncher is closed by now. See MY_PACKAGE_REPLACED.
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    Updater(context).clearDownload()
                    Updater.report(InstallState.Idle)
                }
                else -> {
                    val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    logProblem("Update failed: $status $detail", null)
                    Updater(context).clearDownload()
                    Updater.report(InstallState.Failed(installFailure(status)))
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // New code: crashes of the old version shouldn't send the new one to the recovery screen.
                CrashLog.acknowledge(context)
                if (Updater(context).finishInstall()) {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                                .setPackage(context.packageName)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure { logProblem("Couldn't return home after the update", it) }
                }
            }
        }
    }

    private fun installFailure(status: Int) = when (status) {
        PackageInstaller.STATUS_FAILURE_STORAGE -> "There isn't enough free space on the TV."
        PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            "Android wouldn't install this version over the one you have."
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the install."
        else -> "Android couldn't install the update."
    }
}
