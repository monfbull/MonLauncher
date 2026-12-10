package mon.launcher

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import mon.launcher.core.Weather
import mon.launcher.core.WeatherReading
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clock in 12- or 24-hour format, with the date in the device locale's order.
 * The weather goes underneath when [weather] is set and recent enough. Until then, [weatherLoading]
 * shows that it's on its way, e.g. right after turning it on.
 */
@Composable
fun Clock(weather: WeatherReading?, weatherLoading: Boolean, fahrenheit: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = Date()
            delay(60_000L - System.currentTimeMillis() % 60_000L)
        }
    }
    // Rebuilt every minute to pick up changes to the time format, locale, or time zone.
    val formats = remember(now) {
        val locale = Locale.getDefault()
        val is24Hour = DateFormat.is24HourFormat(context)
        Triple(
            SimpleDateFormat(if (is24Hour) "HH:mm" else "h:mm", locale),
            if (is24Hour) null else SimpleDateFormat("a", locale),
            SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "EEEEMMMMd"), locale),
        )
    }
    val shadow = Shadow(Color.Black.copy(alpha = 0.4f), Offset(0f, 1.5f), 12f)
    // Time on top, date underneath, both right-aligned. The time's top lines up with the settings button.
    Column(modifier, horizontalAlignment = Alignment.End) {
        Row {
            BasicText(
                formats.first.format(now),
                Modifier.alignByBaseline(),
                style = TextStyle(
                    color = Color.White,
                    fontFamily = Inter,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 46.sp,
                    letterSpacing = (-0.8).sp,
                    shadow = shadow,
                ),
            )
            formats.second?.let { amPm ->
                BasicText(
                    amPm.format(now),
                    Modifier.alignByBaseline().padding(start = 6.dp),
                    style = TextStyle(
                        color = Color.White.copy(alpha = 0.85f),
                        fontFamily = Inter,
                        fontWeight = FontWeight.Medium,
                        fontSize = 18.sp,
                        shadow = shadow,
                    ),
                )
            }
        }
        val small = TextStyle(
            color = Color.White.copy(alpha = 0.8f),
            fontFamily = Inter,
            fontWeight = FontWeight.Medium,
            fontSize = 20.sp,
            letterSpacing = 0.1.sp,
            shadow = shadow,
        )
        BasicText(formats.third.format(now), Modifier.padding(top = 2.dp), style = small)
        // Rechecked on every minute tick, so an old reading disappears without a refresh. Uses the real time,
        // not [now]: that can be up to a minute behind, which would make a brand-new reading look like it's
        // from the future and hide it until the next tick.
        val reading = weather?.takeIf { Weather.isShowable(it, System.currentTimeMillis()) }
        // Only after a second of waiting, so a quick load goes straight to the weather without a flash.
        val waiting = reading == null && weatherLoading
        var waitedLong by remember { mutableStateOf(false) }
        LaunchedEffect(waiting) {
            waitedLong = false
            if (waiting) {
                delay(1_000)
                waitedLong = true
            }
        }
        if (waiting && waitedLong) {
            // Same height and gap as the weather line, so nothing moves when the reading arrives.
            Row(Modifier.padding(top = 10.dp).height(24.dp), verticalAlignment = Alignment.CenterVertically) {
                val pulse by rememberInfiniteTransition(label = "weatherLoading").animateFloat(
                    initialValue = 0.35f,
                    targetValue = 0.7f,
                    animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
                    label = "weatherPulse",
                )
                // Faded through its color, not a layer: a layer cuts the shadow off at the text's edges.
                BasicText(
                    "Loading weather…",
                    style = small.copy(color = Color.White.copy(alpha = pulse)),
                    overflow = TextOverflow.Visible,
                )
            }
        }
        reading?.let { reading ->
            // A bigger gap than above the date: it belongs to the block, but it's a separate thing.
            // The row is a touch shorter than a line of this text. Text that doesn't fit is cut off at its
            // edges by default, shadow included, which left the shadow as a box around the numbers. So
            // these aren't cut off.
            Row(Modifier.padding(top = 10.dp).height(24.dp), verticalAlignment = Alignment.CenterVertically) {
                WeatherIcon(reading.sky, Modifier.size(24.dp))
                BasicText(
                    "${Weather.degrees(reading.temperature, fahrenheit)}°",
                    Modifier.padding(start = 8.dp),
                    style = small,
                    overflow = TextOverflow.Visible,
                )
                BasicText(
                    "${Weather.degrees(reading.high, fahrenheit)}° / ${Weather.degrees(reading.low, fahrenheit)}°",
                    Modifier.padding(start = 16.dp),
                    style = small.copy(color = Color.White.copy(alpha = 0.6f)),
                    overflow = TextOverflow.Visible,
                )
            }
        }
    }
}
