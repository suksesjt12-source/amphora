package build.amphora.sdk.internal.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import build.amphora.ui.theme.Amphora
import kotlinx.coroutines.delay

/**
 * Minimal session boot screen. The percentage represents completed runtime milestones,
 * not an invented timer. It reaches 100% only after SessionHost reports Stage.Running.
 */
@Composable
internal fun GameLoadingScreen(
    ui: SessionUi,
    floodColor: Color?,
    onFloodSettled: () -> Unit,
    onRevealed: () -> Unit,
) {
    val colors = Amphora.colors
    val progress = when (ui.stage) {
        Stage.Driver -> 0.12f
        Stage.Launch -> 0.34f
        Stage.Desktop -> 0.56f
        Stage.GameWindow -> 0.82f
        Stage.Running -> 1f
        Stage.Ending -> 1f
        Stage.Failed -> 0f
    }

    LaunchedEffect(floodColor) {
        if (floodColor != null) onFloodSettled()
    }
    LaunchedEffect(ui.stage) {
        if (ui.stage == Stage.Running) {
            delay(BOOT_READY_BEAT_MS)
            onRevealed()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(floodColor ?: colors.canvas),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = ui.title,
                style = MaterialTheme.typography.titleLarge,
                color = colors.text,
            )
            Spacer(Modifier.height(24.dp))
            Text(
                text = "LOADING GAME",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textMuted,
            )
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "${(progress * 100).toInt()}%",
                style = MaterialTheme.typography.titleMedium,
                color = colors.text,
            )
        }
    }
}
