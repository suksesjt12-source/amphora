package build.amphora.sdk.internal.session

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import build.amphora.sdk.R
import build.amphora.sdk.internal.window.ScaleMode
import build.amphora.sdk.internal.window.TouchMode
import build.amphora.ui.components.AmphoraButton
import build.amphora.ui.components.AmphoraSideSheet
import build.amphora.ui.components.AmphoraSwitch
import build.amphora.ui.components.ButtonKind
import build.amphora.ui.components.ButtonSize
import build.amphora.ui.components.Chip
import build.amphora.ui.components.CodeWell
import build.amphora.ui.components.Hairline
import build.amphora.ui.components.SectionLabel
import build.amphora.ui.components.Segmented
import build.amphora.ui.components.StatusDot
import build.amphora.ui.components.Tone
import build.amphora.ui.components.focusableClick
import build.amphora.ui.components.verticalScrollEdgeFade
import build.amphora.ui.format.Formats
import build.amphora.ui.theme.Amphora
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private enum class SessionMenuTab { Display, Controls, Session }

private data class MenuTelemetry(val rssMiB: Long? = null, val batteryTempC: Float? = null)

@Composable
internal fun SessionMenu(ui: SessionUi, actions: OverlayActions) {
    val colors = Amphora.colors
    val context = LocalContext.current
    var activeTab by remember { mutableStateOf(SessionMenuTab.Display) }
    var confirmEnd by remember { mutableStateOf(false) }
    var editingKeymap by remember { mutableStateOf(false) }
    var pickingSlot by remember { mutableStateOf<KbmBindingSlot?>(null) }
    val resumeFocus = remember { FocusRequester() }
    // Keys and a controller land on Resume; a finger that opened the menu parks no focus (and no
    // ring) anywhere. A touch-opened menu still gets it on its first key press.
    val keyInput = LocalInputModeManager.current.inputMode != InputMode.Touch

    LaunchedEffect(ui.menuOpen) {
        if (!ui.menuOpen) {
            confirmEnd = false
            editingKeymap = false
            pickingSlot = null
        }
    }
    BackHandler(enabled = ui.menuOpen && (pickingSlot != null || editingKeymap)) {
        if (pickingSlot != null) {
            pickingSlot = null
        } else {
            editingKeymap = false
        }
    }
    LaunchedEffect(ui.menuOpen, keyInput) {
        if (ui.menuOpen && keyInput) runCatching { resumeFocus.requestFocus() }
    }

    val telemetry by produceState(MenuTelemetry(), ui.menuOpen) {
        if (!ui.menuOpen) return@produceState
        val pkg = context.packageName
        while (isActive) {
            val temp = readBatteryTempC(context)
            val rss = withContext(Dispatchers.IO) { readWineRssMiB(hostPackage = pkg) }
            value = MenuTelemetry(rssMiB = rss, batteryTempC = temp)
            delay(1000)
        }
    }

    AmphoraSideSheet(
        visible = ui.menuOpen,
        onDismiss = actions::resume,
        width = if (Amphora.compact) null else 388.dp,
        scrimAlpha = 0.30f,
        contentPadding = PaddingValues(18.dp),
    ) {
        SessionHeader(ui = ui, telemetry = telemetry)
        Spacer(Modifier.height(14.dp))
        if (editingKeymap) {
            KbmKeymapEditor(
                ui = ui,
                pickingSlot = pickingSlot,
                onPickSlot = { pickingSlot = it },
                onSetBinding = { slot, spec ->
                    actions.setKbmBinding(slot.id, spec)
                    pickingSlot = null
                },
                onResetAll = actions::resetKbmBindings,
                onBack = {
                    if (pickingSlot != null) {
                        pickingSlot = null
                    } else {
                        editingKeymap = false
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            Segmented(
                options = SessionMenuTab.entries,
                selected = activeTab,
                onSelect = {
                    activeTab = it
                    confirmEnd = false
                },
                label = { tabLabel(context, it) },
                modifier = Modifier.fillMaxWidth(),
                stretch = true,
            )
            Spacer(Modifier.height(12.dp))
            Hairline()
            val bodyScroll = rememberScrollState()
            // Each tab opens at its top, not at the previous tab's scroll position.
            LaunchedEffect(activeTab) { bodyScroll.scrollTo(0) }
            Column(
                modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScrollEdgeFade(bodyScroll)
                    .verticalScroll(bodyScroll)
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                when (activeTab) {
                    SessionMenuTab.Display -> DisplayTab(ui = ui, actions = actions)
                    SessionMenuTab.Controls -> ControlsTab(
                        ui = ui,
                        actions = actions,
                        onEditKeymap = { editingKeymap = true },
                    )
                    SessionMenuTab.Session -> SessionTab(ui = ui)
                }
            }
        }
        Hairline()
        Spacer(Modifier.height(12.dp))
        if (confirmEnd) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AmphoraButton(
                    stringResource(R.string.amphora_btn_cancel),
                    onClick = { confirmEnd = false },
                    kind = ButtonKind.Secondary,
                    icon = OverlayIcons.Close,
                    modifier = Modifier.weight(1f),
                )
                AmphoraButton(
                    stringResource(R.string.amphora_btn_confirm_end),
                    onClick = actions::end,
                    kind = ButtonKind.Danger,
                    icon = OverlayIcons.PowerSettingsNew,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AmphoraButton(
                        stringResource(R.string.amphora_btn_keyboard),
                        onClick = actions::keyboard,
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = OverlayIcons.Keyboard,
                        modifier = Modifier.weight(1f),
                    )
                    AmphoraButton(
                        stringResource(R.string.amphora_btn_minimize),
                        onClick = actions::minimize,
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        icon = OverlayIcons.Library,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AmphoraButton(
                        stringResource(R.string.amphora_btn_resume),
                        onClick = actions::resume,
                        kind = ButtonKind.Primary,
                        icon = OverlayIcons.PlayArrow,
                        modifier = Modifier.weight(1f).focusRequester(resumeFocus),
                    )
                    AmphoraButton(
                        stringResource(R.string.amphora_btn_end_session),
                        onClick = { confirmEnd = true },
                        kind = ButtonKind.Danger,
                        icon = OverlayIcons.PowerSettingsNew,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * Title, a live dot with the session clock, and one quiet line of telemetry. The sheet only
 * exists while a session runs, so no "Session" overline or "Running" pill repeats that.
 */
@Composable
private fun SessionHeader(ui: SessionUi, telemetry: MenuTelemetry) {
    val colors = Amphora.colors
    val metricsText =
        buildList {
            add("${ui.desktop.width}×${ui.desktop.height}")
            telemetry.rssMiB?.let { add("$it MiB") }
            telemetry.batteryTempC?.let { add(String.format(Locale.US, "%.1f°C", it)) }
        }.joinToString(" · ")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                ui.title,
                style = MaterialTheme.typography.titleLarge,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            StatusDot(Tone.Ok, pulse = true)
            Spacer(Modifier.width(6.dp))
            Text(
                text = Formats.clock(elapsedSeconds(ui.runningSince ?: ui.startedAt)),
                style = Amphora.type.mono.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
            )
        }
        Text(
            text = metricsText,
            style = Amphora.type.monoSmall,
            color = colors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DisplayTab(ui: SessionUi, actions: OverlayActions) {
    val colors = Amphora.colors
    val context = LocalContext.current

    val hudActive = ui.hud != HudMode.Off
    Column(Modifier.fillMaxWidth()) {
        QuickControlBlock(stringResource(R.string.amphora_menu_hud)) {
            Segmented(
                options = HudMode.entries,
                selected = ui.hud,
                onSelect = actions::setHud,
                label = { hudLabel(context, it) },
                modifier = Modifier.fillMaxWidth(),
                stretch = true,
            )
        }
        AnimatedVisibility(
            visible = hudActive,
            enter = fadeIn(tween(180)) + expandVertically(tween(200)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
        ) {
            Column(
                modifier = Modifier.padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                InlineControlRow(stringResource(R.string.amphora_menu_hud_position)) {
                    Segmented(
                        options = HudCorner.entries,
                        selected = ui.hudCorner,
                        onSelect = actions::setHudCorner,
                        label = { hudCornerLabel(context, it) },
                    )
                }
                InlineControlRow(stringResource(R.string.amphora_menu_hud_opacity)) {
                    Segmented(
                        options = HudOpacity.entries,
                        selected = ui.hudOpacity,
                        onSelect = actions::setHudOpacity,
                        label = { it.label },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            stringResource(R.string.amphora_menu_hud_lock),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.text,
                        )
                        Text(
                            stringResource(R.string.amphora_menu_hud_lock_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textFaint,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    AmphoraSwitch(
                        checked = ui.hudLocked,
                        onCheckedChange = actions::setHudLocked,
                    )
                }
            }
        }
    }

    InlineControlRow(stringResource(R.string.amphora_kv_scaling)) {
        Segmented(
            options = ScaleMode.entries,
            selected = ui.scale,
            onSelect = actions::setScale,
            label = { scaleLabel(context, it) },
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stringResource(R.string.amphora_menu_top_handle),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text,
            )
            Text(
                stringResource(R.string.amphora_menu_top_handle_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textFaint,
            )
        }
        Spacer(Modifier.width(12.dp))
        AmphoraSwitch(
            checked = ui.menuHandleVisible,
            onCheckedChange = actions::setMenuHandleVisible,
        )
    }
}

@Composable
private fun QuickKeyCap(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = Amphora.colors
    val view = LocalView.current
    val shape = MaterialTheme.shapes.small
    Box(
        modifier =
        modifier
            .height(40.dp)
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.hairlineStrong, shape)
            .focusableClick(shape) {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Amphora.type.monoSmall.copy(fontWeight = FontWeight.Medium),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SessionTab(ui: SessionUi) {
    val colors = Amphora.colors
    val logTail = rememberLogTail(ui.logFile, lines = 16)

    QuickControlBlock(stringResource(R.string.amphora_menu_active_stack)) {
        val shape = MaterialTheme.shapes.medium
        Column(
            modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surfaceSunken)
                .border(1.dp, colors.hairline, shape)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            StackRow(
                key = stringResource(R.string.amphora_kv_runtime),
                value = ui.runtime,
            )
            Hairline()
            StackRow(
                key = stringResource(R.string.amphora_kv_desktop),
                value = "${ui.desktop.width}×${ui.desktop.height} · ${ui.dpi} DPI",
            )
            Hairline()
            StackRow(
                key = stringResource(R.string.amphora_kv_graphics),
                value = ui.graphicsStack,
            )
            Hairline()
            StackRow(
                key = stringResource(R.string.amphora_kv_sync_audio),
                value = ui.syncAudioStack,
            )
        }
    }

    QuickControlBlock(stringResource(R.string.amphora_log_tail)) {
        CodeWell(
            lines = logTail,
            maxLines = 16,
            placeholder = stringResource(R.string.amphora_log_waiting),
        )
    }

    Text(
        stringResource(R.string.amphora_menu_back_hint),
        style = MaterialTheme.typography.bodySmall,
        color = colors.textFaint,
    )
}

@Composable
private fun StackRow(key: String, value: String) {
    val colors = Amphora.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = key,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textMuted,
            maxLines = 1,
        )
        SelectionContainer(Modifier.weight(1f)) {
            Text(
                text = value,
                style = Amphora.type.monoSmall,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun InlineControlRow(label: String, content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = Amphora.colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        content()
    }
}

@Composable
private fun QuickControlBlock(
    label: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (trailing == null) {
            SectionLabel(label)
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SectionLabel(label)
                trailing()
            }
        }
        content()
    }
}

private fun tabLabel(context: Context, tab: SessionMenuTab): String = context.getString(
    when (tab) {
        SessionMenuTab.Display -> R.string.amphora_menu_tab_display
        SessionMenuTab.Controls -> R.string.amphora_menu_tab_controls
        SessionMenuTab.Session -> R.string.amphora_menu_tab_session
    },
)

private fun hudCornerLabel(context: Context, corner: HudCorner): String = context.getString(
    when (corner) {
        HudCorner.TopLeft -> R.string.amphora_hud_pos_tl
        HudCorner.TopRight -> R.string.amphora_hud_pos_tr
        HudCorner.BottomLeft -> R.string.amphora_hud_pos_bl
        HudCorner.BottomRight -> R.string.amphora_hud_pos_br
    },
)

private fun gamepadScaleLabel(context: Context, scale: GamepadScale): String = context.getString(
    when (scale) {
        GamepadScale.Compact -> R.string.amphora_menu_gamepad_size_compact
        GamepadScale.Standard -> R.string.amphora_menu_gamepad_size_standard
        GamepadScale.Large -> R.string.amphora_menu_gamepad_size_large
    },
)

private fun scaleLabel(context: Context, mode: ScaleMode): String = context.getString(
    when (mode) {
        ScaleMode.Fit -> R.string.amphora_scale_fit
        ScaleMode.Stretch -> R.string.amphora_scale_stretch
        ScaleMode.Integer -> R.string.amphora_scale_integer
    },
)

private fun hudLabel(context: Context, mode: HudMode): String = context.getString(
    when (mode) {
        HudMode.Off -> R.string.amphora_opt_off
        HudMode.Mini -> R.string.amphora_opt_hud_mini
        HudMode.Fps -> R.string.amphora_opt_hud_fps
        HudMode.Detail -> R.string.amphora_opt_hud_detail
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsTab(ui: SessionUi, actions: OverlayActions, onEditKeymap: () -> Unit) {
    val context = LocalContext.current
    val colors = Amphora.colors
    val isChinese = rememberIsChinese()
    val padConnected = ui.physicalGamepads > 0
    val presetVisible = ui.overlayMode == VirtualOverlayMode.Kbm || (padConnected && ui.gamepadKbmActive)
    val preset = ui.effectiveKbmPreset()
    val wheelCount = stringResource(R.string.amphora_menu_kbm_wheel_count, preset.radialSlots.size)

    QuickControlBlock(stringResource(R.string.amphora_menu_controls_screen)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InlineControlRow(stringResource(R.string.amphora_menu_virtual_gamepad)) {
                Segmented(
                    options = VirtualOverlayMode.entries,
                    selected = ui.overlayMode,
                    onSelect = actions::setOverlayMode,
                    label = { overlayModeLabel(context, it) },
                )
            }
            AnimatedVisibility(
                visible = presetVisible,
                enter = fadeIn(tween(160)) + expandVertically(tween(180)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(160)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        KbmPresets.selectable.forEach { option ->
                            Chip(
                                label = option.title(isChinese),
                                selected = ui.kbmPresetId == option.id,
                                onClick = { actions.setKbmPreset(option.id) },
                            )
                        }
                    }
                    Text(
                        text =
                        buildList {
                            add("WASD")
                            preset.rightQuickKeys.forEach { add("${it.label(isChinese)} ${it.keyHint}") }
                            add(wheelCount)
                        }.joinToString(" · "),
                        style = Amphora.type.monoSmall,
                        color = colors.textFaint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val customCount = ui.kbmOverrides.size
                    AmphoraButton(
                        text = if (customCount > 0) {
                            stringResource(R.string.amphora_menu_kbm_customize_count, customCount)
                        } else {
                            stringResource(R.string.amphora_menu_kbm_customize)
                        },
                        onClick = onEditKeymap,
                        kind = ButtonKind.Secondary,
                        size = ButtonSize.Compact,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            AnimatedVisibility(
                visible = ui.overlayMode != VirtualOverlayMode.Off,
                enter = fadeIn(tween(180)) + expandVertically(tween(200)),
                exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InlineControlRow(stringResource(R.string.amphora_menu_gamepad_size)) {
                        Segmented(
                            options = GamepadScale.entries,
                            selected = ui.gamepadScale,
                            onSelect = actions::setGamepadScale,
                            label = { gamepadScaleLabel(context, it) },
                        )
                    }
                    InlineControlRow(stringResource(R.string.amphora_menu_gamepad_opacity)) {
                        Segmented(
                            options = GamepadOpacity.entries,
                            selected = ui.gamepadOpacity,
                            onSelect = actions::setGamepadOpacity,
                            label = { it.label },
                        )
                    }
                    AmphoraButton(
                        stringResource(R.string.amphora_menu_customize_layout),
                        onClick = actions::editOverlayLayout,
                        size = ButtonSize.Compact,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    Hairline()

    QuickControlBlock(stringResource(R.string.amphora_menu_controls_input)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InlineControlRow(stringResource(R.string.amphora_menu_touch)) {
                Segmented(
                    options = TouchMode.entries,
                    selected = ui.touchMode,
                    onSelect = actions::setTouchMode,
                    label = { touchLabel(context, it) },
                )
            }
            Text(
                text =
                stringResource(
                    when (ui.touchMode) {
                        TouchMode.Direct -> R.string.amphora_menu_touch_direct_hint
                        TouchMode.Trackpad -> R.string.amphora_menu_touch_trackpad_hint
                        TouchMode.Rts -> R.string.amphora_menu_touch_rts_hint
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textFaint,
            )
            if (ui.touchMode == TouchMode.Direct) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.amphora_direct_touch_keepalive),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.text,
                        )
                        Text(
                            text = stringResource(R.string.amphora_direct_touch_keepalive_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textFaint,
                        )
                    }
                    AmphoraSwitch(
                        checked = ui.directTouchMovementKeepalive,
                        onCheckedChange = actions::setDirectTouchMovementKeepalive,
                    )
                }
            }
            val nativeLabel = stringResource(R.string.amphora_menu_gamepad_mode_native)
            val kbmLabel = stringResource(R.string.amphora_menu_gamepad_mode_kbm)
            if (padConnected) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = stringResource(R.string.amphora_menu_gamepad_mode),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.text,
                            maxLines = 1,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            StatusDot(Tone.Ok)
                            Text(
                                text =
                                pluralStringResource(
                                    R.plurals.amphora_menu_controllers_connected,
                                    ui.physicalGamepads,
                                    ui.physicalGamepads,
                                ),
                                style = Amphora.type.monoSmall,
                                color = colors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Segmented(
                        options = listOf(false, true),
                        selected = ui.gamepadKbmActive,
                        onSelect = actions::setGamepadKbmActive,
                        label = { kbm -> if (kbm) kbmLabel else nativeLabel },
                    )
                }
            } else {
                InlineControlRow(stringResource(R.string.amphora_menu_gamepad_mode)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        StatusDot(Tone.Neutral)
                        Text(
                            text = stringResource(R.string.amphora_menu_controllers_none),
                            style = Amphora.type.monoSmall,
                            color = colors.textFaint,
                            maxLines = 1,
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = padConnected && ui.gamepadKbmActive,
                enter = fadeIn(tween(160)) + expandVertically(tween(180)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(160)),
            ) {
                Text(
                    text = stringResource(R.string.amphora_menu_gamepad_kbm_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textFaint,
                )
            }
        }
    }

    Hairline()

    QuickControlBlock(
        label = stringResource(R.string.amphora_menu_quick_keys),
        trailing = {
            AmphoraButton(
                stringResource(R.string.amphora_btn_keyboard),
                onClick = actions::keyboard,
                icon = OverlayIcons.Keyboard,
                size = ButtonSize.Compact,
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val fullscreen = stringResource(R.string.amphora_menu_key_fullscreen)
            val keys: List<Pair<String, () -> Unit>> =
                listOf(
                    "Esc" to { actions.sendShortcutKey(KeyEvent.KEYCODE_ESCAPE) },
                    "Tab" to { actions.sendShortcutKey(KeyEvent.KEYCODE_TAB) },
                    "Enter" to { actions.sendShortcutKey(KeyEvent.KEYCODE_ENTER) },
                    "F11" to { actions.sendShortcutKey(KeyEvent.KEYCODE_F11) },
                    fullscreen to { actions.sendShortcutKey(KeyEvent.KEYCODE_ENTER, KeyEvent.META_ALT_ON) },
                    "Alt+Tab" to { actions.sendShortcutKey(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON) },
                )
            // An even 3 × 2 keypad instead of a 4 + 2 row with two stretched caps.
            keys.chunked(3).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    row.forEach { (label, send) -> QuickKeyCap(label, Modifier.weight(1f), send) }
                }
            }
        }
    }

    Hairline()

    var profileNoticeRes by remember { mutableStateOf<Int?>(null) }
    var profileNoticeTone by remember { mutableStateOf(Tone.Ok) }
    var profileNoticeSeq by remember { mutableIntStateOf(0) }
    LaunchedEffect(profileNoticeSeq) {
        if (profileNoticeRes != null) {
            delay(2_500L)
            profileNoticeRes = null
        }
    }
    QuickControlBlock(stringResource(R.string.amphora_menu_profile_share)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AmphoraButton(
                    stringResource(R.string.amphora_menu_profile_copy),
                    onClick = {
                        val ok = actions.exportControlProfile()
                        profileNoticeTone = if (ok) Tone.Ok else Tone.Warn
                        profileNoticeRes =
                            if (ok) R.string.amphora_menu_profile_copied else R.string.amphora_menu_profile_invalid
                        profileNoticeSeq++
                    },
                    size = ButtonSize.Compact,
                    modifier = Modifier.weight(1f),
                )
                AmphoraButton(
                    stringResource(R.string.amphora_menu_profile_import),
                    onClick = {
                        val ok = actions.importControlProfile()
                        profileNoticeTone = if (ok) Tone.Ok else Tone.Warn
                        profileNoticeRes =
                            if (ok) R.string.amphora_menu_profile_imported else R.string.amphora_menu_profile_invalid
                        profileNoticeSeq++
                    },
                    size = ButtonSize.Compact,
                    modifier = Modifier.weight(1f),
                )
            }
            profileNoticeRes?.let { noticeRes ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusDot(profileNoticeTone)
                    Text(
                        text = stringResource(noticeRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (profileNoticeTone == Tone.Ok) colors.textMuted else colors.warn,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KbmKeymapEditor(
    ui: SessionUi,
    pickingSlot: KbmBindingSlot?,
    onPickSlot: (KbmBindingSlot?) -> Unit,
    onSetBinding: (KbmBindingSlot, String?) -> Unit,
    onResetAll: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Amphora.colors
    val isChinese = rememberIsChinese()
    val preset = ui.effectiveKbmPreset()
    val scroll = rememberScrollState()
    LaunchedEffect(pickingSlot) { scroll.scrollTo(0) }

    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AmphoraButton(
                text = stringResource(R.string.amphora_btn_back),
                onClick = onBack,
                kind = ButtonKind.Secondary,
                size = ButtonSize.Compact,
            )
            Text(
                text = pickingSlot?.label(isChinese) ?: stringResource(R.string.amphora_menu_kbm_customize),
                style = MaterialTheme.typography.titleSmall,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (pickingSlot != null && ui.kbmOverrides.containsKey(pickingSlot.id)) {
                AmphoraButton(
                    text = stringResource(R.string.amphora_menu_kbm_reset_slot),
                    onClick = { onSetBinding(pickingSlot, null) },
                    kind = ButtonKind.Secondary,
                    size = ButtonSize.Compact,
                )
            } else if (pickingSlot == null && ui.kbmOverrides.isNotEmpty()) {
                AmphoraButton(
                    text = stringResource(R.string.amphora_menu_kbm_reset_all),
                    onClick = onResetAll,
                    kind = ButtonKind.Secondary,
                    size = ButtonSize.Compact,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Hairline()
        Column(
            modifier =
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScrollEdgeFade(scroll)
                .verticalScroll(scroll)
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (pickingSlot != null) {
                KbmKeyPicker(
                    currentSpec = ui.kbmOverrides[pickingSlot.id]
                        ?: KbmBindings.actionOf(preset, pickingSlot)?.keyHint.orEmpty(),
                    onPick = { spec -> onSetBinding(pickingSlot, spec) },
                )
            } else {
                val groups = listOf(
                    KbmSlotGroup.Screen to R.string.amphora_menu_kbm_group_screen,
                    KbmSlotGroup.Radial to R.string.amphora_menu_kbm_group_radial,
                    KbmSlotGroup.Gamepad to R.string.amphora_menu_kbm_group_gamepad,
                )
                groups.forEachIndexed { idx, (group, titleRes) ->
                    if (idx > 0) Hairline()
                    QuickControlBlock(stringResource(titleRes)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            KbmBindingSlot.entries.filter { it.group == group }.forEach { slot ->
                                val action = KbmBindings.actionOf(preset, slot) ?: return@forEach
                                val customized = ui.kbmOverrides.containsKey(slot.id)
                                val shape = MaterialTheme.shapes.small
                                Row(
                                    modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(shape)
                                        .background(if (customized) colors.accentSoft else colors.surfaceSunken)
                                        .border(
                                            1.dp,
                                            if (customized) colors.accent.copy(alpha = 0.5f) else colors.hairline,
                                            shape,
                                        )
                                        .focusableClick(shape) { onPickSlot(slot) }
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = slot.label(isChinese),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = action.keyHint,
                                        style = Amphora.type.monoSmall.copy(fontWeight = FontWeight.Medium),
                                        color = if (customized) colors.accent else colors.textMuted,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KbmKeyPicker(currentSpec: String, onPick: (String) -> Unit) {
    val colors = Amphora.colors
    var modCtrl by remember(currentSpec) { mutableStateOf(false) }
    var modShift by remember(currentSpec) { mutableStateOf(false) }
    var modAlt by remember(currentSpec) { mutableStateOf(false) }

    fun composeSpec(base: String): String {
        val parts = ArrayList<String>(4)
        if (modCtrl && !base.equals("Ctrl", ignoreCase = true)) parts += "Ctrl"
        if (modShift && !base.equals("Shift", ignoreCase = true)) parts += "Shift"
        if (modAlt && !base.equals("Alt", ignoreCase = true)) parts += "Alt"
        parts += base
        return parts.joinToString("+")
    }

    QuickControlBlock(stringResource(R.string.amphora_menu_kbm_modifiers)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Chip(label = "Ctrl+", selected = modCtrl, onClick = { modCtrl = !modCtrl })
            Chip(label = "Shift+", selected = modShift, onClick = { modShift = !modShift })
            Chip(label = "Alt+", selected = modAlt, onClick = { modAlt = !modAlt })
        }
        Text(
            text = stringResource(R.string.amphora_menu_kbm_current, currentSpec),
            style = Amphora.type.monoSmall,
            color = colors.textFaint,
        )
    }

    val sections = listOf(
        R.string.amphora_menu_kbm_keys_common to KbmBindings.commonKeys,
        R.string.amphora_menu_kbm_keys_function to KbmBindings.functionKeys,
        R.string.amphora_menu_kbm_keys_letters to KbmBindings.letterKeys,
        R.string.amphora_menu_kbm_keys_numbers to KbmBindings.numberAndSymbolKeys,
    )
    sections.forEach { (titleRes, keys) ->
        QuickControlBlock(stringResource(titleRes)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                keys.forEach { choice ->
                    val spec = composeSpec(choice.spec)
                    val selected = spec.equals(currentSpec, ignoreCase = true)
                    Chip(
                        label = choice.label,
                        selected = selected,
                        onClick = { onPick(spec) },
                    )
                }
            }
        }
    }
}

private fun overlayModeLabel(context: Context, mode: VirtualOverlayMode): String = context.getString(
    when (mode) {
        VirtualOverlayMode.Off -> R.string.amphora_menu_overlay_off
        VirtualOverlayMode.Gamepad -> R.string.amphora_menu_overlay_gamepad
        VirtualOverlayMode.Kbm -> R.string.amphora_menu_overlay_kbm
    },
)

private fun touchLabel(context: Context, mode: TouchMode): String = context.getString(
    when (mode) {
        TouchMode.Direct -> R.string.amphora_touch_direct_short
        TouchMode.Trackpad -> R.string.amphora_opt_touch_pad
        TouchMode.Rts -> R.string.amphora_opt_touch_rts
    },
)

@Composable
internal fun Elapsed(since: Long, running: Boolean) {
    val seconds by produceState(elapsedNow(since), since, running) {
        while (running && isActive) {
            value = elapsedNow(since)
            delay(1000)
        }
    }
    Text(Formats.clock(seconds), style = Amphora.type.monoLarge, color = Amphora.colors.textMuted)
}

@Composable
internal fun elapsedSeconds(since: Long): Long {
    val seconds by produceState(elapsedNow(since), since) {
        while (isActive) {
            value = elapsedNow(since)
            delay(1000)
        }
    }
    return seconds
}

internal fun elapsedNow(since: Long): Long = ((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0)
