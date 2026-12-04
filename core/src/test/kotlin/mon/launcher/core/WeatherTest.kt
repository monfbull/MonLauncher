package mon.launcher.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeatherTest {
    private val forecast = """
        {"latitude":39.8,"longitude":-89.64,"timezone":"America/Chicago",
         "current":{"time":"2026-12-03T14:00","interval":900,"temperature_2m":12.4,"weather_code":3,"is_day":1},
         "daily":{"time":["2026-12-03"],"temperature_2m_max":[16.1],"temperature_2m_min":[8.3]}}
    """.trimIndent()

    @Test
    fun `a forecast is read into a reading in Celsius`() {
        val reading = Weather.parseForecast(forecast, now = 1000L)
        assertEquals(WeatherReading(12.4, 16.1, 8.3, Sky.Cloudy, 1000L), reading)
    }

    @Test
    fun `night turns clear and partly cloudy skies into their night versions`() {
        val night = forecast.replace("\"weather_code\":3,\"is_day\":1", "\"weather_code\":0,\"is_day\":0")
        assertEquals(Sky.ClearNight, Weather.parseForecast(night, 0L).sky)
        assertEquals(Sky.PartlyCloudyNight, Weather.skyFor(2, isDay = false))
        assertEquals(Sky.Cloudy, Weather.skyFor(3, isDay = false))
    }

    @Test
    fun `a forecast with missing values is rejected`() {
        val broken = forecast.replace("\"temperature_2m\":12.4", "\"temperature_2m\":null")
        assertFailsWith<Exception> { Weather.parseForecast(broken, 0L) }
        assertFailsWith<Exception> { Weather.parseForecast("{\"error\":true,\"reason\":\"x\"}", 0L) }
    }

    @Test
    fun `weather codes map to the icon kinds`() {
        assertEquals(Sky.Fog, Weather.skyFor(45, true))
        assertEquals(Sky.Rain, Weather.skyFor(61, true))
        assertEquals(Sky.Rain, Weather.skyFor(81, true))
        assertEquals(Sky.Snow, Weather.skyFor(73, true))
        assertEquals(Sky.Snow, Weather.skyFor(86, true))
        assertEquals(Sky.Storm, Weather.skyFor(95, true))
        assertEquals(Sky.Cloudy, Weather.skyFor(42, true))
    }

    @Test
    fun `search results keep the service order and label each match`() {
        val json = """
            {"results":[
              {"id":1,"name":"Springfield","latitude":39.80,"longitude":-89.64,"country":"United States","admin1":"Illinois"},
              {"id":2,"name":"Springfield","latitude":37.21,"longitude":-93.29,"country":"United States","admin1":"Missouri"},
              {"id":3,"name":"Singapore","latitude":1.29,"longitude":103.85,"country":"Singapore","admin1":"Singapore"}
            ]}
        """.trimIndent()
        val cities = Weather.parseSearch(json)
        assertEquals(
            listOf("Springfield, Illinois, United States", "Springfield, Missouri, United States", "Singapore, Singapore"),
            cities.map { it.fullLabel },
        )
        assertEquals("Springfield, Illinois", cities[0].shortLabel)
        assertEquals(-89.64, cities[0].longitude)
    }

    @Test
    fun `no matches gives an empty list`() {
        assertEquals(emptyList(), Weather.parseSearch("{\"generationtime_ms\":0.5}"))
    }

    @Test
    fun `coordinates are rounded to two decimals in the forecast request`() {
        val url = Weather.forecastUrl(City("Springfield", "Illinois", "United States", 39.801055, -89.643604))
        assertTrue("latitude=39.80&longitude=-89.64&" in url, url)
    }

    @Test
    fun `the search request encodes the city name`() {
        val url = Weather.searchUrl("  São Paulo ", "pt")
        assertTrue("name=S%C3%A3o+Paulo&" in url, url)
        assertTrue(url.endsWith("&language=pt"), url)
    }

    @Test
    fun `only the name before a comma is sent`() {
        val url = Weather.searchUrl("Lexington, KY", "en")
        assertTrue("name=Lexington&" in url, url)
    }

    private fun city(name: String, region: String, country: String, code: String) =
        City(name, region, country, 0.0, 0.0, code)

    private val lexingtons = listOf(
        city("Lexington", "Kentucky", "United States", "US"),
        city("Lexington", "Ontario", "Canada", "CA"),
        city("Lexington", "Massachusetts", "United States", "US"),
        city("Lexington", "North Carolina", "United States", "US"),
    )

    @Test
    fun `places in the TV's country come first, otherwise in the service's order`() {
        val ordered = listOf(lexingtons[1], lexingtons[0], lexingtons[2])
        assertEquals(
            listOf("Kentucky", "Massachusetts", "Ontario"),
            Weather.pickMatches(ordered, "Lexington", "US").map { it.region },
        )
        assertEquals(ordered, Weather.pickMatches(ordered, "Lexington", ""))
    }

    @Test
    fun `text after a comma narrows by state, state code, region or country`() {
        fun regions(query: String) = Weather.pickMatches(lexingtons, query, "US").map { it.region }
        assertEquals(listOf("Massachusetts"), regions("Lexington, MA"))
        assertEquals(listOf("Massachusetts"), regions("lexington, massach"))
        assertEquals(listOf("North Carolina"), regions("Lexington, nc"))
        assertEquals(listOf("Ontario"), regions("Lexington, Canada"))
        assertEquals(listOf("Ontario"), regions("Lexington, CA"))
        assertEquals(emptyList(), regions("Lexington, Texas"))
    }

    @Test
    fun `at most ten matches are shown`() {
        val many = List(25) { city("Springfield", "Region $it", "United States", "US") }
        assertEquals(Weather.MAX_MATCHES, Weather.pickMatches(many, "Springfield", "US").size)
    }

    @Test
    fun `readings are refreshed after 30 minutes and hidden after 3 hours`() {
        val reading = WeatherReading(10.0, 12.0, 5.0, Sky.Clear, fetchedAt = 0L)
        val minute = 60_000L
        assertFalse(Weather.needsRefresh(reading, 29 * minute))
        assertTrue(Weather.needsRefresh(reading, 30 * minute))
        assertTrue(Weather.needsRefresh(null, 0L))
        assertTrue(Weather.isShowable(reading, 179 * minute))
        assertFalse(Weather.isShowable(reading, 180 * minute))
    }

    @Test
    fun `readings from the future are refetched and not shown`() {
        val reading = WeatherReading(10.0, 12.0, 5.0, Sky.Clear, fetchedAt = 10_000L)
        assertTrue(Weather.needsRefresh(reading, 0L))
        assertFalse(Weather.isShowable(reading, 0L))
    }

    @Test
    fun `degrees are rounded in the chosen unit`() {
        assertEquals(54, Weather.degrees(12.4, fahrenheit = true))
        assertEquals(12, Weather.degrees(12.4, fahrenheit = false))
        assertEquals(0, Weather.degrees(-0.3, fahrenheit = false))
        assertEquals(-50, Weather.degrees(-45.4, fahrenheit = true))
    }

    @Test
    fun `the US uses Fahrenheit and most places use Celsius`() {
        assertTrue(Weather.defaultsToFahrenheit("US"))
        assertTrue(Weather.defaultsToFahrenheit("us"))
        assertFalse(Weather.defaultsToFahrenheit("GB"))
        assertFalse(Weather.defaultsToFahrenheit(""))
    }
}
