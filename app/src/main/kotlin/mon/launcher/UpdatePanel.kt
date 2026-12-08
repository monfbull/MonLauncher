package mon.launcher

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
        Headlines(Updates.headlines(release.notes))

        val install = remember { FocusRequester() }
        // Also after a download, which hides the buttons while it runs.
        val downloading = step is Step.Downloading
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

/** The release's "What's new" headlines, one line each. The full notes stay on GitHub. */
@Composable
private fun Headlines(lines: List<String>) {
    if (lines.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        BasicText(
            "What's new",
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 2.dp),
            style = PanelText.row.copy(fontWeight = FontWeight.SemiBold),
        )
        // A long list is cut, so the panel always fits on screen.
        lines.take(MAX_HEADLINES).forEach { line ->
            Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 3.dp)) {
                BasicText("•", Modifier.padding(end = 10.dp), style = PanelText.note)
                BasicText(line, style = PanelText.note, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (lines.size > MAX_HEADLINES) PanelNote("and ${lines.size - MAX_HEADLINES} more", Modifier.padding(top = 2.dp))
    }
}

private const val MAX_HEADLINES = 8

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
