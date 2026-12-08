package mon.launcher

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mon.launcher.core.Release
import mon.launcher.core.Updates
import java.util.Locale

private sealed interface Step {
    data object Ready : Step
    /** Android's "Install unknown apps" screen was opened. */
    data class NeedsPermission(val opened: Boolean) : Step
    data class Downloading(val progress: Float) : Step
    data class Failed(val message: String) : Step
}

/** The release notes, then Install. Install downloads the update and hands it to Android, which asks to confirm. */
@Composable
fun UpdatePanel(release: Release, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val updater = remember { Updater(context) }
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<Step>(Step.Ready) }
    var job by remember { mutableStateOf<Job?>(null) }
    // A failure from an earlier try isn't news.
    remember { if (Updater.state.value is InstallState.Failed) Updater.report(InstallState.Idle) }
    val installState by Updater.state.collectAsState()
    LaunchedEffect(installState) { if (installState is InstallState.Failed) step = Step.Failed((installState as InstallState.Failed).message) }

    fun start() {
        if (job?.isActive == true) return
        if (!updater.canInstall()) {
            step = Step.NeedsPermission(updater.openInstallPermission())
            return
        }
        Updater.report(InstallState.Idle)
        step = Step.Downloading(0f)
        job = scope.launch {
            step = try {
                val file = updater.download(release) { progress -> step = Step.Downloading(progress) }
                updater.install(file)
                Step.Ready
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                Step.Failed(e.message ?: "The download couldn't be used.")
            } catch (e: Exception) {
                logProblem("Update download failed", e)
                Step.Failed("Couldn't download the update. Check the internet connection and try again.")
            }
        }
    }

    GlassPanel("Update", width = 560.dp, onDismiss = onDismiss) {
        BasicText(
            "MonLauncher ${release.version}",
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 2.dp),
            style = PanelText.heading,
        )
        PanelNote("You have ${BuildConfig.VERSION_NAME}" + sizeText(release.apkSize))
        val install = remember { FocusRequester() }
        // Also after a download, which hides the buttons while it runs.
        val downloading = step is Step.Downloading
        Headlines(Updates.headlines(release.notes), below = if (downloading) null else install)

        LaunchedEffect(downloading) { if (!downloading) awaitFocus { install } }
        val waiting = installState == InstallState.Waiting && step == Step.Ready
        when (val current = step) {
            is Step.Downloading -> ProgressBar(current.progress)
            else -> Row(
                Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                PanelButton(if (current is Step.Failed || waiting) "Try again" else "Install", install, onSelect = ::start)
                PanelButton("Not now", remember { FocusRequester() }, onSelect = onDismiss)
            }
        }
        val note = when (val current = step) {
            Step.Ready -> if (waiting) "If Android's install screen closed, press Try again." else null
            is Step.NeedsPermission -> if (current.opened) {
                "Android needs your OK first. Turn on MonLauncher in the screen that opened, then come back and press Install."
            } else {
                "Android needs your OK first. In Android settings, open Apps, then Security & restrictions, then Unknown sources, and turn on MonLauncher."
            }
            is Step.Downloading -> "Downloading… ${(current.progress * 100).toInt()}%"
            is Step.Failed -> current.message
        }
        note?.let { PanelNote(it, Modifier.padding(bottom = 4.dp)) }
    }
}

private fun sizeText(bytes: Long): String =
    if (bytes <= 0) "" else String.format(Locale.getDefault(), "  ·  %.1f MB", bytes / 1_000_000.0)

/**
 * The release's "What's new" headlines, one line each. The full notes stay on GitHub.
 * A long list scrolls inside a box with a scroll bar: Up from the buttons focuses it, then Up and Down
 * scroll, and Down at the end moves on to the buttons.
 */
@Composable
private fun Headlines(lines: List<String>, below: FocusRequester?) {
    if (lines.isEmpty()) return
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val step = with(LocalDensity.current) { 72.dp.toPx() }
    val scrolls = scroll.maxValue > 0
    var focused by remember { mutableStateOf(false) }
    val lit by animateFloatAsState(if (focused) 1f else 0f, tween(160), label = "notesLit")
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        BasicText(
            "What's new",
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 4.dp),
            style = PanelText.row.copy(fontWeight = FontWeight.SemiBold),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(max = NOTES_HEIGHT)
                .focusSurface({ lit }, TILE_CORNER)
                // Down at the end goes to Install, not whichever button is nearest the list's middle.
                .focusProperties { if (below != null) down = below }
                .onFocusChanged { focused = it.isFocused }
                .onKeyEvent {
                    val by = when (it.key) {
                        Key.DirectionUp -> -step
                        Key.DirectionDown -> step
                        else -> return@onKeyEvent false
                    }
                    // At either end the key moves focus on instead.
                    val canMove = if (by < 0) scroll.value > 0 else scroll.value < scroll.maxValue
                    if (canMove && it.type == KeyEventType.KeyDown) scope.launch { scroll.animateScrollBy(by) }
                    canMove
                }
                .then(if (scrolls) Modifier.focusable() else Modifier),
        ) {
            Column(
                Modifier
                    .verticalScroll(scroll)
                    .padding(start = 14.dp, end = if (scrolls) 26.dp else 14.dp, top = 4.dp, bottom = 6.dp),
            ) {
                lines.forEach { line ->
                    Row(Modifier.padding(top = 3.dp)) {
                        BasicText("•", Modifier.padding(end = 10.dp), style = PanelText.note)
                        BasicText(line, style = PanelText.note, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (scrolls) ScrollBar(scroll, { lit }, Modifier.matchParentSize())
        }
    }
}

/** About six headlines. Longer lists scroll. */
private val NOTES_HEIGHT = 176.dp

/** A thin bar on the right showing how much of the list is visible and where. Brighter while focused. */
@Composable
private fun ScrollBar(scroll: ScrollState, lit: () -> Float, modifier: Modifier) {
    Canvas(modifier) {
        val width = 4.dp.toPx()
        val inset = 8.dp.toPx()
        val x = size.width - inset - width
        val trackTop = inset
        val track = size.height - 2 * inset
        if (track <= 0f) return@Canvas
        val radius = CornerRadius(width / 2)
        drawRoundRect(Color.White.copy(alpha = 0.12f), Offset(x, trackTop), Size(width, track), radius)
        // Read while drawing, so scrolling redraws the bar without recomposing.
        val visible = size.height / (size.height + scroll.maxValue)
        val thumb = (track * visible).coerceAtLeast(24.dp.toPx())
        val top = trackTop + (track - thumb) * scroll.value / scroll.maxValue.coerceAtLeast(1)
        drawRoundRect(Color.White.copy(alpha = 0.45f + 0.4f * lit()), Offset(x, top), Size(width, thumb), radius)
    }
}

@Composable
private fun ProgressBar(progress: Float) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 22.dp, bottom = 14.dp)
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color.White.copy(alpha = 0.18f)),
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(Color.White.copy(alpha = 0.9f)))
    }
}
