package build.amphora.sdk.internal.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import build.amphora.sdk.R
import build.amphora.sdk.internal.window.ScaleMode
import build.amphora.sdk.internal.window.TouchMode
import build.amphora.ui.components.Hairline
import build.amphora.ui.components.Panel
import build.amphora.ui.components.SectionLabel
import build.amphora.ui.components.StatusDot
import build.amphora.ui.components.Tone
import build.amphora.ui.theme.Amphora

internal interface OverlayActions {
    fun resume()

    fun minimize()

    fun keyboard()

    fun end()

    /** The ending screen has covered the game: Wine may go now. */
    fun endCovered()

    fun close()

    fun setScale(mode: ScaleMode)

    fun setHud(mode: HudMode)

    fun setHudCorner(corner: HudCorner)

    fun setHudOpacity(opacity: HudOpacity)

    fun setHudLocked(locked: Boolean)

    fun setMenuHandleVisible(visible: Boolean)

    fun setTouchMode(mode: TouchMode)

    fun setOverlayMode(mode: VirtualOverlayMode)

    fun setKbmPreset(presetId: String)

    fun setKbmBinding(slotId: String, keySpec: String?)

    fun resetKbmBindings()

    fun exportControlProfile(): Boolean

    fun importControlProfile(): Boolean

    fun setGamepadKbmActive(enabled: Boolean)

    fun setGamepadScale(scale: GamepadScale)

    fun setGamepadOpacity(opacity: GamepadOpacity)

    /** Closes the menu and opens the layout editor for the on-screen controls in use. */
    fun editOverlayLayout()

    fun sendShortcutKey(keyCode: Int, metaState: Int = 0)

    fun dismissTrackpadGuide()
}

/** Everything the session shows on top of (or instead of) the Wine desktop. */
@Composable
internal fun SessionOverlay(
    ui: SessionUi,
    actions: OverlayActions,
    gameRect: Rect? = null,
    floodColor: Color? = null,
    continuesHostProgress: Boolean = false,
    onFloodSettled: () -> Unit = {},
    onBootRevealed: () -> Unit = {},
) {
    var lastBootUi by remember { mutableStateOf<SessionUi?>(null) }
    if (ui.stage.booting || ui.stage == Stage.Failed) {
        lastBootUi = ui
    }

    var bootVisible by remember { mutableStateOf(ui.stage.booting || ui.stage == Stage.Failed) }
    // Whether the game has had the screen: ending then shrinks it back into the cover.
    var revealed by remember { mutableStateOf(!bootVisible) }
    LaunchedEffect(ui.stage) {
        when {
            ui.stage.booting || ui.stage == Stage.Failed -> bootVisible = true
            // Running: the boot screen opens onto the game itself and reports when it is done.
            ui.stage == Stage.Ending -> bootVisible = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = ui.stage == Stage.Running && ui.trackpadGuideVisible && !ui.menuOpen && floodColor == null,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(150)),
        ) {
            TrackpadGuideOverlay(onDismiss = actions::dismissTrackpadGuide)
        }
        if (ui.stage == Stage.Running) {
            SessionMenu(ui, actions)
        }
        AnimatedVisibility(
            visible = bootVisible,
            enter = fadeIn(tween(1)),
            exit = if (ui.stage == Stage.Ending) fadeOut(tween(ENDING_FADE_MS)) else ExitTransition.None,
        ) {
            val bootSnapshot =
                if (ui.stage.booting || ui.stage == Stage.Failed) {
                    ui
                } else {
                    lastBootUi?.copy(stage = Stage.Running)
                }
            bootSnapshot?.let {
                if (it.stage == Stage.Failed) {
                    BootScreen(
                        ui = it,
                        actions = actions,
                        gameRect = gameRect,
                        floodColor = floodColor,
                        continuesHostProgress = continuesHostProgress,
                        onFloodSettled = onFloodSettled,
                        onRevealed = {
                            revealed = true
                            bootVisible = false
                            onBootRevealed()
                        },
                    )
                } else {
                    GameLoadingScreen(
                        ui = it,
                        floodColor = floodColor,
                        onFloodSettled = onFloodSettled,
                        onRevealed = {
                            revealed = true
                            bootVisible = false
                            onBootRevealed()
                        },
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = ui.stage == Stage.Ending,
            enter = fadeIn(tween(ENDING_FADE_MS)),
            exit = fadeOut(tween(150)),
        ) {
            EndingScreen(ui, gameRect = gameRect.takeIf { revealed }, onCovered = actions::endCovered)
        }
    }
}

internal const val BOOT_READY_BEAT_MS = 80L
internal const val REVEAL_CHROME_MS = 140L
internal const val REVEAL_PORTAL_MS = 440L

/** From the Running stage to the overlay having nothing left to draw: ready beat, chrome fade, portal. */
internal const val BOOT_REVEAL_TOTAL_MS: Long = BOOT_READY_BEAT_MS + REVEAL_CHROME_MS + REVEAL_PORTAL_MS
internal const val GATHER_HOLD_MS = 0
internal const val GATHER_MS = 360

/** The last quarter of the gather: the flood thins out and leaves its edge behind as the ember. */
internal const val GATHER_FADE_FROM = 0.72f
internal const val STAGGER_ITEM_MS = 190f
internal const val STAGGER_STEP_MS = 32f
internal const val STAGGER_ITEMS = 5
internal const val STAGGER_TOTAL_MS = STAGGER_ITEM_MS + STAGGER_STEP_MS * (STAGGER_ITEMS - 1)

/** The portal's last 180 ms turn what is left of the boot screen into letterbox black. */
internal const val REVEAL_BLACK_FROM = 1f - 180f / REVEAL_PORTAL_MS
internal const val ENDING_FADE_MS = 120
internal const val ENDING_CLOSE_MS = 260
internal const val ENDING_SPREAD_MS = 260
internal const val COMET_MS = 1_600
internal val GatherEasing = CubicBezierEasing(0.20f, 1.0f, 0.32f, 1.0f)
internal val PortalEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
internal val SpreadEasing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
internal val AnchorCorner = 12.dp
internal val EmberGap = 3.dp
internal val EmberWidth = 1.5.dp
internal val StaggerRise = 8.dp

@Composable
private fun TrackpadGuideOverlay(onDismiss: () -> Unit) {
    val colors = Amphora.colors
    Box(
        Modifier
            .fillMaxSize()
            .background(colors.canvas.copy(alpha = 0.50f))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Panel(
            Modifier.widthIn(max = 360.dp).padding(24.dp),
            contentPadding = PaddingValues(20.dp),
        ) {
            SectionLabel(stringResource(R.string.amphora_menu_touch))
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.amphora_trackpad_guide_title),
                style = MaterialTheme.typography.titleLarge,
                color = colors.text,
            )
            Spacer(Modifier.height(12.dp))
            Hairline()
            Spacer(Modifier.height(10.dp))
            val tips = listOf(
                R.string.amphora_trackpad_guide_move,
                R.string.amphora_trackpad_guide_left,
                R.string.amphora_trackpad_guide_drag,
                R.string.amphora_trackpad_guide_right,
                R.string.amphora_trackpad_guide_scroll,
                R.string.amphora_trackpad_guide_keyboard,
            )
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                tips.forEach { res ->
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatusDot(Tone.Accent, modifier = Modifier.padding(top = 7.dp), size = 5.dp)
                        Text(
                            stringResource(res),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.text,
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(R.string.amphora_trackpad_guide_dismiss),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textMuted,
            )
        }
    }
}
