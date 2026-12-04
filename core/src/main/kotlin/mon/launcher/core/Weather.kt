package mon.launcher.core

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

/** A place picked from the city search. Only [latitude] and [longitude] are sent when getting the weather. */
data class City(
    val name: String,
    /** State, province or region. Empty when unknown. */
    val region: String,
    val country: String,
    val latitude: Double,
    val longitude: Double,
    /** Two letters, e.g. "US". Only used for sorting search matches, so it isn't saved. */
    val countryCode: String = "",
) {
    /** "Springfield, Illinois", for the Settings row. */
    val shortLabel: String get() = listOf(name, region.takeIf { it != name } ?: "").filter { it.isNotBlank() }.joinToString(", ")

    /** "Springfield, Illinois, United States", for telling search matches apart. */
    val fullLabel: String get() = listOf(shortLabel, country).filter { it.isNotBlank() }.joinToString(", ")
}

/** One weather reading. Temperatures are in °C, converted when shown. */
data class WeatherReading(
    val temperature: Double,
    val high: Double,
    val low: Double,
    val sky: Sky,
    val fetchedAt: Long,
)

enum class Sky { Clear, ClearNight, PartlyCloudy, PartlyCloudyNight, Cloudy, Fog, Rain, Snow, Storm }

object Weather {
    /** A reading this old is fetched again. */
    const val REFRESH_AFTER_MS = 30 * 60_000L
    /** After a failed fetch, try again this much later. */
    const val RETRY_AFTER_MS = 5 * 60_000L
    /** A reading this old is hidden: no weather is better than wrong weather. */
    const val HIDE_AFTER_MS = 3 * 60 * 60_000L

    fun needsRefresh(reading: WeatherReading?, now: Long): Boolean =
        reading == null || now - reading.fetchedAt >= REFRESH_AFTER_MS || reading.fetchedAt > now

    /** Readings from the future mean the clock was changed, so they aren't trusted either. */
    fun isShowable(reading: WeatherReading, now: Long): Boolean =
        now - reading.fetchedAt < HIDE_AFTER_MS && reading.fetchedAt <= now

    /** Countries that use °F. Everywhere else uses °C. */
    private val FAHRENHEIT_COUNTRIES = setOf("US", "LR", "MM", "BS", "BZ", "KY", "PW", "FM", "MH")

    fun defaultsToFahrenheit(country: String): Boolean = country.uppercase(Locale.ROOT) in FAHRENHEIT_COUNTRIES

    /** Whole degrees in the chosen unit. */
    fun degrees(celsius: Double, fahrenheit: Boolean): Int {
        val value = if (fahrenheit) celsius * 9 / 5 + 32 else celsius
        return value.roundToInt()
    }

    /** WMO weather codes, as Open-Meteo reports them. */
    fun skyFor(code: Int, isDay: Boolean): Sky = when (code) {
        0, 1 -> if (isDay) Sky.Clear else Sky.ClearNight
        2 -> if (isDay) Sky.PartlyCloudy else Sky.PartlyCloudyNight
        3 -> Sky.Cloudy
        45, 48 -> Sky.Fog
        in 51..67, in 80..82 -> Sky.Rain
        in 71..77, 85, 86 -> Sky.Snow
        in 95..99 -> Sky.Storm
        else -> Sky.Cloudy
    }

    // Two decimals is about 1 km: plenty for weather, and it doesn't pin down an address.
    private fun coordinate(value: Double) = String.format(Locale.ROOT, "%.2f", value)

    fun forecastUrl(city: City): String =
        "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${coordinate(city.latitude)}&longitude=${coordinate(city.longitude)}" +
            "&current=temperature_2m,weather_code,is_day" +
            "&daily=temperature_2m_max,temperature_2m_min" +
            "&timezone=auto&forecast_days=1"

    /** Matches shown at most. The service is asked for more, since it ranks by population alone. */
    const val MAX_MATCHES = 10
    private const val FETCHED_MATCHES = 40

    /** "Lexington, KY" → "Lexington" and "KY". The service only understands the name. */
    fun splitQuery(query: String): Pair<String, String> {
        val name = query.substringBefore(',').trim()
        val qualifier = query.substringAfter(',', "").trim()
        return name to qualifier
    }

    /** Only the name part of [query] is sent. */
    fun searchUrl(query: String, language: String): String =
        "https://geocoding-api.open-meteo.com/v1/search" +
            "?name=${URLEncoder.encode(splitQuery(query).first, "UTF-8")}&count=$FETCHED_MATCHES&format=json" +
            "&language=${URLEncoder.encode(language.ifBlank { "en" }, "UTF-8")}"

    /**
     * Narrows the service's matches by whatever follows a comma (a state, its US code, a region, a country
     * or its code), then puts places in the TV's own country first. Otherwise keeps the service's order.
     */
    fun pickMatches(cities: List<City>, query: String, homeCountry: String): List<City> {
        val qualifier = splitQuery(query).second.lowercase(Locale.ROOT)
        val narrowed = if (qualifier.isEmpty()) cities else cities.filter { it.matches(qualifier) }
        val home = homeCountry.uppercase(Locale.ROOT)
        return narrowed.sortedBy { if (home.isNotEmpty() && it.countryCode.uppercase(Locale.ROOT) == home) 0 else 1 }
            .take(MAX_MATCHES)
    }

    private fun City.matches(qualifier: String): Boolean {
        val region = region.lowercase(Locale.ROOT)
        val country = country.lowercase(Locale.ROOT)
        val code = countryCode.lowercase(Locale.ROOT)
        return region.startsWith(qualifier) || country.startsWith(qualifier) || code == qualifier ||
            (code == "us" && US_STATES[qualifier.uppercase(Locale.ROOT)]?.lowercase(Locale.ROOT) == region)
    }

    private val US_STATES = mapOf(
        "AL" to "Alabama", "AK" to "Alaska", "AZ" to "Arizona", "AR" to "Arkansas", "CA" to "California",
        "CO" to "Colorado", "CT" to "Connecticut", "DE" to "Delaware", "DC" to "Washington, D.C.", "FL" to "Florida",
        "GA" to "Georgia", "HI" to "Hawaii", "ID" to "Idaho", "IL" to "Illinois", "IN" to "Indiana", "IA" to "Iowa",
        "KS" to "Kansas", "KY" to "Kentucky", "LA" to "Louisiana", "ME" to "Maine", "MD" to "Maryland",
        "MA" to "Massachusetts", "MI" to "Michigan", "MN" to "Minnesota", "MS" to "Mississippi", "MO" to "Missouri",
        "MT" to "Montana", "NE" to "Nebraska", "NV" to "Nevada", "NH" to "New Hampshire", "NJ" to "New Jersey",
        "NM" to "New Mexico", "NY" to "New York", "NC" to "North Carolina", "ND" to "North Dakota", "OH" to "Ohio",
        "OK" to "Oklahoma", "OR" to "Oregon", "PA" to "Pennsylvania", "RI" to "Rhode Island", "SC" to "South Carolina",
        "SD" to "South Dakota", "TN" to "Tennessee", "TX" to "Texas", "UT" to "Utah", "VT" to "Vermont",
        "VA" to "Virginia", "WA" to "Washington", "WV" to "West Virginia", "WI" to "Wisconsin", "WY" to "Wyoming",
        "PR" to "Puerto Rico",
    )

    /** Throws if the response is missing anything the clock shows. */
    fun parseForecast(json: String, now: Long): WeatherReading {
        val root = JSONObject(json)
        val current = root.getJSONObject("current")
        val daily = root.getJSONObject("daily")
        return WeatherReading(
            temperature = current.getDouble("temperature_2m"),
            high = daily.getJSONArray("temperature_2m_max").getDouble(0),
            low = daily.getJSONArray("temperature_2m_min").getDouble(0),
            sky = skyFor(current.getInt("weather_code"), current.optInt("is_day", 1) == 1),
            fetchedAt = now,
        )
    }

    /** Matches in the service's order (most populated first). No matches gives an empty list. */
    fun parseSearch(json: String): List<City> {
        val results = JSONObject(json).optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            val place = results.getJSONObject(i)
            if (!place.has("latitude") || !place.has("longitude")) return@mapNotNull null
            City(
                name = place.optString("name"),
                region = place.optString("admin1"),
                country = place.optString("country"),
                latitude = place.getDouble("latitude"),
                longitude = place.getDouble("longitude"),
                countryCode = place.optString("country_code"),
            )
        }.filter { it.name.isNotBlank() }.distinctBy { it.fullLabel }
    }
}
