package mon.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mon.launcher.core.Action
import mon.launcher.core.Focus
import mon.launcher.core.Home
import mon.launcher.core.Place
import mon.launcher.core.Release
import mon.launcher.core.Updates
import mon.launcher.core.Weather
import mon.launcher.core.WeatherReading
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var apps: AppSource
    private lateinit var store: StateStore
    private lateinit var images: TileImages
    private lateinit var iconPacks: IconPacks
    private lateinit var sounds: Sounds
    private lateinit var settingsStore: SettingsStore
    private lateinit var wallpapers: WallpaperLibrary
    private lateinit var weatherService: WeatherService
    private lateinit var updater: Updater

    private var home by mutableStateOf<Home?>(null)
    private var wallpaper by mutableStateOf<WallpaperImages?>(null)
    private var focusRequest by mutableStateOf<FocusRequest?>(null)
    private var homePresses by mutableIntStateOf(0)
    /** True while another app or screen covers the launcher. */
    private var leftForApp = false
    private var settings by mutableStateOf(LauncherSettings())
    /** The latest reading for the chosen city, however old. The clock decides whether it's recent enough. */
    private var weather by mutableStateOf<WeatherReading?>(null)
    /** True while a fetch is in progress, so the clock can say so when it has nothing to show yet. */
    private var weatherLoading by mutableStateOf(false)
    /** A newer release on GitHub, from the last check. */
    private var update by mutableStateOf<Release?>(null)
    /** Reopens the update panel after Android closed MonLauncher to turn on installs. */
    private var resumeUpdate by mutableStateOf(false)
    private lateinit var welcome: WelcomeStore
    private var showWelcome by mutableStateOf(false)
    private var wallpaperLoad: Job? = null
    /** Stops the same wallpaper from loading twice. */
    private var wallpaperLoading: String? = null
    /** No key pressed for [IDLE_MS]: a video wallpaper pauses until the next key. */
    private var idle by mutableStateOf(false)
    private var idleTimer: Job? = null
    /** Makes the video wallpaper's glass frames. */
    private var trackJob: Job? = null
    /** Versions of wallpapers that couldn't be shown, so they aren't tried on every return to Home. */
    private val brokenWallpapers = HashSet<String>()
    /** When true, the lateinit fields are not set. */
    private var recovering = false
    /** Set when [onTrimMemory] dropped the grid pictures, so they're loaded again on return. */
    private var picturesTrimmed = false

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // An update can bring a new banner or icon.
            if (!recovering) intent.data?.schemeSpecificPart?.let(images::forget)
            refreshApps()
        }
    }

    /** Android's count of package changes as of the last app list read. See [packagesChangedSinceRead]. */
    private var packageSequence = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CrashLog.inCrashLoop(this)) {
            recovering = true
            setContent {
                RecoveryScreen(
                    onTryAgain = { CrashLog.acknowledge(this); recreate() },
                    onReset = { CrashLog.acknowledge(this); resetLauncher(); recreate() },
                )
            }
            return
        }
        apps = AppSource(this)
        store = StateStore(this)
        iconPacks = IconPacks(this)
        images = TileImages(apps, iconPacks, TileArtSizes(resources.displayMetrics.density), lifecycleScope)
        sounds = Sounds(this)
        settingsStore = SettingsStore(this)
        wallpapers = WallpaperLibrary(this)
        settings = settingsStore.load()
        welcome = WelcomeStore(this)
        showWelcome = !welcome.seen
        sounds.settings = settings
        weatherService = WeatherService(this)
        weather = settings.weatherCity?.let(weatherService::cached)
        updater = Updater(this)
        update = updater.known()
        resumeUpdate = updater.resumesAfterPermission() && update != null

        setContent {
            CompositionLocalProvider(LocalSounds provides sounds) {
                HomeScreen(
                    home = home,
                    wallpaper = wallpaper,
                    images = images,
                    focusRequest = focusRequest,
                    homePresses = homePresses,
                    onFocusHandled = { focusRequest = null },
                    onLaunch = ::launch,
                    onAction = ::perform,
                    settings = settings,
                    weather = weather.takeIf { settings.showsWeather },
                    weatherLoading = weatherLoading && settings.showsWeather,
                    onSettingsChange = ::changeSettings,
                    wallpapers = wallpapers,
                    onPickWallpaper = { file ->
                        changeSettings(settings.copy(wallpaper = file.name))
                        refreshWallpaper()
                    },
                    onWallpapersChanged = ::refreshWallpaper,
                    onReorder = { move -> home?.let { update(it.withOrder(move)) } },
                    onSortApps = {
                        home?.let { current ->
                            update(current.sortedAlphabetically())
                            // Show the result.
                            focusRequest = FocusRequest(Focus.GridStart)
                        }
                    },
                    update = update,
                    onCheckUpdate = ::checkUpdateSoon,
                    resumeUpdate = resumeUpdate,
                    onUpdateResumed = { resumeUpdate = false },
                    showWelcome = showWelcome,
                    onShowWelcome = { showWelcome = true },
                    onWelcomeDone = {
                        welcome.markSeen()
                        showWelcome = false
                    },
                    idle = idle,
                    onActive = ::restartIdleTimer,
                )
            }
        }
        // The theme's black window background shows until the first frame. After that the home screen
        // covers the whole window, so filling it first would be wasted work on every frame.
        window.setBackgroundDrawable(null)

        registerReceiver(packageReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        })
        // Apps on storage that's mounted after boot. These broadcasts carry no package data.
        registerReceiver(packageReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE)
            addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
        })

        val missing = mediaPermissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)

        keepWeatherFresh()
        keepUpdateChecked()

        // Read now: onResume clears it before the coroutine below gets past its first disk read.
        val returnWasPending = store.returnPending()
        lifecycleScope.launch {
            val pack = iconPacks.effective(settings.iconPack)
            images.pack = pack
            packagesChangedSinceRead()
            // Read together: the home screen waits for both.
            val catalog = async(Dispatchers.IO) { iconPacks.catalog(pack) }
            val installed = withContext(Dispatchers.IO) { apps.installed() }
            val loaded = Home.start(installed, store.load(), DEFAULT_DOCK, catalog.await())
            val started = loaded.forget(withContext(Dispatchers.IO) { uninstalled(loaded) })
            store.save(started.saved)
            home = started
            // If the process died while an app was open, focus that app's tile.
            // After a reboot or a launcher crash, focus the dock.
            val crashedSinceLaunch = CrashLog.lastCrashAt(this@MainActivity) > store.openedAt()
            val resume = store.openedSinceBoot() && returnWasPending && !crashedSinceLaunch
            focusRequest = FocusRequest(if (resume) started.returnFocus else started.homeFocus)
            // The dock, then the whole grid, so the first scroll through the grid doesn't load pictures
            // while it moves. Hidden apps load when their page opens. The dock is asked for again at the
            // end: those are cache hits, which mark the dock pictures as most recent, so with many apps the
            // cache drops grid pictures first.
            images.preload(started.dock + started.grid + started.dock)
        }
    }

    override fun onResume() {
        super.onResume()
        if (recovering) return
        leftForApp = false
        store.clearReturnPending()
        // packageReceiver catches installs, removals and changes while the process is alive. This cheap
        // check covers anything it missed, without re-reading every app's label on each return to Home.
        if (packagesChangedSinceRead()) refreshApps()
        refreshWallpaper()
        restartIdleTimer()
        // Load the grid pictures again in the background, so opening and scrolling the grid doesn't load
        // them while it moves. The dock's were kept. Hidden apps load when their page opens, as at start.
        if (picturesTrimmed) {
            picturesTrimmed = false
            home?.let { current -> lifecycleScope.launch { images.preload(current.grid + current.dock) } }
        }
    }

    private fun restartIdleTimer() {
        idle = false
        idleTimer?.cancel()
        idleTimer = lifecycleScope.launch {
            kotlinx.coroutines.delay(IDLE_MS)
            idle = true
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!recovering) refreshWallpaper()
    }

    /**
     * Home pressed.
     * Coming back from an app opened here focuses its tile.
     * Coming back from anything else keeps focus.
     * Pressing Home on the launcher closes overlays and focuses the dock.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val current = home ?: return
        if (leftForApp) {
            // onResume (which clears the pending return) runs after this.
            if (store.returnPending()) focusRequest = FocusRequest(current.returnFocus)
        } else {
            homePresses++
            focusRequest = FocusRequest(current.homeFocus)
        }
    }

    override fun onStop() {
        super.onStop()
        leftForApp = true
    }

    /**
     * While another app is in front, a smaller launcher is less likely to be killed, which saves a
     * cold start when Home is pressed. The dock pictures and the wallpaper stay, because they're
     * what shows first on return.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (recovering || level < TRIM_MEMORY_UI_HIDDEN) return
        wallpapers.clearThumbnails()
        images.keepOnly(home?.dock.orEmpty())
        picturesTrimmed = true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!recovering && event.action == KeyEvent.ACTION_DOWN && event.keyCode in ARROW_KEYS) sounds.arrowPressed()
        if (!recovering && event.action == KeyEvent.ACTION_DOWN) restartIdleTimer()
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        if (!recovering) {
            sounds.release()
            unregisterReceiver(packageReceiver)
        }
        super.onDestroy()
    }

    /**
     * Only while the launcher is on screen, so nothing runs while another app is open. Coming back to
     * Home with a reading older than [Weather.REFRESH_AFTER_MS] fetches a new one straight away.
     */
    private fun keepWeatherFresh() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { settings.weatherCity.takeIf { settings.weatherOn } }.collectLatest { city ->
                    city ?: return@collectLatest
                    while (true) {
                        val now = System.currentTimeMillis()
                        val current = weather
                        val wait = if (current == null || Weather.needsRefresh(current, now)) {
                            weatherLoading = true
                            try {
                                weather = weatherService.refresh(city)
                                Weather.REFRESH_AFTER_MS
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Offline, or the service is down. The last reading stays until it's too old.
                                logProblem("Couldn't get the weather", e)
                                Weather.RETRY_AFTER_MS
                            } finally {
                                // Also when cancelled: weather turned off, city changed, or the launcher left the screen.
                                weatherLoading = false
                            }
                        } else {
                            current.fetchedAt + Weather.REFRESH_AFTER_MS - now
                        }
                        delay(wait)
                    }
                }
            }
        }
    }

    /** Once a day, and only while the launcher is on screen, like the weather. */
    private fun keepUpdateChecked() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val now = System.currentTimeMillis()
                    val last = updater.lastCheck()
                    val wait = if (Updates.needsCheck(last, now)) {
                        try {
                            update = updater.check()
                            Updates.CHECK_EVERY_MS
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logProblem("Couldn't check for updates", e)
                            Updates.RETRY_AFTER_MS
                        }
                    } else {
                        last + Updates.CHECK_EVERY_MS - now
                    }
                    delay(wait)
                }
            }
        }
    }

    /** When Settings opens. Skipped if the last check was only a few minutes ago. */
    private fun checkUpdateSoon() {
        if (!Updates.needsCheck(updater.lastCheck(), System.currentTimeMillis(), Updates.SETTINGS_CHECK_AFTER_MS)) return
        lifecycleScope.launch {
            try {
                update = updater.check()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logProblem("Couldn't check for updates", e)
            }
        }
    }

    /** Resets dock, hidden apps, settings and caches. Wallpaper photos and videos are kept. */
    private fun resetLauncher() {
        listOf("home", "settings", WeatherService.PREFS, Updater.PREFS).forEach { getSharedPreferences(it, MODE_PRIVATE).edit().clear().commit() }
        wallpaperCacheRoot(this).deleteRecursively()
        blurTrackRoot(this).deleteRecursively()
        cacheDir.listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    /**
     * True if any app was installed, updated or removed since the last call. Doesn't query the app list.
     * Each call moves the mark forward, so call it just before reading the app list too.
     */
    private fun packagesChangedSinceRead(): Boolean {
        val changes = packageManager.getChangedPackages(packageSequence) ?: return false
        packageSequence = changes.sequenceNumber
        return true
    }

    private fun refreshApps() {
        if (home == null) return
        packagesChangedSinceRead()
        lifecycleScope.launch {
            val pack = iconPacks.effective(settings.iconPack)
            val (installed, catalog) = withContext(Dispatchers.IO) { apps.installed() to iconPacks.catalog(pack) }
            // Reconcile against the current state so changes made during the query aren't lost.
            val reconciled = home?.reconcile(installed, catalog) ?: return@launch
            val gone = withContext(Dispatchers.IO) { uninstalled(reconciled) }
            // Together with the new tiles, so each one loads its picture once, for the new pack.
            images.pack = pack
            home?.let { update(it.reconcile(installed, catalog).forget(gone)) }
        }
    }

    /** Missing dock and hidden apps that are uninstalled, not just disabled or on unmounted storage. */
    private fun uninstalled(home: Home): Set<String> = home.missing.filterTo(HashSet(), apps::isUninstalled)

    private fun refreshWallpaper() {
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) { wallpaperCandidates() }
            val version = candidates.firstOrNull()?.second
            if (version == wallpaper?.version || (version != null && version == wallpaperLoading)) return@launch
            wallpaperLoad?.cancel()
            // Stopped now: a new video's first frame can't be read while the old one's glass frames are made.
            trackJob?.cancel()
            wallpaperLoading = version
            wallpaperLoad = launch {
                // The chosen one, else the next that works. A broken one is remembered and skipped.
                for ((file, fileVersion) in candidates) {
                    val loaded = withContext(Dispatchers.Default) {
                        runCatching { Wallpaper.load(wallpaperCacheRoot(this@MainActivity), file) }
                            .onFailure { e -> logProblem("Couldn't load wallpaper ${file.name}", e) }
                            .getOrNull()
                    }
                    if (loaded == null) {
                        logProblem("Wallpaper ${file.name} couldn't be shown")
                        brokenWallpapers += fileVersion
                        continue
                    }
                    wallpaper = loaded.images
                    wallpaperLoading = null
                    loadBlurTrack(loaded.images.video)
                    loaded.saveToCache?.let { withContext(Dispatchers.IO) { it() } }
                    return@launch
                }
                wallpaper = null
                wallpaperLoading = null
                loadBlurTrack(null)
            }
        }
    }

    /** A video's glass frames are made after its poster is showing: it can take a minute. */
    private fun loadBlurTrack(video: VideoWallpaper?) {
        trackJob?.cancel()
        if (video == null) return
        trackJob = lifecycleScope.launch {
            val job = coroutineContext[Job]
            val track = withContext(Dispatchers.IO) {
                runCatching { BlurTrack.load(this@MainActivity, blurTrackRoot(this@MainActivity), video.file, video.durationMs, { job?.isActive == true }, background = true) }
                    .onFailure { logProblem("Couldn't load the glass frames for ${video.file.name}", it) }
                    .getOrNull()
            }
            video.track = track
        }
    }

    /** The chosen wallpaper first, then the rest of the library, without ones that couldn't be shown. */
    private fun wallpaperCandidates(): List<Pair<File, String>> {
        wallpapers.seedDefault()
        val chosen = settings.wallpaper?.let { File(wallpapers.folder, it) }?.takeIf { it.exists() }
        return (listOfNotNull(chosen) + wallpapers.list())
            .distinct()
            .map { it to wallpaperVersion(it) }
            .filter { it.second !in brokenWallpapers }
    }

    private fun launch(packageName: String, place: Place) {
        home?.let { update(it.launched(packageName, place)) }
        store.markOpened()
        apps.launch(packageName)
    }

    private fun perform(action: Action, packageName: String, place: Place) {
        when (action) {
            Action.AppInfo -> apps.openAppInfo(packageName)
            Action.Uninstall -> apps.uninstall(packageName)
            else -> Unit
        }
        val change = home?.perform(action, packageName, place) ?: return
        update(change.home)
        focusRequest = FocusRequest(change.focus)
    }

    private fun changeSettings(next: LauncherSettings) {
        val packChanged = next.iconPack != settings.iconPack
        // Before settings changes, so the weather loop restarts with the new city's reading.
        if (next.weatherCity != settings.weatherCity) weather = next.weatherCity?.let(weatherService::cached)
        settings = next
        sounds.settings = next
        settingsStore.save(next)
        if (packChanged) refreshApps()
    }

    private fun update(next: Home) {
        home = next
        store.save(next.saved)
    }
}

/** A video wallpaper pauses after this long without a key press. */
private const val IDLE_MS = 5 * 60_000L

private val ARROW_KEYS = setOf(
    KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT,
    KeyEvent.KEYCODE_DPAD_RIGHT,
)

/** Not a data class, so requesting the same target twice still triggers. */
class FocusRequest(val target: Focus)
