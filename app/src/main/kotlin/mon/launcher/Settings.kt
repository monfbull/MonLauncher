package mon.launcher

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mon.launcher.core.City
import mon.launcher.core.Release

/** Colors for the glow around the focused app, soft enough to sit with the glass. Saved by name, so the order can change. */
enum class FocusGlow(val label: String, /** Null means the color of the app's logo. */ val color: Color?) {
    MatchApp("Match app", null),
    White("White", Color.White),
    Blue("Blue", Color(0xFF7DB8FF)),
    Green("Green", Color(0xFF7FDC9A)),
    Yellow("Yellow", Color(0xFFFFE08A)),
    Orange("Orange", Color(0xFFFFBE7A)),
    Red("Red", Color(0xFFFF8A80)),
    Pink("Pink", Color(0xFFFFA3C7)),
    Purple("Purple", Color(0xFFCDA4F7)),
}

data class LauncherSettings(
    val soundsOn: Boolean = true,
    val soundVolume: Int = 8,
    /** Wallpaper file name. Null means use the newest wallpaper. */
    val wallpaper: String? = null,
    /** Icon pack package name. Empty means no pack. Null means never chosen. */
    val iconPack: String? = null,
    /** Separate from [weatherCity], so turning the weather off keeps the city. */
    val weatherOn: Boolean = false,
    val weatherCity: City? = null,
    /** Null means follow the TV's region. */
    val fahrenheit: Boolean? = null,
    /** Null means no glow. */
    val focusGlow: FocusGlow? = null,
) {
    val showsWeather get() = weatherOn && weatherCity != null

    companion object {
        const val MAX_VOLUME = 10
    }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load() = LauncherSettings(
        soundsOn = prefs.getBoolean(SOUNDS_ON, true),
        soundVolume = prefs.getInt(SOUND_VOLUME, LauncherSettings().soundVolume),
        wallpaper = prefs.getString(WALLPAPER, null),
        iconPack = if (prefs.contains(ICON_PACK)) prefs.getString(ICON_PACK, "") else null,
        weatherOn = prefs.getBoolean(WEATHER_ON, false),
        weatherCity = loadCity(),
        fahrenheit = if (prefs.contains(FAHRENHEIT)) prefs.getBoolean(FAHRENHEIT, false) else null,
        focusGlow = prefs.getString(FOCUS_GLOW, null)?.let { name -> FocusGlow.entries.firstOrNull { it.name == name } },
    )

    private fun loadCity(): City? {
        val latitude = prefs.getString(CITY_LATITUDE, null)?.toDoubleOrNull() ?: return null
        val longitude = prefs.getString(CITY_LONGITUDE, null)?.toDoubleOrNull() ?: return null
        return City(
            name = prefs.getString(CITY_NAME, null) ?: return null,
            region = prefs.getString(CITY_REGION, "").orEmpty(),
            country = prefs.getString(CITY_COUNTRY, "").orEmpty(),
            latitude = latitude,
            longitude = longitude,
        )
    }

    fun save(settings: LauncherSettings) {
        prefs.edit()
            .putBoolean(SOUNDS_ON, settings.soundsOn)
            .putInt(SOUND_VOLUME, settings.soundVolume)
            .putString(WALLPAPER, settings.wallpaper)
            .putString(FOCUS_GLOW, settings.focusGlow?.name)
            .apply {
                if (settings.iconPack == null) remove(ICON_PACK) else putString(ICON_PACK, settings.iconPack)
                putBoolean(WEATHER_ON, settings.weatherOn)
                if (settings.fahrenheit == null) remove(FAHRENHEIT) else putBoolean(FAHRENHEIT, settings.fahrenheit)
                val city = settings.weatherCity
                if (city == null) {
                    listOf(CITY_NAME, CITY_REGION, CITY_COUNTRY, CITY_LATITUDE, CITY_LONGITUDE).forEach(::remove)
                } else {
                    putString(CITY_NAME, city.name)
                    putString(CITY_REGION, city.region)
                    putString(CITY_COUNTRY, city.country)
                    // Strings, because SharedPreferences has no doubles.
                    putString(CITY_LATITUDE, city.latitude.toString())
                    putString(CITY_LONGITUDE, city.longitude.toString())
                }
            }
            .apply()
    }

    private companion object {
        const val SOUNDS_ON = "sounds_on"
        const val SOUND_VOLUME = "sound_volume"
        const val WALLPAPER = "wallpaper"
        const val ICON_PACK = "icon_pack"
        const val WEATHER_ON = "weather_on"
        const val FAHRENHEIT = "fahrenheit"
        const val FOCUS_GLOW = "focus_glow"
        const val CITY_NAME = "weather_city_name"
        const val CITY_REGION = "weather_city_region"
        const val CITY_COUNTRY = "weather_city_country"
        const val CITY_LATITUDE = "weather_city_latitude"
        const val CITY_LONGITUDE = "weather_city_longitude"
    }
}

/** Opens the system settings app (TV settings on Android TV). */
fun openAndroidSettings(context: Context) {
    runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { logProblem("Couldn't open Android settings", it) }
}

/** The settings panel. Changes apply immediately. */
@Composable
fun SettingsPanel(
    settings: LauncherSettings,
    onChange: (LauncherSettings) -> Unit,
    onOpenWallpapers: () -> Unit,
    onShowWelcome: () -> Unit,
    /** With [customOrder], decides whether the Apps row shows. */
    hiddenCount: Int,
    onOpenHidden: () -> Unit,
    customOrder: Boolean,
    onSortApps: () -> Unit,
    /** A newer release, shown as the first row. */
    update: Release?,
    /** Opening Settings looks for an update, unless it looked a few minutes ago. */
    onCheckUpdate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sounds = LocalSounds.current
    val context = LocalContext.current
    var showDiagnostics by remember { mutableStateOf(false) }
    var showIconPacks by remember { mutableStateOf(false) }
    var showWeather by remember { mutableStateOf(false) }
    var showCitySearch by remember { mutableStateOf(false) }
    var showUpdate by remember { mutableStateOf(false) }
    var showApps by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { onCheckUpdate() }
    val iconPacks = remember { IconPacks(context) }
    // Looked up off the main thread, and again only when the choice changes. Null until loaded.
    val iconPackName by produceState<String?>(null, settings.iconPack) {
        value = withContext(Dispatchers.IO) {
            iconPacks.effective(settings.iconPack)
                ?.let { pack -> iconPacks.installed().firstOrNull { it.packageName == pack }?.label }
                ?: "App icons"
        }
    }
    GlassPanel("Settings", width = 440.dp, onDismiss = onDismiss) {
        val first = remember { FocusRequester() }
        val updateRow = remember { FocusRequester() }
        // The update row, if there was one when Settings opened.
        val updateFirst = remember { update != null }
        LaunchedEffect(Unit) { awaitFocus { if (updateFirst) updateRow else first } }
        update?.let { release ->
            PanelRow(updateRow, onSelect = { showUpdate = true }) {
                BasicText("Update available", style = PanelText.row)
                BasicText("${release.version}  ›", style = PanelText.value, maxLines = 1)
            }
        }
        // Most remotes have no button for this, and MonLauncher replaces the home screen that links to it.
        PanelRow(first, onSelect = { openAndroidSettings(context) }) {
            BasicText("Android settings", style = PanelText.row)
            BasicText("›", style = PanelText.value)
        }
        PanelRow(
            remember { FocusRequester() },
            onSelect = {
                val next = settings.copy(soundsOn = !settings.soundsOn)
                onChange(next)
                if (next.soundsOn) sounds?.clicked()
            },
            clickSound = false,
        ) {
            BasicText("Sound effects", style = PanelText.row)
            BasicText(if (settings.soundsOn) "On" else "Off", style = PanelText.value)
        }
        PanelRow(
            remember { FocusRequester() },
            onAdjust = { step ->
                val volume = (settings.soundVolume + step).coerceIn(0, LauncherSettings.MAX_VOLUME)
                if (volume != settings.soundVolume) {
                    onChange(settings.copy(soundVolume = volume))
                    sounds?.preview()
                }
            },
        ) {
            BasicText("Volume", style = PanelText.row)
            VolumeBar(settings.soundVolume, enabled = settings.soundsOn)
        }
        PanelRow(remember { FocusRequester() }, onSelect = onOpenWallpapers) {
            BasicText("Wallpaper", style = PanelText.row)
            BasicText("›", style = PanelText.value)
        }
        PanelRow(remember { FocusRequester() }, onSelect = { showIconPacks = true }) {
            BasicText("Icon pack", style = PanelText.row)
            BasicText("${iconPackName.orEmpty()}  ›", style = PanelText.value, maxLines = 1)
        }
        val stepGlow = { step: Int ->
            val choices = listOf(null) + FocusGlow.entries
            onChange(settings.copy(focusGlow = choices[(choices.indexOf(settings.focusGlow) + step).mod(choices.size)]))
        }
        PanelRow(
            remember { FocusRequester() },
            onSelect = { stepGlow(1) },
            onAdjust = { step ->
                stepGlow(step)
                sounds?.stepped()
            },
        ) {
            BasicText("Focus Glow", style = PanelText.row)
            GlowChoice(settings.focusGlow)
        }
        // Only when there's something in it.
        if (hiddenCount > 0 || customOrder) {
            PanelRow(remember { FocusRequester() }, onSelect = { showApps = true }) {
                BasicText("Apps", style = PanelText.row)
                BasicText(if (hiddenCount > 0) "$hiddenCount hidden  ›" else "›", style = PanelText.value)
            }
        }
        PanelRow(
            remember { FocusRequester() },
            onSelect = {
                when {
                    settings.showsWeather -> showWeather = true
                    // Turned on by picking a city. Cancelling the search leaves it off.
                    settings.weatherCity == null -> showCitySearch = true
                    else -> onChange(settings.copy(weatherOn = true))
                }
            },
        ) {
            BasicText("Weather", style = PanelText.row)
            BasicText(if (settings.showsWeather) "On  ›" else "Off", style = PanelText.value)
        }
        PanelRow(remember { FocusRequester() }, onSelect = { showDiagnostics = true }) {
            BasicText("About & diagnostics", style = PanelText.row)
            BasicText("${BuildConfig.VERSION_NAME}  ›", style = PanelText.value)
        }
    }
    if (showApps) {
        AppsSettingsPanel(hiddenCount, onOpenHidden, customOrder, onSortApps, onDismiss = { showApps = false })
    }
    if (showUpdate) update?.let { UpdatePanel(it, onDismiss = { showUpdate = false }) }
    if (showWeather) WeatherPanel(settings, onChange, onDismiss = { showWeather = false })
    if (showCitySearch) {
        CitySearchPanel(
            onPick = { city ->
                onChange(settings.copy(weatherOn = true, weatherCity = city))
                showCitySearch = false
            },
            onDismiss = { showCitySearch = false },
        )
    }
    if (showDiagnostics) DiagnosticsPanel(onShowWelcome = onShowWelcome, onDismiss = { showDiagnostics = false })
    if (showIconPacks) {
        IconPackPanel(
            iconPacks = iconPacks,
            choice = settings.iconPack,
            onPick = { pack -> onChange(settings.copy(iconPack = pack ?: "")) },
            onDismiss = { showIconPacks = false },
        )
    }
}

/** Hidden apps and the app order, opened from the Apps row in Settings. */
@Composable
private fun AppsSettingsPanel(
    hiddenCount: Int,
    onOpenHidden: () -> Unit,
    customOrder: Boolean,
    onSortApps: () -> Unit,
    onDismiss: () -> Unit,
) {
    GlassPanel("Apps", width = 440.dp, onDismiss = onDismiss) {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { awaitFocus { first } }
        // The way back to hidden apps when no app is left on the grid.
        if (hiddenCount > 0) {
            PanelRow(first, onSelect = onOpenHidden) {
                BasicText("Hidden apps", style = PanelText.row)
                BasicText("$hiddenCount  ›", style = PanelText.value)
            }
        }
        // Shows only once apps have been rearranged.
        if (customOrder) {
            PanelRow(if (hiddenCount > 0) remember { FocusRequester() } else first, onSelect = onSortApps) {
                BasicText("Sort apps A to Z", style = PanelText.row)
            }
        }
    }
}

/** Stands for a color that changes with the app. Ends on the color it starts with, so there's no seam. */
private val ALL_COLORS = Brush.sweepGradient((FocusGlow.entries.mapNotNull { it.color } - Color.White).let { it + it.first() })

/** The glow's color, as a dot, and its name. */
@Composable
private fun GlowChoice(glow: FocusGlow?) {
    val arrow = PanelText.row.copy(color = Color.White.copy(alpha = 0.5f))
    Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText("‹", style = arrow)
        if (glow != null) {
            val dot = RoundedCornerShape(50)
            Box(Modifier.size(12.dp).then(glow.color?.let { Modifier.background(it, dot) } ?: Modifier.background(ALL_COLORS, dot)))
        }
        BasicText(glow?.label ?: "Off", style = PanelText.value)
        BasicText("›", style = arrow)
    }
}

@Composable
private fun VolumeBar(level: Int, enabled: Boolean) {
    val alpha = if (enabled) 1f else 0.35f
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText("‹", style = PanelText.row.copy(color = Color.White.copy(alpha = 0.5f * alpha)))
        Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(LauncherSettings.MAX_VOLUME) { i ->
                val lit = i < level
                Box(
                    Modifier
                        .width(9.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = (if (lit) 0.9f else 0.18f) * alpha)),
                )
            }
        }
        BasicText("›", style = PanelText.row.copy(color = Color.White.copy(alpha = 0.5f * alpha)))
    }
}
