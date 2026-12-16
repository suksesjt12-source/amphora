package build.amphora.sdk.internal.session

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import build.amphora.sdk.R
import build.amphora.sdk.internal.AmphoraJson
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.LocaleWrap
import build.amphora.sdk.internal.window.ScaleMode
import build.amphora.sdk.internal.window.SurfaceHost
import build.amphora.sdk.internal.window.SurfaceTransform
import build.amphora.sdk.internal.window.TouchMode
import build.amphora.ui.components.AmphoraHaptics
import build.amphora.ui.theme.Amphora
import build.amphora.ui.theme.AmphoraTheme
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/**
 * The session's window, in the `:wine` process: the Wine desktop, scaled to
 * the screen, with Amphora's overlay on top (start-up progress, the session
 * menu on the back gesture). The session itself lives in [SessionHost].
 */
internal class SessionActivity : ComponentActivity() {
    private lateinit var rootView: FrameLayout
    private lateinit var surface: SurfaceHost
    private lateinit var hudLayer: TouchPassthroughLayout
    private lateinit var perfHudHost: LockableHudLayout
    private lateinit var perfHudView: ComposeView
    private lateinit var gamepadLayer: ComposeView
    private lateinit var kbmWasdDock: ComposeView
    private lateinit var kbmModsDock: ComposeView
    private lateinit var kbmCameraDock: ComposeView
    private lateinit var kbmQuickDock: ComposeView
    private lateinit var layoutEditor: ComposeView
    private lateinit var menuHandleHost: DraggableHandleLayout
    private lateinit var menuHandle: ComposeView
    private lateinit var overlayHost: OverlayHostLayout
    private lateinit var overlay: ComposeView
    private lateinit var insets: WindowInsetsControllerCompat
    private lateinit var inputMethods: InputMethodManager
    private lateinit var uxPrefs: SessionUxPrefs
    private var imeVisible = false
    private var hideOverlayJob: Job? = null
    private var menuHandleDimJob: Job? = null
    private var menuHandleFraction = 0.5f
    private var hudXFraction = 1f
    private var hudYFraction = 0f
    private var hudMirroredForMenu = false
    private var hudDragging = false
    private var safeInsetLeft = 0
    private var safeInsetTop = 0
    private var safeInsetRight = 0
    private var safeInsetBottom = 0
    private var activeFloodColor by mutableStateOf<Int?>(null)

    /** The host showed its launch progress up to the hand-over: the boot screen takes over in place. */
    private var continuesHostProgress = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleWrap.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val spec = intent.getStringExtra(EXTRA_SPEC)?.let(::decode)
        // A spec starts one session, once. The system hands the same intent back when it
        // recreates the activity after the session process died (from recents, or under a
        // later launch into the same task): running it again would start a session nobody
        // planned, in a prefix nobody prepared.
        val replayed =
            savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!SessionHost.active && (spec == null || replayed)) {
            // A resume or a replay for a session that has ended: nothing to show.
            closeActivity()
            return
        }
        val initialFlood = intent.getIntExtra(EXTRA_FLOOD_COLOR, 0).takeIf { it != 0 && !SessionHost.active }
        if (initialFlood != null) {
            activeFloodColor = initialFlood
            continuesHostProgress = intent.getBooleanExtra(EXTRA_CONTINUES_PROGRESS, false)
            window.setBackgroundDrawable(initialFlood.toDrawable())
        }
        applyWindowTransitions(flooded = initialFlood != null)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        inputMethods = getSystemService(InputMethodManager::class.java)
        insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hideSystemBars()

        surface = SurfaceHost(this)
        uxPrefs = SessionUxPrefs.of(this)
        OverlayLayouts.attach(uxPrefs, SessionHost.ui.value?.gameId ?: spec?.gameId)
        hudXFraction = uxPrefs.hudXFraction
        hudYFraction = uxPrefs.hudYFraction
        // Layer 1: Non-interactive full-screen hints and trackpad virtual cursor.
        val hudCompose =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val transform by surface.transformFlow.collectAsStateWithLifecycle()
                    val cursor by SessionHost.trackpadCursor.collectAsStateWithLifecycle()
                    val radialMenu by SessionHost.radialMenu.collectAsStateWithLifecycle()
                    AmphoraTheme {
                        ui?.let {
                            SessionHudLayer(
                                ui = it,
                                transform = transform,
                                cursor = cursor,
                                radialMenu = radialMenu,
                            )
                        }
                    }
                }
            }
        hudLayer =
            TouchPassthroughLayout(this).apply {
                addView(hudCompose, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }

        // Layer 1.5: Self-sized draggable, tap-to-cycle, lockable Performance HUD.
        perfHudView =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    AmphoraTheme {
                        ui?.let {
                            PerformanceHudFloat(
                                ui = it,
                                presentMetrics = SessionHost::presentMetrics,
                            )
                        }
                    }
                }
            }
        perfHudHost =
            LockableHudLayout(this).apply {
                isVisible = false
                isClickable = true
                setOnClickListener { SessionHost.cycleHudMode() }
                addView(perfHudView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
        attachPerfHudGestures()
        perfHudHost.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val sizeChanged = (right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)
            if (sizeChanged && !hudDragging) applyPerfHudPosition(animate = false)
        }

        // Layer 2: Virtual Xbox controller (only visible when toggled on; empty areas pass through).
        gamepadLayer =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val currentUi = ui
                    if (currentUi?.virtualGamepadVisible == true) {
                        AmphoraTheme {
                            VirtualGamepadOverlay(
                                scaleFactor = currentUi.gamepadScale.factor,
                                surfaceAlpha = currentUi.gamepadOpacity.surfaceAlpha,
                                onUpdate = SessionHost::updateOverlayGamepad,
                            )
                        }
                    }
                }
            }

        // Layer 2b: Four independent WRAP_CONTENT Virtual KBM docks (WASD stick, modifiers strip,
        // camera trackball, quick-keys + radial wheel). Separate WRAP_CONTENT views let Android
        // FrameLayout splitMotionEvents route center-screen touches straight to the Wine surface
        // simultaneously while holding any dock, and let each module move, scale, or hide solo.
        kbmWasdDock =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val currentUi = ui
                    if (currentUi?.kbmOverlayVisible == true) {
                        AmphoraTheme {
                            VirtualKbmWasdDock(
                                presetId = currentUi.kbmPresetId,
                                scaleFactor = currentUi.gamepadScale.factor,
                                surfaceAlpha = currentUi.gamepadOpacity.surfaceAlpha,
                                actions = SessionHost.kbmOverlayActions,
                            )
                        }
                    }
                }
            }
        kbmModsDock =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val latches by SessionHost.modifierLatches.collectAsStateWithLifecycle()
                    val currentUi = ui
                    if (currentUi?.kbmOverlayVisible == true) {
                        AmphoraTheme {
                            VirtualKbmModsDock(
                                preset = currentUi.effectiveKbmPreset(),
                                scaleFactor = currentUi.gamepadScale.factor,
                                surfaceAlpha = currentUi.gamepadOpacity.surfaceAlpha,
                                modifierLatches = latches,
                                actions = SessionHost.kbmOverlayActions,
                            )
                        }
                    }
                }
            }
        kbmCameraDock =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val currentUi = ui
                    if (currentUi?.kbmOverlayVisible == true) {
                        AmphoraTheme {
                            VirtualKbmCameraDock(
                                preset = currentUi.effectiveKbmPreset(),
                                scaleFactor = currentUi.gamepadScale.factor,
                                surfaceAlpha = currentUi.gamepadOpacity.surfaceAlpha,
                                actions = SessionHost.kbmOverlayActions,
                            )
                        }
                    }
                }
            }
        kbmQuickDock =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val currentUi = ui
                    if (currentUi?.kbmOverlayVisible == true) {
                        AmphoraTheme {
                            VirtualKbmQuickDock(
                                preset = currentUi.effectiveKbmPreset(),
                                scaleFactor = currentUi.gamepadScale.factor,
                                surfaceAlpha = currentUi.gamepadOpacity.surfaceAlpha,
                                actions = SessionHost.kbmOverlayActions,
                            )
                        }
                    }
                }
            }

        // Layer 2c: the layout editor, over every control while the player arranges them.
        layoutEditor =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                isVisible = false
                setContent {
                    val editing by OverlayLayouts.editing.collectAsStateWithLifecycle()
                    editing?.let { target -> AmphoraTheme { OverlayLayoutEditor(target) } }
                }
            }
        attachKbmDockLayout(kbmWasdDock, KBM_WASD_SLOT, pivotRight = false)
        attachKbmDockLayout(kbmModsDock, KBM_MODS_SLOT, pivotRight = false)
        attachKbmDockLayout(kbmCameraDock, KBM_CAMERA_SLOT, pivotRight = true)
        attachKbmDockLayout(kbmQuickDock, KBM_QUICK_SLOT, pivotRight = true)

        // Layer 2.5: Draggable, auto-dimming top-edge quick pill. When a virtual overlay is active
        // it offers 1-tap Menu, direct Live Reposition, and temporary Peek-Hide; otherwise it stays
        // a slim drag/menu handle. Wrapped in DraggableHandleLayout so horizontal drag slides the
        // pill along the top edge while taps route cleanly to each Compose button.
        menuHandleFraction = uxPrefs.menuHandleFraction
        menuHandle =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    AmphoraTheme {
                        TopQuickPill(
                            hasOverlay = ui != null && ui?.overlayMode != VirtualOverlayMode.Off,
                            peekHidden = ui?.overlayPeekHidden == true,
                            onMenu = {
                                AmphoraHaptics.tick(menuHandleHost)
                                SessionHost.toggleMenu()
                            },
                            onEditLayout = {
                                AmphoraHaptics.tick(menuHandleHost)
                                actions.editOverlayLayout()
                            },
                            onTogglePeek = {
                                AmphoraHaptics.tick(menuHandleHost)
                                SessionHost.toggleOverlayPeek()
                                wakeMenuHandleAndScheduleDim()
                            },
                        )
                    }
                }
            }
        menuHandleHost =
            DraggableHandleLayout(
                context = this,
                onWake = {
                    menuHandleDimJob?.cancel()
                    menuHandleHost.animate().cancel()
                    menuHandleHost.animate().alpha(1f).setStartDelay(0L).setDuration(HANDLE_WAKE_MS).start()
                },
                onDragStart = {
                    AmphoraHaptics.tick(menuHandleHost)
                    menuHandleHost.animate()
                        .scaleX(HANDLE_DRAG_SCALE)
                        .scaleY(HANDLE_DRAG_SCALE)
                        .setDuration(90L)
                        .start()
                },
                onDrag = { rawTx ->
                    val maxOffset = maxMenuHandleOffset()
                    menuHandleHost.translationX = rawTx.coerceIn(-maxOffset, maxOffset)
                },
                onDragEnd = { dragged ->
                    menuHandleHost.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    if (dragged) {
                        val maxOffset = maxMenuHandleOffset()
                        menuHandleFraction =
                            if (maxOffset > 0f) {
                                (menuHandleHost.translationX / (2f * maxOffset) + 0.5f).coerceIn(0f, 1f)
                            } else {
                                0.5f
                            }
                        uxPrefs.menuHandleFraction = menuHandleFraction
                    }
                    scheduleMenuHandleDim()
                },
            ).apply {
                isVisible = false
                addView(menuHandle, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                    if ((right - left) != (oldRight - oldLeft)) applyMenuHandlePosition()
                }
            }

        // Layer 3: Modal overlay (BootScreen, SessionMenu, EndingScreen).
        overlay =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    val ui by SessionHost.ui.collectAsStateWithLifecycle()
                    val transform by surface.transformFlow.collectAsStateWithLifecycle()
                    val flood = activeFloodColor?.let { androidx.compose.ui.graphics.Color(it) }
                    AmphoraTheme {
                        ui?.let {
                            SessionOverlay(
                                ui = it,
                                actions = actions,
                                gameRect = gameRect(transform, it.desktop.width, it.desktop.height),
                                floodColor = flood,
                                continuesHostProgress = continuesHostProgress,
                                onFloodSettled = {
                                    activeFloodColor = null
                                    window.setBackgroundDrawable(Color.BLACK.toDrawable())
                                    syncOverlayVisibility(SessionHost.ui.value, leavingBoot = true)
                                },
                                onBootRevealed = ::bootRevealed,
                            )
                        }
                    }
                }
            }
        overlayHost =
            OverlayHostLayout(this).apply {
                addView(this@SessionActivity.overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        val root = FrameLayout(this)
        rootView = root
        root.addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(hudLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(
            perfHudHost,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START),
        )
        root.addView(gamepadLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(
            kbmWasdDock,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START),
        )
        root.addView(
            kbmModsDock,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START),
        )
        root.addView(
            kbmCameraDock,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END),
        )
        root.addView(
            kbmQuickDock,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END),
        )
        root.addView(layoutEditor, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(
            menuHandleHost,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL),
        )
        root.addView(overlayHost, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyMenuHandlePosition()
            applyPerfHudPosition(animate = false)
            updateKbmDockMargins()
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val safe = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            safeInsetLeft = safe.left
            safeInsetTop = safe.top
            safeInsetRight = safe.right
            safeInsetBottom = safe.bottom
            applyPerfHudPosition(animate = false)
            updateKbmDockMargins()
            val visible = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeVisible && !visible) keyboardClosed()
            imeVisible = visible
            windowInsets
        }

        onBackPressedDispatcher.addCallback(this) {
            if (!dismissSessionLayer()) SessionHost.toggleMenu()
        }
        SessionHost.attach(surface) { closeActivity() }

        if (!SessionHost.active && spec != null) {
            val bounds = windowManager.currentWindowMetrics.bounds
            val launchedAt = intent.getLongExtra(EXTRA_LAUNCH_STARTED_AT, 0L).takeIf { it > 0L }
            SessionHost.begin(applicationContext, spec, bounds.width(), bounds.height(), launchedAt)
        } else if (spec != null && spec.id != SessionHost.spec?.id) {
            AmphoraLog.w("session ${spec.id} asked for while ${SessionHost.spec?.id} runs; ignored")
        }

        lifecycleScope.launch {
            var lastStage: Stage? = null
            SessionHost.ui.collect { ui ->
                val leavingBoot = lastStage?.booting == true && ui?.stage == Stage.Running
                lastStage = ui?.stage
                syncOverlayVisibility(ui, leavingBoot)
            }
        }
        lifecycleScope.launch {
            OverlayLayouts.editing.collect { syncOverlayVisibility(SessionHost.ui.value, leavingBoot = false) }
        }
        lifecycleScope.launch {
            OverlayLayouts.layout(LayoutTarget.Kbm).collect { layout ->
                syncKbmDocks(SessionHost.ui.value, layout)
            }
        }
        lifecycleScope.launch {
            SessionHost.pointerCapture.collect {
                syncPointerCapture()
            }
        }
        lifecycleScope.launch {
            SessionHost.keyboardToggle.collect {
                if (!overlayHost.interceptTouches) {
                    if (imeVisible) hideKeyboard() else showKeyboard()
                }
            }
        }
    }

    private val actions =
        object : OverlayActions {
            override fun resume() = SessionHost.closeMenu()

            override fun minimize() {
                SessionHost.closeMenu()
                if (isTaskRoot) {
                    packageManager.getLaunchIntentForPackage(packageName)?.let { home ->
                        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        runCatching { startActivity(home) }
                    }
                }
                finish()
            }

            override fun keyboard() {
                SessionHost.closeMenu()
                showKeyboard()
            }

            override fun end() = SessionHost.end()

            override fun endCovered() {
                window.setBackgroundDrawable(build.amphora.ui.theme.DARK_CANVAS_ARGB.toDrawable())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    overrideActivityTransition(
                        OVERRIDE_TRANSITION_CLOSE,
                        R.anim.amphora_no_anim,
                        R.anim.amphora_no_anim,
                    )
                }
                SessionHost.onEndVeilCovered()
            }

            override fun close() = SessionHost.exit()

            override fun setScale(mode: ScaleMode) = SessionHost.setScale(mode)

            override fun setHud(mode: HudMode) = SessionHost.setHud(mode)

            override fun setHudCorner(corner: HudCorner) {
                SessionHost.setHudCorner(corner)
                snapPerfHudToCorner(corner)
            }

            override fun setHudOpacity(opacity: HudOpacity) = SessionHost.setHudOpacity(opacity)

            override fun setHudLocked(locked: Boolean) = SessionHost.setHudLocked(locked)

            override fun setMenuHandleVisible(visible: Boolean) = SessionHost.setMenuHandleVisible(visible)

            override fun setTouchMode(mode: TouchMode) = SessionHost.setTouchMode(mode)

            override fun setDirectTouchMovementKeepalive(enabled: Boolean) =
                SessionHost.setDirectTouchMovementKeepalive(enabled)

            override fun setOverlayMode(mode: VirtualOverlayMode) = SessionHost.setOverlayMode(mode)

            override fun setKbmPreset(presetId: String) = SessionHost.setKbmPreset(presetId)

            override fun setKbmBinding(slotId: String, keySpec: String?) = SessionHost.setKbmBinding(slotId, keySpec)

            override fun resetKbmBindings() = SessionHost.resetKbmBindings()

            override fun exportControlProfile(): Boolean {
                val encoded = SessionHost.exportControlProfile() ?: return false
                val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
                clipboard.setPrimaryClip(ClipData.newPlainText("Amphora Control Profile", encoded))
                return true
            }

            override fun importControlProfile(): Boolean {
                val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
                val clip = clipboard.primaryClip ?: return false
                if (clip.itemCount <= 0) return false
                val raw = clip.getItemAt(0)?.coerceToText(this@SessionActivity)?.toString() ?: return false
                return SessionHost.importControlProfile(raw)
            }

            override fun setGamepadKbmActive(enabled: Boolean) = SessionHost.setGamepadKbmActive(enabled)

            override fun setGamepadScale(scale: GamepadScale) = SessionHost.setGamepadScale(scale)

            override fun setGamepadOpacity(opacity: GamepadOpacity) = SessionHost.setGamepadOpacity(opacity)

            override fun editOverlayLayout() {
                val ui = SessionHost.ui.value ?: return
                val target = when (ui.overlayMode) {
                    VirtualOverlayMode.Gamepad -> LayoutTarget.Gamepad
                    VirtualOverlayMode.Kbm -> LayoutTarget.Kbm
                    VirtualOverlayMode.Off -> return
                }
                if (ui.overlayPeekHidden) SessionHost.setOverlayPeekHidden(false)
                if (ui.menuOpen) SessionHost.closeMenu()
                OverlayLayouts.begin(target)
            }

            override fun sendShortcutKey(keyCode: Int, metaState: Int) {
                SessionHost.closeMenu()
                surface.post { SessionHost.sendShortcutKey(keyCode, metaState) }
            }

            override fun dismissTrackpadGuide() = SessionHost.dismissTrackpadGuide()
        }

    private fun showKeyboard() {
        surface.post {
            val target = SessionHost.softKeyboard(true) ?: return@post
            target.requestFocus()
            inputMethods.restartInput(target)
            WindowCompat.getInsetsController(window, target).show(WindowInsetsCompat.Type.ime())
        }
    }

    /** Back to raw keys, and the bars the keyboard brought along go away again. */
    private fun keyboardClosed() {
        SessionHost.softKeyboard(false)?.let(inputMethods::restartInput)
        hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        SessionHost.onActivityStarted()
    }

    override fun onResume() {
        super.onResume()
        SessionHost.onForeground()
    }

    override fun onStop() {
        SessionHost.onActivityStopped()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) SessionHost.releasePointers()
        if (hasFocus) SessionHost.onWindowFocused()
        if (hasFocus && ::insets.isInitialized) hideSystemBars()
        syncPointerCapture(hasFocus)
    }

    /**
     * Back, gamepad B or Esc on one of the session's own layers, innermost first: the layout
     * editor cancels, a failed boot leaves, the trackpad guide closes, the menu closes. False when
     * none is up, so the caller decides (Back opens the menu).
     */
    private fun dismissSessionLayer(): Boolean {
        if (OverlayLayouts.editing.value != null) {
            OverlayLayouts.cancel()
            return true
        }
        val ui = SessionHost.ui.value ?: return false
        when {
            ui.stage == Stage.Failed -> SessionHost.exit()
            ui.menuOpen -> SessionHost.closeMenu()
            ui.trackpadGuideVisible -> SessionHost.dismissTrackpadGuide()
            else -> return false
        }
        return true
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::overlayHost.isInitialized) {
            val dismissKey = event.keyCode == KeyEvent.KEYCODE_BUTTON_B || event.keyCode == KeyEvent.KEYCODE_ESCAPE
            if (OverlayLayouts.editing.value != null) {
                // The editor owns the controller: B / Esc cancel, nothing reaches the paused game.
                if (dismissKey) {
                    if (event.action == KeyEvent.ACTION_UP) OverlayLayouts.cancel()
                    return true
                }
                if (KeyEvent.isGamepadButton(event.keyCode)) return true
            } else if (overlayHost.interceptTouches) {
                if (dismissKey) {
                    if (event.action == KeyEvent.ACTION_UP) dismissSessionLayer()
                    return true
                }
            } else if (SessionHost.dispatchGamepadKey(event)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (::overlayHost.isInitialized &&
            !overlayHost.interceptTouches &&
            OverlayLayouts.editing.value == null &&
            SessionHost.dispatchGamepadMotion(event)
        ) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun syncPointerCapture(focused: Boolean = hasWindowFocus()) {
        if (!::overlayHost.isInitialized) return
        val target = SessionHost.focusTarget ?: return
        val shouldCapture =
            focused && !overlayHost.interceptTouches && OverlayLayouts.editing.value == null &&
                SessionHost.pointerCapture.value
        if (shouldCapture) {
            if (!target.hasPointerCapture()) {
                target.requestFocus()
                target.requestPointerCapture()
            }
        } else if (target.hasPointerCapture()) {
            target.releasePointerCapture()
        }
    }

    override fun onDestroy() {
        if (::surface.isInitialized) SessionHost.detach(surface)
        super.onDestroy()
    }

    /** The boot screen has opened onto the game: the overlay has nothing left to draw. */
    private fun bootRevealed() {
        if (!::overlayHost.isInitialized || overlayHost.interceptTouches) return
        hideOverlayJob?.cancel()
        hideOverlayJob = null
        overlayHost.isVisible = false
    }

    private fun syncOverlayVisibility(ui: SessionUi?, leavingBoot: Boolean) {
        if (!::overlayHost.isInitialized) return
        val visible = (ui?.overlayVisible ?: true) || activeFloodColor != null
        if (visible) {
            SessionHost.releasePointers()
            hideOverlayJob?.cancel()
            hideOverlayJob = null
            overlayHost.interceptTouches = true
            if (!overlayHost.isVisible) {
                overlayHost.isVisible = true
            }
            hideKeyboard()
        } else {
            // Release touch interception immediately so gameplay input has zero lag,
            // while letting BootScreen / SessionMenu finish their exit animation cleanly.
            if (overlayHost.interceptTouches) {
                overlayHost.interceptTouches = false
                SessionHost.focusTarget?.requestFocus()
            }
            if (overlayHost.isVisible && hideOverlayJob == null) {
                val exitDelayMs = if (leavingBoot) BOOT_REVEAL_HIDE_MS else MENU_EXIT_HIDE_MS
                hideOverlayJob =
                    lifecycleScope.launch {
                        delay(exitDelayMs)
                        if (!overlayHost.interceptTouches) {
                            overlayHost.isVisible = false
                        }
                        hideOverlayJob = null
                    }
            }
        }
        val editing = OverlayLayouts.editing.value
        if (layoutEditor.isVisible != (editing != null)) layoutEditor.isVisible = editing != null
        val hudVisible =
            editing == null &&
                ui?.stage == Stage.Running &&
                ui.hud != HudMode.Off &&
                activeFloodColor == null &&
                !ui.trackpadGuideVisible
        perfHudHost.locked = ui?.hudLocked == true || ui?.menuOpen == true
        val shouldMirror = ui?.menuOpen == true && hudXFraction > 0.5f
        val mirrorChanged = shouldMirror != hudMirroredForMenu
        hudMirroredForMenu = shouldMirror
        if (perfHudHost.isVisible != hudVisible) {
            perfHudHost.isVisible = hudVisible
            if (hudVisible) perfHudHost.post { applyPerfHudPosition(animate = false) }
        } else if (hudVisible && mirrorChanged) {
            applyPerfHudPosition(animate = true)
        }
        val padVisible = ui?.virtualGamepadVisible == true && activeFloodColor == null
        if (gamepadLayer.isVisible != padVisible) {
            gamepadLayer.isVisible = padVisible
            if (hudVisible) perfHudHost.post { applyPerfHudPosition(animate = true) }
        }
        updateKbmDockMargins(ui?.gamepadScale?.factor ?: 1f)
        syncKbmDocks(ui, OverlayLayouts.layout(LayoutTarget.Kbm).value)
        val handleVisible = ui?.stage == Stage.Running && !visible && ui.menuHandleVisible && editing == null
        if (menuHandleHost.isVisible != handleVisible) {
            if (handleVisible) {
                menuHandleDimJob?.cancel()
                menuHandleHost.animate().cancel()
                menuHandleHost.alpha = 0f
                menuHandleHost.scaleX = 1f
                menuHandleHost.scaleY = 1f
                menuHandleHost.isVisible = true
                menuHandleHost.post { applyMenuHandlePosition() }
                val startDelay = if (leavingBoot) HANDLE_AFTER_REVEAL_MS else 0L
                // After the boot reveal, the handle waits until the game has the screen to itself,
                // then automatically dims so it stays out of the way during gameplay.
                menuHandleHost.animate()
                    .alpha(1f)
                    .setStartDelay(startDelay)
                    .setDuration(HANDLE_FADE_MS)
                    .start()
                scheduleMenuHandleDim(startDelay + HANDLE_FADE_MS + HANDLE_IDLE_DIM_DELAY_MS)
            } else {
                menuHandleDimJob?.cancel()
                menuHandleDimJob = null
                menuHandleHost.animate().cancel()
                menuHandleHost.isVisible = false
            }
        }
        syncPointerCapture()
    }

    /**
     * A KBM dock follows its layout slot with view transforms (the docks are wrap-content views,
     * so moving them inside their own composition would clip), scaling about its screen corner so
     * it stays docked to the edge; its built-in box is reported to the editor on every layout.
     */
    private fun attachKbmDockLayout(dock: ComposeView, slot: String, pivotRight: Boolean) {
        dock.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            if (right <= left || bottom <= top) return@addOnLayoutChangeListener
            view.pivotX = if (pivotRight) (right - left).toFloat() else 0f
            view.pivotY = (bottom - top).toFloat()
            OverlayLayouts.reportBounds(
                slot,
                SlotBounds(
                    androidx.compose.ui.geometry.Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()),
                    pivotX = if (pivotRight) 1f else 0f,
                    pivotY = 1f,
                ),
            )
        }
    }

    private fun syncKbmDocks(ui: SessionUi?, layout: Map<String, SlotTransform>) {
        if (!::kbmWasdDock.isInitialized) return
        val kbmVisible = ui?.kbmOverlayVisible == true && activeFloodColor == null
        val editingKbm = OverlayLayouts.editing.value == LayoutTarget.Kbm
        val docks = listOf(
            kbmWasdDock to KBM_WASD_SLOT,
            kbmModsDock to KBM_MODS_SLOT,
            kbmCameraDock to KBM_CAMERA_SLOT,
            kbmQuickDock to KBM_QUICK_SLOT,
        )
        for ((dock, slot) in docks) {
            val transform = layout[slot]
            val hidden = transform?.hidden == true
            val show = kbmVisible && (editingKbm || !hidden)
            if (dock.isVisible != show) dock.isVisible = show
            dock.alpha = if (editingKbm && hidden) OverlayLayouts.HIDDEN_PREVIEW_ALPHA else 1f
            applyKbmDockLayout(dock, transform)
        }
    }

    private fun updateKbmDockMargins(scaleFactor: Float = SessionHost.ui.value?.gamepadScale?.factor ?: 1f) {
        if (!::rootView.isInitialized || !::kbmWasdDock.isInitialized || rootView.height <= 0) return
        val density = resources.displayMetrics.density
        val safeHeightDp = (rootView.height - safeInsetTop - safeInsetBottom) / density
        val unitDp = gamepadUnitDp(safeHeightDp, scaleFactor)
        val edgePadPx = (KBM_DOCK_EDGE_PAD_DP * density).roundToInt()
        val bottomPadPx = (KBM_DOCK_BOTTOM_PAD_DP * density).roundToInt()
        val stackGapPx = (KBM_DOCK_STACK_GAP_U * unitDp * density).roundToInt()
        val wasdPx = (KBM_WASD_SIZE_U * unitDp * density).roundToInt()
        val cameraPx = (KBM_CAMERA_SIZE_U * unitDp * density).roundToInt()

        setDockMargins(kbmWasdDock, left = safeInsetLeft + edgePadPx, bottom = safeInsetBottom + bottomPadPx)
        setDockMargins(
            kbmModsDock,
            left = safeInsetLeft + edgePadPx,
            bottom = safeInsetBottom + bottomPadPx + wasdPx + stackGapPx,
        )
        setDockMargins(kbmCameraDock, right = safeInsetRight + edgePadPx, bottom = safeInsetBottom + bottomPadPx)
        setDockMargins(
            kbmQuickDock,
            right = safeInsetRight + edgePadPx,
            bottom = safeInsetBottom + bottomPadPx + cameraPx + stackGapPx,
        )
    }

    private fun setDockMargins(dock: ComposeView, left: Int = 0, right: Int = 0, bottom: Int = 0) {
        val lp = dock.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin == left && lp.rightMargin == right && lp.bottomMargin == bottom) return
        lp.leftMargin = left
        lp.rightMargin = right
        lp.bottomMargin = bottom
        dock.layoutParams = lp
    }

    private fun applyKbmDockLayout(dock: ComposeView, transform: SlotTransform?) {
        val t = transform ?: SlotTransform()
        val density = resources.displayMetrics.density
        dock.translationX = t.dx * density
        dock.translationY = t.dy * density
        dock.scaleX = t.scale
        dock.scaleY = t.scale
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPerfHudGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        perfHudHost.setOnTouchListener { view, event ->
            if (perfHudHost.locked) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = view.translationX
                    startTy = view.translationY
                    dragging = false
                    view.animate().cancel()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && hypot(dx, dy) >= touchSlop) {
                        dragging = true
                        hudDragging = true
                        AmphoraHaptics.tick(view)
                        view.animate().scaleX(HUD_DRAG_SCALE).scaleY(HUD_DRAG_SCALE).setDuration(90L).start()
                    }
                    if (dragging) {
                        val b = perfHudBounds()
                        view.translationX = (startTx + dx).coerceIn(b.minX, b.maxX)
                        view.translationY = (startTy + dy).coerceIn(b.minY, b.maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    hudDragging = false
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    if (dragging) {
                        val b = perfHudBounds()
                        val snapPx = HUD_EDGE_SNAP_DP * resources.displayMetrics.density
                        val snappedX =
                            when {
                                view.translationX - b.minX <= snapPx -> b.minX
                                b.maxX - view.translationX <= snapPx -> b.maxX
                                else -> view.translationX.coerceIn(b.minX, b.maxX)
                            }
                        val snappedY =
                            when {
                                view.translationY - b.minY <= snapPx -> b.minY
                                b.maxY - view.translationY <= snapPx -> b.maxY
                                else -> view.translationY.coerceIn(b.minY, b.maxY)
                            }
                        hudXFraction =
                            if (b.maxX > b.minX) ((snappedX - b.minX) / (b.maxX - b.minX)).coerceIn(0f, 1f) else 0f
                        hudYFraction =
                            if (b.maxY > b.minY) ((snappedY - b.minY) / (b.maxY - b.minY)).coerceIn(0f, 1f) else 0f
                        saveHudPosition()
                        SessionHost.setHudCorner(nearestCorner(hudXFraction, hudYFraction))
                        view.animate()
                            .translationX(snappedX)
                            .translationY(snappedY)
                            .setDuration(HUD_SNAP_MS)
                            .start()
                    } else {
                        AmphoraHaptics.tick(view)
                        view.performClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    hudDragging = false
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    true
                }
                else -> false
            }
        }
    }

    private data class HudBounds(val minX: Float, val maxX: Float, val minY: Float, val maxY: Float)

    private fun perfHudBounds(): HudBounds {
        if (!::rootView.isInitialized || !::perfHudHost.isInitialized) return HudBounds(0f, 0f, 0f, 0f)
        val density = resources.displayMetrics.density
        val marginPx = HUD_EDGE_MARGIN_DP * density
        val padReservePx =
            if (::gamepadLayer.isInitialized && gamepadLayer.isVisible) {
                val safeHeightDp = (rootView.height - safeInsetTop - safeInsetBottom) / density
                gamepadShoulderReserveDp(safeHeightDp, SessionHost.ui.value?.gamepadScale?.factor ?: 1f) * density
            } else {
                0f
            }
        val minX = safeInsetLeft + marginPx + padReservePx
        val minY = safeInsetTop + marginPx
        val maxX =
            (rootView.width - safeInsetRight - marginPx - padReservePx - perfHudHost.width).coerceAtLeast(minX)
        val maxY =
            if (padReservePx > 0f) {
                minY
            } else {
                (rootView.height - safeInsetBottom - marginPx - perfHudHost.height).coerceAtLeast(minY)
            }
        return HudBounds(minX, maxX, minY, maxY)
    }

    private fun applyPerfHudPosition(animate: Boolean) {
        if (hudDragging || !::rootView.isInitialized || !::perfHudHost.isInitialized || rootView.width <= 0) return
        val b = perfHudBounds()
        val effectiveX = if (hudMirroredForMenu) 0f else hudXFraction
        val tx = b.minX + effectiveX * (b.maxX - b.minX)
        val ty = b.minY + hudYFraction * (b.maxY - b.minY)
        if (animate) {
            perfHudHost.animate().translationX(tx).translationY(ty).setDuration(HUD_MIRROR_MS).start()
        } else {
            perfHudHost.translationX = tx
            perfHudHost.translationY = ty
        }
    }

    private fun snapPerfHudToCorner(corner: HudCorner) {
        hudXFraction = if (corner == HudCorner.TopRight || corner == HudCorner.BottomRight) 1f else 0f
        hudYFraction = if (corner == HudCorner.BottomLeft || corner == HudCorner.BottomRight) 1f else 0f
        saveHudPosition()
        hudMirroredForMenu = SessionHost.ui.value?.menuOpen == true && hudXFraction > 0.5f
        applyPerfHudPosition(animate = true)
    }

    private fun saveHudPosition() {
        uxPrefs.hudXFraction = hudXFraction
        uxPrefs.hudYFraction = hudYFraction
    }

    private fun nearestCorner(xFraction: Float, yFraction: Float): HudCorner = when {
        xFraction < 0.5f && yFraction < 0.5f -> HudCorner.TopLeft
        xFraction >= 0.5f && yFraction < 0.5f -> HudCorner.TopRight
        xFraction < 0.5f -> HudCorner.BottomLeft
        else -> HudCorner.BottomRight
    }

    private fun maxMenuHandleOffset(): Float {
        if (!::rootView.isInitialized || !::menuHandleHost.isInitialized) return 0f
        val rootWidth = rootView.width
        val handleWidth = menuHandleHost.width.takeIf { it > 0 } ?: (80f * resources.displayMetrics.density).toInt()
        val edgeMarginPx = HANDLE_EDGE_MARGIN_DP * resources.displayMetrics.density
        return ((rootWidth - handleWidth) / 2f - edgeMarginPx).coerceAtLeast(0f)
    }

    private fun applyMenuHandlePosition() {
        if (!::menuHandleHost.isInitialized) return
        val maxOffset = maxMenuHandleOffset()
        menuHandleHost.translationX = (menuHandleFraction - 0.5f) * 2f * maxOffset
    }

    private fun wakeMenuHandleAndScheduleDim() {
        if (!::menuHandleHost.isInitialized || !menuHandleHost.isVisible) return
        menuHandleDimJob?.cancel()
        menuHandleHost.animate().cancel()
        menuHandleHost.animate().alpha(1f).setStartDelay(0L).setDuration(HANDLE_WAKE_MS).start()
        scheduleMenuHandleDim()
    }

    private fun scheduleMenuHandleDim(delayMs: Long = HANDLE_IDLE_DIM_DELAY_MS) {
        menuHandleDimJob?.cancel()
        menuHandleDimJob =
            lifecycleScope.launch {
                delay(delayMs)
                if (::menuHandleHost.isInitialized && menuHandleHost.isVisible) {
                    val targetAlpha =
                        if (SessionHost.ui.value?.overlayPeekHidden == true) HANDLE_PEEK_DIM_ALPHA else HANDLE_DIM_ALPHA
                    menuHandleHost.animate()
                        .alpha(targetAlpha)
                        .setStartDelay(0L)
                        .setDuration(HANDLE_DIM_FADE_MS)
                        .start()
                }
            }
    }

    private fun closeActivity() {
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    private fun applyWindowTransitions(flooded: Boolean) {
        val enterAnim = if (flooded) R.anim.amphora_no_anim else R.anim.amphora_session_enter
        val exitAnim = if (flooded) R.anim.amphora_no_anim else R.anim.amphora_session_hold
        val closeEnterAnim = if (flooded) R.anim.amphora_no_anim else 0
        val closeExitAnim = if (flooded) R.anim.amphora_no_anim else R.anim.amphora_session_exit
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, enterAnim, exitAnim)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, closeEnterAnim, closeExitAnim)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(enterAnim, exitAnim)
        }
    }

    private fun hideSystemBars() {
        insets.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun hideKeyboard() {
        insets.hide(WindowInsetsCompat.Type.ime())
    }

    private fun decode(json: String): SessionSpec? = try {
        AmphoraJson.decodeFromString(SessionSpec.serializer(), json)
    } catch (e: SerializationException) {
        AmphoraLog.e("bad session spec", e)
        null
    } catch (e: IllegalArgumentException) {
        AmphoraLog.e("bad session spec", e)
        null
    }

    companion object {
        private const val EXTRA_SPEC = "build.amphora.sdk.session.SPEC"
        private const val EXTRA_FLOOD_COLOR = "build.amphora.sdk.session.FLOOD_COLOR"
        private const val EXTRA_LAUNCH_STARTED_AT = "build.amphora.sdk.session.LAUNCH_STARTED_AT"
        private const val EXTRA_CONTINUES_PROGRESS = "build.amphora.sdk.session.CONTINUES_PROGRESS"

        /** Fallback only: the reveal reports its own end through bootRevealed(). */
        private const val BOOT_REVEAL_HIDE_MS = 1_200L
        private const val MENU_EXIT_HIDE_MS = 220L
        private const val HANDLE_AFTER_REVEAL_MS = BOOT_REVEAL_TOTAL_MS + 600L
        private const val HANDLE_FADE_MS = 220L
        private const val HANDLE_WAKE_MS = 110L
        private const val HANDLE_IDLE_DIM_DELAY_MS = 2_500L
        private const val HANDLE_DIM_FADE_MS = 600L
        private const val HANDLE_DIM_ALPHA = 0.22f
        private const val HANDLE_PEEK_DIM_ALPHA = 0.62f
        private const val HANDLE_DRAG_SCALE = 1.08f
        private const val HANDLE_EDGE_MARGIN_DP = 32f
        private const val HUD_EDGE_MARGIN_DP = 12f
        private const val HUD_EDGE_SNAP_DP = 24f
        private const val HUD_DRAG_SCALE = 1.04f
        private const val HUD_SNAP_MS = 140L
        private const val HUD_MIRROR_MS = 180L

        /**
         * Starts a session. In-app launches share the host Activity's task so
         * Activity-level 0ms transitions work seamlessly; non-Activity callers
         * (e.g. RunActivity or a host calling `launch()` without `hostActivity`)
         * start with `FLAG_ACTIVITY_NEW_TASK` without `FLAG_ACTIVITY_CLEAR_TASK`,
         * so an existing host Activity in the default task is preserved underneath
         * instead of cleared when the session ends.
         */
        fun launchIntent(
            context: Context,
            specJson: String,
            floodColor: Int? = null,
            launchStartedAt: Long? = null,
            inHostTask: Boolean = false,
            continuesHostProgress: Boolean = false,
        ): Intent = Intent(context, SessionActivity::class.java)
            .putExtra(EXTRA_SPEC, specJson)
            .apply {
                if (floodColor != null) putExtra(EXTRA_FLOOD_COLOR, floodColor)
                if (continuesHostProgress) putExtra(EXTRA_CONTINUES_PROGRESS, true)
                if (launchStartedAt != null) putExtra(EXTRA_LAUNCH_STARTED_AT, launchStartedAt)
                if (!inHostTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        /** True for a standalone task whose root is [SessionActivity]. */
        fun owns(task: ActivityManager.AppTask): Boolean =
            task.taskInfo?.baseIntent?.component?.className == SessionActivity::class.java.name

        fun resumeIntent(context: Context): Intent = Intent(context, SessionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
}

/** Where the scaled desktop sits on the screen, in the overlay's coordinates; null before the first layout. */
private fun gameRect(transform: SurfaceTransform?, width: Int, height: Int): Rect? {
    val t = transform ?: return null
    if (width <= 0 || height <= 0) return null
    return Rect(t.offsetX, t.offsetY, t.offsetX + width * t.scaleX, t.offsetY + height * t.scaleY)
}

/** Strictly non-interactive container for Layer 1 so touches always pass straight to the game. */
private class TouchPassthroughLayout(context: Context) : FrameLayout(context) {
    init {
        isClickable = false
        isFocusable = false
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = false
}

/**
 * Container for Layer 1.5 (floating performance HUD) that passes all touches straight through
 * to the game surface when [locked] is true, and handles drag/tap gestures when unlocked.
 */
private class LockableHudLayout(context: Context) : FrameLayout(context) {
    var locked: Boolean = false

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = if (locked) false else super.dispatchTouchEvent(ev)

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = !locked
}

/**
 * Container for Layer 3 (BootScreen / SessionMenu / EndingScreen) that stops intercepting
 * touches immediately when the overlay begins its exit animation, then goes GONE once settled.
 */
private class OverlayHostLayout(context: Context) : FrameLayout(context) {
    var interceptTouches: Boolean = true

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean =
        if (interceptTouches) super.dispatchTouchEvent(ev) else false

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean =
        if (interceptTouches) super.onInterceptTouchEvent(ev) else false
}

private const val KBM_WASD_SLOT = "kbm.wasd"
private const val KBM_MODS_SLOT = "kbm.mods"
private const val KBM_CAMERA_SLOT = "kbm.camera"
private const val KBM_QUICK_SLOT = "kbm.quick"

/**
 * Top-edge floating pill: slim menu handle when no virtual overlay is active, or a 3-action
 * capsule (`Menu` · `Live Reposition` · `Temporary Peek-Hide`) while virtual gamepad or KBM is on.
 */
@Composable
private fun TopQuickPill(
    hasOverlay: Boolean,
    peekHidden: Boolean,
    onMenu: () -> Unit,
    onEditLayout: () -> Unit,
    onTogglePeek: () -> Unit,
) {
    val colors = Amphora.colors
    if (!hasOverlay) {
        val interaction = remember { MutableInteractionSource() }
        Box(
            Modifier
                .windowInsetsPadding(WindowInsets.displayCutout)
                .size(width = 80.dp, height = 40.dp)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClickLabel = stringResource(R.string.amphora_menu_handle_desc),
                    onClick = onMenu,
                )
                .padding(top = 14.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                Modifier
                    .size(width = 50.dp, height = 10.dp)
                    .clip(CircleShape)
                    .background(colors.canvas.copy(alpha = 0.42f))
                    .border(0.5.dp, colors.hairlineStrong.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 34.dp, height = 3.dp)
                        .clip(CircleShape)
                        .background(colors.text.copy(alpha = 0.62f)),
                )
            }
        }
        return
    }

    Box(
        Modifier
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(top = 8.dp, bottom = 6.dp, start = 4.dp, end = 4.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(CircleShape)
                .background(colors.canvas.copy(alpha = 0.54f))
                .border(
                    0.5.dp,
                    if (peekHidden) colors.accent.copy(alpha = 0.72f) else colors.hairlineStrong.copy(alpha = 0.60f),
                    CircleShape,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TopPillIcon(
                icon = OverlayIcons.Menu,
                contentDescription = stringResource(R.string.amphora_menu_handle_desc),
                tint = colors.text.copy(alpha = 0.86f),
                onClick = onMenu,
            )
            Box(Modifier.size(width = 1.dp, height = 13.dp).background(colors.hairlineStrong.copy(alpha = 0.45f)))
            TopPillIcon(
                icon = OverlayIcons.OpenWith,
                contentDescription = stringResource(R.string.amphora_handle_layout_desc),
                tint = colors.text.copy(alpha = 0.86f),
                onClick = onEditLayout,
            )
            Box(Modifier.size(width = 1.dp, height = 13.dp).background(colors.hairlineStrong.copy(alpha = 0.45f)))
            TopPillIcon(
                icon = if (peekHidden) OverlayIcons.VisibilityOff else OverlayIcons.Visibility,
                contentDescription = stringResource(
                    if (peekHidden) R.string.amphora_handle_peek_show_desc else R.string.amphora_handle_peek_hide_desc,
                ),
                tint = if (peekHidden) colors.accent else colors.text.copy(alpha = 0.86f),
                onClick = onTogglePeek,
            )
        }
    }
}

@Composable
private fun TopPillIcon(
    icon: ImageVector,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(width = 38.dp, height = 30.dp)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * Container for the top quick pill that lets taps pass cleanly to its Compose buttons while
 * intercepting horizontal drags past `touchSlop` so the pill slides freely along the top edge.
 */
@SuppressLint("ViewConstructor")
private class DraggableHandleLayout(
    context: Context,
    private val onWake: () -> Unit,
    private val onDragStart: () -> Unit,
    private val onDrag: (Float) -> Unit,
    private val onDragEnd: (dragged: Boolean) -> Unit,
) : FrameLayout(context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downRawX = 0f
    private var downRawY = 0f
    private var startTx = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startTx = translationX
                dragging = false
                onWake()
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!dragging && hypot(dx, dy) >= touchSlop) {
                    dragging = true
                    onDragStart()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) onDragEnd(false)
                return false
            }
            else -> return false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (dragging) onDrag(startTx + (ev.rawX - downRawX))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragging
                dragging = false
                onDragEnd(wasDragging)
                return true
            }
            else -> return super.onTouchEvent(ev)
        }
    }
}
