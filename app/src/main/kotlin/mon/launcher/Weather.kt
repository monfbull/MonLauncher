package mon.launcher

import android.content.Context
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mon.launcher.core.City
import mon.launcher.core.Sky
import mon.launcher.core.Weather
import mon.launcher.core.WeatherReading
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Gets the weather from Open-Meteo (free, no key) and keeps the last reading, so it shows straight away
 * after a restart. Only the city's coordinates are sent; the city name is sent only when searching.
 */
class WeatherService(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The saved reading, if it was for this city. */
    fun cached(city: City): WeatherReading? {
        if (prefs.getString(LATITUDE, null) != city.latitude.toString()) return null
        if (prefs.getString(LONGITUDE, null) != city.longitude.toString()) return null
        val sky = prefs.getString(SKY, null)?.let { name -> Sky.entries.firstOrNull { it.name == name } } ?: return null
        return WeatherReading(
            temperature = prefs.getFloat(TEMPERATURE, 0f).toDouble(),
            high = prefs.getFloat(HIGH, 0f).toDouble(),
            low = prefs.getFloat(LOW, 0f).toDouble(),
            sky = sky,
            fetchedAt = prefs.getLong(FETCHED_AT, 0L),
        )
    }

    /** Throws when offline or when the service answers with something unexpected. */
    suspend fun refresh(city: City): WeatherReading = withContext(Dispatchers.IO) {
        val reading = Weather.parseForecast(get(Weather.forecastUrl(city)), System.currentTimeMillis())
        prefs.edit()
            .putString(LATITUDE, city.latitude.toString())
            .putString(LONGITUDE, city.longitude.toString())
            .putFloat(TEMPERATURE, reading.temperature.toFloat())
            .putFloat(HIGH, reading.high.toFloat())
            .putFloat(LOW, reading.low.toFloat())
            .putString(SKY, reading.sky.name)
            .putLong(FETCHED_AT, reading.fetchedAt)
            .apply()
        reading
    }

    suspend fun search(query: String): List<City> = withContext(Dispatchers.IO) {
        val locale = Locale.getDefault()
        Weather.pickMatches(Weather.parseSearch(get(Weather.searchUrl(query, locale.language))), query, locale.country)
    }

    private fun get(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** Cleared by the launcher reset. */
        const val PREFS = "weather"
        private const val LATITUDE = "latitude"
        private const val LONGITUDE = "longitude"
        private const val TEMPERATURE = "temperature"
        private const val HIGH = "high"
        private const val LOW = "low"
        private const val SKY = "sky"
        private const val FETCHED_AT = "fetched_at"
    }
}

private sealed interface Search {
    data object Idle : Search
    data object Searching : Search
    data object Failed : Search
    data class Found(val cities: List<City>) : Search
}

/** Type a city or ZIP code with the TV keyboard, then pick from the matches. */
@Composable
fun CitySearchPanel(onPick: (City) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val service = remember { WeatherService(context) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf<Search>(Search.Idle) }
    var job by remember { mutableStateOf<Job?>(null) }

    fun start() {
        val text = query.trim()
        if (text.isEmpty()) return
        keyboard?.hide()
        job?.cancel()
        search = Search.Searching
        job = scope.launch {
            search = try {
                Search.Found(service.search(text))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logProblem("City search failed", e)
                Search.Failed
            }
        }
    }

    // Near the top, because the TV keyboard floats over the lower half of the screen.
    GlassPanel("Weather city", width = 560.dp, onDismiss = onDismiss, top = 48.dp) {
        // The panel already stays clear of the keyboard, so the window mustn't move or shrink when it opens.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING) }
        val field = remember { FocusRequester() }
        LaunchedEffect(Unit) { awaitFocus { field } }
        var focused by remember { mutableStateOf(false) }
        val lit by animateFloatAsState(if (focused) 1f else 0f, tween(160), label = "fieldLit")
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .focusSurface({ lit }, TILE_CORNER)
                .focusRequester(field)
                .onFocusChanged { focused = it.isFocused }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            singleLine = true,
            textStyle = PanelText.row,
            cursorBrush = SolidColor(Color.White),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { start() }, onDone = { start() }, onGo = { start() }),
            decorationBox = { text ->
                Box {
                    if (query.isEmpty()) BasicText("City name or ZIP code", style = PanelText.value.copy(color = Color.White.copy(alpha = 0.45f)))
                    text()
                }
            },
        )
        when (val state = search) {
            Search.Idle -> if (query.isEmpty()) {
                PanelNote("Type a city name or a ZIP code, then press Search on the keyboard. To narrow down a city, add a comma and the state or country, like \"Lexington, KY\".", Modifier.padding(top = 6.dp))
            }
            Search.Searching -> PanelNote("Searching…", Modifier.padding(top = 6.dp))
            Search.Failed -> PanelNote("Couldn't reach the weather service. Check the internet connection and try again.", Modifier.padding(top = 6.dp))
            is Search.Found -> {
                if (state.cities.isEmpty()) {
                    PanelNote("No places found. Try a ZIP code, or add the state or country after a comma.", Modifier.padding(top = 6.dp))
                } else {
                    val requesters = remember(state) { List(state.cities.size) { FocusRequester() } }
                    LaunchedEffect(state) { awaitFocus { requesters.first() } }
                    // About six rows. Moving down scrolls to the rest.
                    Column(Modifier.heightIn(max = 330.dp).verticalScroll(rememberScrollState())) {
                        state.cities.forEachIndexed { i, city ->
                            PanelChoice(city.fullLabel, requesters[i]) { onPick(city) }
                        }
                    }
                }
            }
        }
        PanelNote(
            "What you type is sent to Open-Meteo to find the place. After that, only its rough location is sent to get the weather.",
            Modifier.padding(top = 10.dp, bottom = 4.dp),
            style = PanelText.note.copy(color = Color.White.copy(alpha = 0.45f)),
        )
    }
}

/** On/off, city and units, opened from the Weather row in Settings. */
@Composable
fun WeatherPanel(settings: LauncherSettings, onChange: (LauncherSettings) -> Unit, onDismiss: () -> Unit) {
    var showCitySearch by remember { mutableStateOf(false) }
    // Only opened while the weather is on: the Settings row turns it on directly.
    GlassPanel("Weather", width = 440.dp, onDismiss = onDismiss) {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { awaitFocus { first } }
        PanelRow(first, onSelect = { showCitySearch = true }) {
            BasicText("City", style = PanelText.row)
            BasicText("${settings.weatherCity?.shortLabel.orEmpty()}  ›", style = PanelText.value, maxLines = 1)
        }
        val fahrenheit = settings.fahrenheit ?: Weather.defaultsToFahrenheit(Locale.getDefault().country)
        PanelRow(
            remember { FocusRequester() },
            onSelect = { onChange(settings.copy(fahrenheit = !fahrenheit)) },
            onAdjust = { onChange(settings.copy(fahrenheit = !fahrenheit)) },
        ) {
            BasicText("Units", style = PanelText.row)
            BasicText(if (fahrenheit) "°F" else "°C", style = PanelText.value)
        }
        // Keeps the city, so turning it back on from Settings needs no search.
        PanelRow(
            remember { FocusRequester() },
            onSelect = {
                onChange(settings.copy(weatherOn = false))
                onDismiss()
            },
        ) {
            BasicText("Disable weather", style = PanelText.row)
        }
    }
    if (showCitySearch) {
        CitySearchPanel(
            onPick = { city ->
                onChange(settings.copy(weatherCity = city))
                showCitySearch = false
            },
            onDismiss = { showCitySearch = false },
        )
    }
}
