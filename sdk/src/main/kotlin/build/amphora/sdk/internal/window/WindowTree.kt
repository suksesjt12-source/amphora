package build.amphora.sdk.internal.window

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import build.amphora.sdk.internal.AmphoraLog
import build.amphora.sdk.internal.driver.WineDriver
import kotlin.math.roundToInt

/** Live cursor semantics pushed by Wine's `ANDROID_SetCursor`. */
internal data class CursorContext(
    /** True when the game hid the cursor (`SetCursor(NULL)` or fully transparent custom bitmap). */
    val hidden: Boolean = false,
    /** True when the game set an I-beam text cursor (`OCR_IBEAM` -> `PointerIcon.TYPE_TEXT`). */
    val isTextInput: Boolean = false,
)

/**
 * Mirrors Wine's window hierarchy as Android views, ported from Wine's
 * `WineActivity.java` (dlls/wineandroid.drv, LGPL-2.1-or-later).
 *
 * Every Wine window gets two [WindowGroup]s: the whole window (positioned at
 * its visible rect inside the parent's client group) and its client area.
 * Top-level windows and the desktop draw into a [WineView] (a TextureView)
 * whose surface Wine renders to. A window that Vulkan or OpenGL draws into
 * gets a [ClientView] (a SurfaceView) over its client area: the driver puts
 * swapchain images straight onto a layer in it (12 §3.1), so a game's frames
 * go to the compositor without passing through the app's own drawing. Views
 * are created with the application context, so the tree can move to a new
 * activity instance without being rebuilt.
 */
internal class WindowTree(
    private val context: Context,
    private val port: DriverPort,
    private val desktopWidth: Int,
    private val desktopHeight: Int,
    private val events: Events,
    /** The frame rate setting when it is a limit in frames per second, else null. */
    val frameRateLimit: Int? = null,
) : WineDriver.Listener {
    interface Events {
        /** Wine created its desktop; [view] should be shown, sized [desktopWidth]×[desktopHeight]. */
        fun onDesktop(view: TopView)

        /** The desktop view was laid out at its final size and Wine was told. */
        fun onDesktopSized(width: Int, height: Int)

        /** A real application window or 3D swapchain surface became ready on top of the desktop. */
        fun onAppContentReady() = Unit

        /** Wine asked to capture or release the hardware pointer (hidden + clipped cursor). */
        fun onPointerCapture(capture: Boolean) = Unit

        /** Wine requested haptic feedback for a gamepad connected through [WineDriver]. */
        fun onGamepadRumble(id: Int, lowFreq: Int, highFreq: Int, durationMs: Int) = Unit

        /** A Wine surface committed a new frame. */
        fun onFramePresented() = Unit

        /** Wine copied plain text to its clipboard. */
        fun onSetClipboardText(text: String) = Unit

        /** Reset host GDI frame metrics when a native Vulkan/GL client swapchain attaches. */
        fun onPresentMetricsReset() = Unit

        /** Trackpad virtual cursor moved or changed drag state. */
        fun onTrackpadCursor(state: TrackpadCursorState) = Unit

        /** Wine updated cursor visibility or text-input shape. */
        fun onCursorContext(context: CursorContext) = Unit

        /** Wine programmatically moved the cursor (`SetCursorPos`). */
        fun onCursorPosChanged(x: Int, y: Int) = Unit

        /** Synthetic modifier latch state changed (`OFF` / `ONCE` / `LOCKED`). */
        fun onModifierLatches(latches: Map<Int, ModifierLatch>) = Unit

        /** User performed a 3-finger quick tap to toggle the soft keyboard. */
        fun onThreeFingerTap() = Unit
    }

    private val windows = HashMap<Int, WineWindow>()
    private val activeClientSurfaces = HashSet<Int>()
    private var appContentNotified = false
    private var messageWindow: WineWindow? = null
    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private val touchIds = IntArray(MAX_TRACKPAD_POINTERS)
    private val touchXs = FloatArray(MAX_TRACKPAD_POINTERS)
    private val touchYs = FloatArray(MAX_TRACKPAD_POINTERS)
    private var pointerTargetHwnd: Int = 0
    private var currentDesktopWidth: Int = desktopWidth.coerceAtLeast(1)
    private var currentDesktopHeight: Int = desktopHeight.coerceAtLeast(1)
    private var cursorContext: CursorContext = CursorContext()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pointerScheduler =
        PointerScheduler { delayMs, task ->
            mainHandler.postDelayed(task, delayMs)
            DelayedTask { mainHandler.removeCallbacks(task) }
        }
    private val keyDispatcher =
        KeyDispatcher(
            port = port,
            scheduler = pointerScheduler,
            onLatchesChanged = { events.onModifierLatches(it) },
        )
    private val pointerDispatcher =
        PointerDispatcher(
            port = port,
            scheduler = pointerScheduler,
            onButtonReleased = { hwnd, button ->
                if (button == PointerProtocol.BUTTON_PRIMARY || button == PointerProtocol.BUTTON_SECONDARY) {
                    keyDispatcher.consumeOneShotModifiers(hwnd)
                }
            },
        )

    private val pointerEmitter =
        object : PointerEmitter {
            private fun targetHwnd(): Int = desktop?.hwnd ?: pointerTargetHwnd

            override fun moveAbs(x: Int, y: Int) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.moveAbs(hwnd, x, y)
            }

            override fun moveRel(dx: Int, dy: Int) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.moveRel(hwnd, dx, dy)
            }

            override fun buttonDown(button: Int) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.buttonDown(hwnd, button)
            }

            override fun buttonUp(button: Int, minRemainingHoldMs: Long) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.buttonUp(hwnd, button, minRemainingHoldMs)
            }

            override fun tap(button: Int) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.tap(hwnd, button)
            }

            override fun scroll(vdelta: Int, hdelta: Int) {
                val hwnd = targetHwnd()
                if (hwnd != 0) pointerDispatcher.wheel(hwnd, vdelta, hdelta)
            }

            override fun onThreeFingerTap() {
                events.onThreeFingerTap()
            }
        }

    private val trackpad =
        TrackpadPointer(
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
            emitter = pointerEmitter,
            onCursorChanged = { events.onTrackpadCursor(it) },
        )

    private val directTouch =
        DirectTouchPointer(
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
            emitter = pointerEmitter,
            scheduler = pointerScheduler,
        )

    private val rtsTouch =
        RtsTouchPointer(
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
            emitter = pointerEmitter,
            scheduler = pointerScheduler,
            isExternalCameraActive = { cursorContext.hidden || pointerDispatcher.hasExternalCameraHold() },
        )

    /** Active touch mode, live-toggleable from the session menu. */
    var touchMode: TouchMode = TouchMode.Direct
        set(value) {
            if (field == value) return
            releaseAllPointers()
            field = value
            if (value == TouchMode.Trackpad) {
                events.onTrackpadCursor(trackpad.currentState(System.currentTimeMillis()))
            }
        }

    val trackpadCursor: TrackpadCursorState get() = trackpad.currentState()

    /** Context for the views of the tree: the application's, so they outlive an activity. */
    val viewContext: Context get() = context

    var top: TopView? = null
        private set
    var desktop: WineWindow? = null
        private set
    var cursor: PointerIcon? = null
        private set

    /**
     * The desktop is a text editor only while the soft keyboard is asked for.
     * Otherwise no IME is bound to it, so hardware keys reach Wine as keys
     * instead of feeding an input method's composition (pinyin and the like).
     */
    var softKeyboard: Boolean = false

    /** The view that receives keys: the desktop's whole view. */
    val focusTarget: View? get() = desktop?.windowGroup?.contentView

    fun window(hwnd: Int): WineWindow? = windows[hwnd]

    internal fun register(window: WineWindow) {
        windows[window.hwnd] = window
    }

    internal fun unregister(hwnd: Int) {
        windows.remove(hwnd)
        activeClientSurfaces.remove(hwnd)
    }

    // WineDriver.Listener: called on the main thread.

    override fun onCreateDesktopView() {
        if (top != null) return
        val view = TopView(context, this, desktopWidth, desktopHeight)
        top = view
        messageWindow = WineWindow(this, HWND_MESSAGE, null).also { it.createWindowGroups() }
        events.onDesktop(view)
    }

    override fun onCreateWindow(hwnd: Int, isDesktop: Boolean, opengl: Boolean, parent: Int) {
        AmphoraLog.w(
            "window create hwnd=${Integer.toHexString(hwnd)} desktop=$isDesktop " +
                "opengl=$opengl parent=${Integer.toHexString(parent)}",
        )
        var win = windows[hwnd]
        if (win == null) {
            val top = top ?: return AmphoraLog.w("window ${Integer.toHexString(hwnd)} before the desktop view")
            win = WineWindow(this, hwnd, if (isDesktop) null else windows[parent])
            win.createWindowGroups()
            if (win.parent === desktop) win.createWholeView()
            if (isDesktop) {
                desktop = win
                top.addView(win.createWholeView())
                win.clientGroup?.bringToFront()
                win.windowGroup?.contentView?.requestFocus()
            }
        }
        if (opengl) win.createClientView()
    }

    override fun onDestroyWindow(hwnd: Int) {
        windows[hwnd]?.destroy()
    }

    override fun onWindowPosChanged(
        hwnd: Int,
        flags: Int,
        insertAfter: Int,
        owner: Int,
        style: Int,
        window: Rect,
        client: Rect,
        visible: Rect,
    ) {
        val win = windows[hwnd] ?: return
        win.posChanged(flags, insertAfter, style, client, visible)
        val desktopDescendant = isDesktopDescendant(win)
        if (
            win !== desktop &&
            win.visible &&
            visible.width() >= MIN_APP_WINDOW_PX &&
            visible.height() >= MIN_APP_WINDOW_PX
        ) {
            AmphoraLog.w(
                "window pos hwnd=${Integer.toHexString(hwnd)} " +
                    "parent=${win.parent?.hwnd?.let { Integer.toHexString(it) } ?: "none"} " +
                    "desktopDescendant=$desktopDescendant size=${visible.width()}x${visible.height()}",
            )
        }
        // A virtual desktop takes the size of the display mode a program sets; the view follows.
        if (win === desktop) {
            top?.resize(visible.width(), visible.height())
        } else if (
            !appContentNotified &&
            desktopDescendant &&
            win.visible &&
            visible.width() >= MIN_APP_WINDOW_PX &&
            visible.height() >= MIN_APP_WINDOW_PX
        ) {
            AmphoraLog.w(
                "app window ready hwnd=${Integer.toHexString(hwnd)} " +
                    "parent=${win.parent?.hwnd?.let { Integer.toHexString(it) } ?: "none"} " +
                    "size=${visible.width()}x${visible.height()} ownedOrNested=true",
            )
            notifyAppContentReady()
        }
    }

    override fun onSetParent(hwnd: Int, parent: Int) {
        val win = windows[hwnd] ?: return
        val newParent = windows[parent] ?: return
        win.setParent(newParent)
        if (win.parent === desktop) win.createWholeView()
    }

    override fun onSetCursor(id: Int, width: Int, height: Int, hotspotX: Int, hotspotY: Int, bits: IntArray?) {
        val validBits =
            bits?.takeIf { width > 0 && height > 0 && it.size.toLong() >= width.toLong() * height.toLong() }
        cursor =
            if (validBits != null) {
                PointerIcon.create(
                    Bitmap.createBitmap(validBits, width, height, Bitmap.Config.ARGB_8888),
                    hotspotX.coerceIn(0, width - 1).toFloat(),
                    hotspotY.coerceIn(0, height - 1).toFloat(),
                )
            } else {
                PointerIcon.getSystemIcon(context, id)
            }
        val hidden =
            if (validBits != null) {
                validBits.none { (it ushr 24) != 0 }
            } else {
                id == 0 || id == PointerIcon.TYPE_NULL
            }
        val next = CursorContext(hidden = hidden, isTextInput = validBits == null && id == PointerIcon.TYPE_TEXT)
        if (next != cursorContext) {
            cursorContext = next
            events.onCursorContext(next)
        }
    }

    override fun onSetCursorPos(x: Int, y: Int) {
        trackpad.syncCursorPos(x, y)
        events.onCursorPosChanged(x, y)
    }

    override fun onSetPointerCapture(capture: Boolean) {
        events.onPointerCapture(capture)
    }

    override fun onGamepadRumble(id: Int, lowFreq: Int, highFreq: Int, durationMs: Int) {
        events.onGamepadRumble(id, lowFreq, highFreq, durationMs)
    }

    override fun onFramePresented() {
        events.onFramePresented()
    }

    override fun onSetClipboardText(text: String) {
        events.onSetClipboardText(text)
    }

    internal fun surfaceChanged(hwnd: Int, surface: Surface?, opengl: Boolean) {
        if (opengl && surface != null && activeClientSurfaces.add(hwnd)) {
            events.onPresentMetricsReset()
            notifyAppContentReady()
        } else if (opengl && surface == null) {
            activeClientSurfaces.remove(hwnd)
        }
        port.surfaceChanged(hwnd, surface, opengl)
    }

    /**
     * Win32 popup/owned windows can be nested below another application window.
     * They still belong to the Wine desktop and must count as application content.
     * Keep the Wine parent hierarchy intact; this is detection only.
     */
    private fun isDesktopDescendant(window: WineWindow): Boolean {
        var ancestor = window.parent
        var depth = 0
        while (ancestor != null && depth++ < MAX_WINDOW_ANCESTRY) {
            if (ancestor === desktop) return true
            ancestor = ancestor.parent
        }
        return false
    }

    private fun notifyAppContentReady() {
        if (appContentNotified) return
        appContentNotified = true
        events.onAppContentReady()
    }

    /** A client view's surface is gone (the activity stopped, the view left the tree). */
    internal fun clientSurfaceLost(hwnd: Int) {
        activeClientSurfaces.remove(hwnd)
        port.surfaceChanged(hwnd, null, true)
    }

    internal fun injectRelativeMouse(hwnd: Int, action: Int, dx: Int, dy: Int, buttons: Int, vscroll: Int): Boolean {
        val target = desktop?.hwnd ?: hwnd
        if (target == 0) return false
        if (action == MotionEvent.ACTION_SCROLL && vscroll != 0) {
            return pointerDispatcher.wheel(target, vscroll * PointerProtocol.WHEEL_DELTA)
        }
        var ok = true
        if (dx != 0 || dy != 0) ok = pointerDispatcher.moveRel(target, dx, dy)
        pointerDispatcher.syncHardwareButtons(target, buttons)
        return ok
    }

    internal fun key(hwnd: Int, event: KeyEvent): Boolean = port.key(hwnd, event.action, event.keyCode, event.metaState)

    internal fun desktopSized(width: Int, height: Int) {
        currentDesktopWidth = width.coerceAtLeast(1)
        currentDesktopHeight = height.coerceAtLeast(1)
        trackpad.resize(currentDesktopWidth, currentDesktopHeight)
        directTouch.resize(currentDesktopWidth, currentDesktopHeight)
        rtsTouch.resize(currentDesktopWidth, currentDesktopHeight)
        port.desktopChanged(width, height)
        events.onDesktopSized(width, height)
    }

    internal fun setRtsCameraButton(button: Int) {
        rtsTouch.cameraDragButton = button
    }

    private fun activeHwnd(): Int = desktop?.hwnd ?: pointerTargetHwnd

    internal fun vkeyDown(vkey: Int, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.keyDown(hwnd, vkey, source)
    }

    internal fun vkeyUp(vkey: Int, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.keyUp(hwnd, vkey, source)
    }

    internal fun tapVKey(vkey: Int) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.tapKey(hwnd, vkey)
    }

    internal fun tapVKeyCombo(vkeys: List<Int>) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.tapCombo(hwnd, vkeys)
    }

    internal fun comboDown(vkeys: List<Int>, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.comboDown(hwnd, vkeys, source)
    }

    internal fun comboUp(vkeys: List<Int>, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.comboUp(hwnd, vkeys, source)
    }

    internal fun cycleModifierLatch(vkey: Int): ModifierLatch {
        val hwnd = activeHwnd()
        return if (hwnd != 0) keyDispatcher.cycleModifierLatch(hwnd, vkey) else ModifierLatch.Off
    }

    internal fun releaseKeySource(source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.releaseSource(hwnd, source)
    }

    internal fun clearModifierLatches() {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.clearModifierLatches(hwnd)
    }

    internal fun releaseAllKeys() {
        val hwnd = activeHwnd()
        if (hwnd != 0) keyDispatcher.releaseAll(hwnd)
    }

    internal fun pointerMoveAbs(x: Int, y: Int) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.moveAbs(hwnd, x, y)
    }

    internal fun pointerMoveRel(dx: Int, dy: Int) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.moveRel(hwnd, dx, dy)
    }

    internal fun pointerButtonDown(button: Int, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.buttonDown(hwnd, button, source)
    }

    internal fun pointerButtonUp(button: Int, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.buttonUp(hwnd, button, source = source)
    }

    internal fun pointerTap(button: Int, source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.tap(hwnd, button, source = source)
    }

    internal fun pointerWheel(vdelta: Int, hdelta: Int = 0) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.wheel(hwnd, vdelta, hdelta)
    }

    internal fun releasePointerSource(source: String) {
        val hwnd = activeHwnd()
        if (hwnd != 0) pointerDispatcher.releaseSource(hwnd, source)
    }

    internal fun releaseAllInputs() {
        releaseAllPointers()
        releaseAllKeys()
    }

    internal fun framePresented() {
        // When a Vulkan/OpenGL ClientView is active, WineView only repaints GDI chrome (e.g.
        // a 10 Hz title bar) while 3D frames bypass TextureView via ASurfaceTransaction.
        if (activeClientSurfaces.isEmpty()) events.onFramePresented()
    }

    internal fun releaseAllPointers() {
        trackpad.onCancel()
        directTouch.onCancel()
        rtsTouch.onCancel()
        val hwnd = desktop?.hwnd ?: pointerTargetHwnd
        if (hwnd != 0) pointerDispatcher.releaseAll(hwnd)
    }

    internal fun handleTouchscreenEvent(
        hwnd: Int,
        event: MotionEvent,
        windowOffsetX: Int,
        windowOffsetY: Int,
    ): Boolean {
        pointerTargetHwnd = hwnd
        return when (touchMode) {
            TouchMode.Trackpad -> handleTrackpadTouch(hwnd, event)
            TouchMode.Direct -> handleDirectTouch(event) { idx ->
                DirectTouchSample(
                    id = event.getPointerId(idx),
                    desktopX = (event.getX(idx) + windowOffsetX).roundToInt(),
                    desktopY = (event.getY(idx) + windowOffsetY).roundToInt(),
                    xDp = event.getRawX(idx) / density,
                    yDp = event.getRawY(idx) / density,
                )
            }
            TouchMode.Rts -> handleRtsTouch(event) { idx ->
                DirectTouchSample(
                    id = event.getPointerId(idx),
                    desktopX = (event.getX(idx) + windowOffsetX).roundToInt(),
                    desktopY = (event.getY(idx) + windowOffsetY).roundToInt(),
                    xDp = event.getRawX(idx) / density,
                    yDp = event.getRawY(idx) / density,
                )
            }
        }
    }

    internal fun handleHardwareMouse(hwnd: Int, event: MotionEvent, windowOffsetX: Int, windowOffsetY: Int): Boolean {
        pointerTargetHwnd = hwnd
        val target = desktop?.hwnd ?: hwnd
        if (target == 0) return false
        val x = (event.x + windowOffsetX).roundToInt().coerceIn(0, (currentDesktopWidth - 1).coerceAtLeast(0))
        val y = (event.y + windowOffsetY).roundToInt().coerceIn(0, (currentDesktopHeight - 1).coerceAtLeast(0))
        return when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val vdelta = (event.getAxisValue(MotionEvent.AXIS_VSCROLL) * PointerProtocol.WHEEL_DELTA).roundToInt()
                val hdelta = (event.getAxisValue(MotionEvent.AXIS_HSCROLL) * PointerProtocol.WHEEL_DELTA).roundToInt()
                pointerDispatcher.wheel(target, vdelta, hdelta)
            }
            MotionEvent.ACTION_CANCEL -> {
                pointerDispatcher.releaseAll(target)
                true
            }
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            -> {
                pointerDispatcher.moveAbs(target, x, y)
                pointerDispatcher.syncHardwareButtons(target, event.buttonState)
                true
            }
            else -> false
        }
    }

    internal fun handleCapturedPointer(hwnd: Int, event: MotionEvent, dx: Int, dy: Int): Boolean {
        pointerTargetHwnd = hwnd
        val target = desktop?.hwnd ?: hwnd
        if (target == 0) return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val vdelta = (event.getAxisValue(MotionEvent.AXIS_VSCROLL) * PointerProtocol.WHEEL_DELTA).roundToInt()
                val hdelta = (event.getAxisValue(MotionEvent.AXIS_HSCROLL) * PointerProtocol.WHEEL_DELTA).roundToInt()
                pointerDispatcher.wheel(target, vdelta, hdelta)
            }
            MotionEvent.ACTION_CANCEL -> {
                pointerDispatcher.releaseAll(target)
                true
            }
            else -> {
                if (dx != 0 || dy != 0) pointerDispatcher.moveRel(target, dx, dy)
                pointerDispatcher.syncHardwareButtons(target, event.buttonState)
                true
            }
        }
    }

    internal fun handleTrackpadTouch(hwnd: Int, event: MotionEvent): Boolean {
        if (touchMode != TouchMode.Trackpad) return false
        pointerTargetHwnd = hwnd
        val timeMs = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val id = event.getPointerId(0)
                trackpad.onDown(id, event.getRawX(0) / density, event.getRawY(0) / density, timeMs)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                trackpad.onPointerDown(id, event.getRawX(idx) / density, event.getRawY(idx) / density, timeMs)
            }
            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount.coerceAtMost(MAX_TRACKPAD_POINTERS)
                for (i in 0 until count) {
                    touchIds[i] = event.getPointerId(i)
                    touchXs[i] = event.getRawX(i) / density
                    touchYs[i] = event.getRawY(i) / density
                }
                trackpad.onMove(count, touchIds, touchXs, touchYs, timeMs)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                trackpad.onPointerUp(event.getPointerId(idx), timeMs)
            }
            MotionEvent.ACTION_UP -> {
                val idx = event.actionIndex
                trackpad.onUp(event.getPointerId(idx), timeMs)
            }
            MotionEvent.ACTION_CANCEL -> trackpad.onCancel()
        }
        return true
    }

    private inline fun handleDirectTouch(event: MotionEvent, sampleAt: (Int) -> DirectTouchSample): Boolean {
        val timeMs = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> directTouch.onDown(sampleAt(0), timeMs)
            MotionEvent.ACTION_POINTER_DOWN -> directTouch.onPointerDown(sampleAt(event.actionIndex), timeMs)
            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount.coerceAtMost(MAX_TRACKPAD_POINTERS)
                val samples = ArrayList<DirectTouchSample>(count)
                for (i in 0 until count) samples.add(sampleAt(i))
                directTouch.onMove(samples, timeMs)
            }
            MotionEvent.ACTION_POINTER_UP -> directTouch.onPointerUp(event.getPointerId(event.actionIndex))
            MotionEvent.ACTION_UP -> directTouch.onUp(event.getPointerId(event.actionIndex), timeMs)
            MotionEvent.ACTION_CANCEL -> directTouch.onCancel()
        }
        return true
    }

    private inline fun handleRtsTouch(event: MotionEvent, sampleAt: (Int) -> DirectTouchSample): Boolean {
        val timeMs = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> rtsTouch.onDown(sampleAt(0), timeMs)
            MotionEvent.ACTION_POINTER_DOWN -> rtsTouch.onPointerDown(sampleAt(event.actionIndex), timeMs)
            MotionEvent.ACTION_MOVE -> {
                val count = event.pointerCount.coerceAtMost(MAX_TRACKPAD_POINTERS)
                val samples = ArrayList<DirectTouchSample>(count)
                for (i in 0 until count) samples.add(sampleAt(i))
                rtsTouch.onMove(samples, timeMs)
            }
            MotionEvent.ACTION_POINTER_UP -> rtsTouch.onPointerUp(event.getPointerId(event.actionIndex), timeMs)
            MotionEvent.ACTION_UP -> rtsTouch.onUp(event.getPointerId(event.actionIndex), timeMs)
            MotionEvent.ACTION_CANCEL -> rtsTouch.onCancel()
        }
        return true
    }

    internal fun handleLetterboxTouch(event: MotionEvent, transform: SurfaceTransform? = null): Boolean {
        val hwnd = desktop?.hwnd ?: return false
        if (!isTouchscreenFinger(event)) return false
        pointerTargetHwnd = hwnd
        return when (touchMode) {
            TouchMode.Trackpad -> handleTrackpadTouch(hwnd, event)
            TouchMode.Direct -> {
                val t = transform ?: return false
                if (t.scaleX <= 0f || t.scaleY <= 0f) return false
                handleDirectTouch(event) { idx ->
                    DirectTouchSample(
                        id = event.getPointerId(idx),
                        desktopX = ((event.getX(idx) - t.offsetX) / t.scaleX).roundToInt(),
                        desktopY = ((event.getY(idx) - t.offsetY) / t.scaleY).roundToInt(),
                        xDp = event.getRawX(idx) / density,
                        yDp = event.getRawY(idx) / density,
                    )
                }
            }
            TouchMode.Rts -> {
                val t = transform ?: return false
                if (t.scaleX <= 0f || t.scaleY <= 0f) return false
                handleRtsTouch(event) { idx ->
                    DirectTouchSample(
                        id = event.getPointerId(idx),
                        desktopX = ((event.getX(idx) - t.offsetX) / t.scaleX).roundToInt(),
                        desktopY = ((event.getY(idx) - t.offsetY) / t.scaleY).roundToInt(),
                        xDp = event.getRawX(idx) / density,
                        yDp = event.getRawY(idx) / density,
                    )
                }
            }
        }
    }

    internal fun isTouchscreenFinger(event: MotionEvent): Boolean =
        (event.source and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN &&
            event.pointerCount > 0 &&
            event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER

    companion object {
        const val HWND_MESSAGE: Int = -3 // 0xfffffffd
        const val SWP_NOZORDER: Int = 0x04
        const val WS_VISIBLE: Int = 0x10000000
        private const val MIN_APP_WINDOW_PX: Int = 64
        private const val MAX_WINDOW_ANCESTRY: Int = 32
        private const val MAX_TRACKPAD_POINTERS: Int = 10
    }
}

/** One Wine window. Children are kept in z-order, topmost first. */
internal class WineWindow(val tree: WindowTree, val hwnd: Int, parent: WineWindow?) {
    var parent: WineWindow? = parent
        private set
    val children = ArrayList<WineWindow>()
    var visible: Boolean = false
        private set
    private var visibleRect = Rect()
    private var clientRect = Rect()
    var windowGroup: WindowGroup? = null
        private set
    var clientGroup: WindowGroup? = null
        private set
    private var windowSurface: Surface? = null
    private var windowTexture: SurfaceTexture? = null

    init {
        tree.register(this)
        parent?.children?.add(this)
    }

    fun destroy() {
        visible = false
        tree.unregister(hwnd)
        parent?.children?.remove(this)
        destroyWindowGroups()
        windowSurface?.release()
        windowSurface = null
        windowTexture?.release()
        windowTexture = null
    }

    fun createWindowGroups(): WindowGroup {
        clientGroup?.let { return it }
        val context = tree.viewContext
        val whole = WindowGroup(context, this)
        val client = WindowGroup(context, this)
        windowGroup = whole
        clientGroup = client
        whole.addView(client)
        client.setLayout(
            clientRect.left - visibleRect.left,
            clientRect.top - visibleRect.top,
            clientRect.right - visibleRect.left,
            clientRect.bottom - visibleRect.top,
        )
        parent?.let { parent ->
            parent.createWindowGroups()
            if (visible) addViewToParent()
            whole.setLayout(visibleRect.left, visibleRect.top, visibleRect.right, visibleRect.bottom)
        }
        return client
    }

    private fun destroyWindowGroups() {
        windowGroup?.let { whole ->
            if (parent?.clientGroup != null) removeViewFromParent()
            whole.destroyView()
        }
        clientGroup?.destroyView()
        windowGroup = null
        clientGroup = null
    }

    fun createWholeView(): View {
        val whole = windowGroup ?: run {
            createWindowGroups()
            windowGroup!!
        }
        whole.createView().layout(0, 0, visibleRect.width(), visibleRect.height())
        raiseClientView()
        return whole
    }

    fun createClientView() {
        val client = clientGroup ?: createWindowGroups()
        client.createClientView().layout(0, 0, clientRect.width(), clientRect.height())
        raiseClientView()
    }

    /**
     * A SurfaceView shows through a hole it makes in what the app window drew
     * below it, so the client view goes above the window's own picture: where
     * Vulkan draws, the window surface has nothing to add.
     */
    private fun raiseClientView() {
        val client = clientGroup ?: return
        if (client.contentView is ClientView && windowGroup?.contentView != null) client.bringToFront()
    }

    private fun addViewToParent() {
        val parent = parent ?: return
        val group = parent.clientGroup ?: return
        val whole = windowGroup ?: return
        var pos = group.childCount - 1
        // The parent's content view stays last.
        if (pos >= 0 && group.getChildAt(pos) === group.contentView) pos--
        for (child in parent.children) {
            if (pos < 0 || child === this) break
            if (!child.visible) continue
            if (child === (group.getChildAt(pos) as? WindowGroup)?.window) pos--
        }
        group.addView(whole, pos + 1)
    }

    private fun removeViewFromParent() {
        parent?.clientGroup?.removeView(windowGroup)
    }

    private fun setZOrder(prev: WineWindow?) {
        val siblings = parent?.children ?: return
        siblings.remove(this)
        val pos = if (prev != null) siblings.indexOf(prev) else -1
        siblings.add(pos + 1, this)
    }

    private fun syncViewsZOrder() {
        val parent = parent ?: return
        val group = parent.clientGroup ?: return
        var i = parent.children.size - 1
        var j = 0
        while (i >= 0) {
            val child = parent.children[i]
            if (!child.visible) {
                i--
                continue
            }
            val view = group.getChildAt(j) ?: break
            if (view === group.contentView) {
                i--
                continue
            }
            if (child !== (view as? WindowGroup)?.window) break
            j++
            i--
        }
        while (i >= 0) {
            val child = parent.children[i--]
            if (child.visible) child.windowGroup?.bringToFront()
        }
    }

    fun posChanged(flags: Int, insertAfter: Int, style: Int, client: Rect, visible: Rect) {
        val wasVisible = this.visible
        visibleRect = visible
        clientRect = client
        this.visible = (style and WindowTree.WS_VISIBLE) != 0
        val zorder = (flags and WindowTree.SWP_NOZORDER) == 0
        if (zorder && parent != null) setZOrder(tree.window(insertAfter))

        windowGroup?.let { whole ->
            whole.setLayout(visible.left, visible.top, visible.right, visible.bottom)
            if (parent != null) {
                when {
                    !wasVisible && this.visible -> addViewToParent()
                    wasVisible && !this.visible -> removeViewFromParent()
                    this.visible && zorder -> syncViewsZOrder()
                }
            }
        }
        clientGroup?.setLayout(
            client.left - visible.left,
            client.top - visible.top,
            client.right - visible.left,
            client.bottom - visible.top,
        )
    }

    fun setParent(newParent: WineWindow) {
        windowGroup?.let { whole ->
            if (visible) removeViewFromParent()
            newParent.createWindowGroups()
            whole.setLayout(visibleRect.left, visibleRect.top, visibleRect.right, visibleRect.bottom)
        }
        parent?.children?.remove(this)
        parent = newParent
        newParent.children.add(this)
        if (visible && windowGroup != null) addViewToParent()
    }

    fun setSurface(texture: SurfaceTexture?) {
        if (texture == null) {
            windowSurface?.release()
            windowSurface = null
            return
        }
        if (texture !== windowTexture || windowSurface == null) {
            windowSurface?.release()
            if (texture !== windowTexture) windowTexture?.release()
            windowTexture = texture
            windowSurface = Surface(texture)
        }
        windowSurface?.let { tree.surfaceChanged(hwnd, it, false) }
    }

    /** Event position in the parent's client coordinates (desktop coordinates for top-level windows). */
    fun eventX(event: MotionEvent): Int = Math.round(event.x + (windowGroup?.left ?: 0))

    fun eventY(event: MotionEvent): Int = Math.round(event.y + (windowGroup?.top ?: 0))

    /** Top-level windows and the desktop take input; children leave it to them. */
    val takesInput: Boolean get() = parent == null || parent === tree.desktop
}

/** A Wine window's whole or client area, optionally holding its [WineView]. */
@SuppressLint("ViewConstructor")
internal class WindowGroup(context: Context, val window: WineWindow) : ViewGroup(context) {
    /** A [WineView] for a whole window, a [ClientView] for a client area. */
    var contentView: View? = null
        private set

    init {
        visibility = VISIBLE
    }

    /** layout(), but never empty: a zero-sized view gets no surface. */
    fun setLayout(left: Int, top: Int, right: Int, bottom: Int) {
        layout(left, top, if (right <= left + 1) left + 2 else right, if (bottom <= top + 1) top + 2 else bottom)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        contentView?.layout(0, 0, right - left, bottom - top)
    }

    fun createView(): View {
        contentView?.let { return it }
        val view = WineView(context, window)
        addView(view)
        contentView = view
        return view
    }

    fun createClientView(): View {
        contentView?.let { return it }
        val view = ClientView(context, window)
        addView(view)
        contentView = view
        return view
    }

    fun destroyView() {
        contentView?.let { removeView(it) }
        contentView = null
    }
}

/**
 * The client area of a window that Vulkan (or OpenGL) draws into. Its surface
 * goes to the driver, which adds a layer to it for the swapchain's images; the
 * view itself draws nothing and takes no input, which goes to the window's
 * [WineView] underneath.
 */
@SuppressLint("ViewConstructor")
internal class ClientView(context: Context, val window: WineWindow) :
    SurfaceView(context),
    SurfaceHolder.Callback {
    init {
        holder.addCallback(this)
        visibility = VISIBLE
        isFocusable = false
        isFocusableInTouchMode = false
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit // surfaceChanged always follows

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        voteForRefreshRate()
        window.tree.surfaceChanged(window.hwnd, holder.surface, true)
    }

    /**
     * Tells the compositor what refresh rate this layer wants; the
     * swapchain's layer under it inherits the vote. Under a frame rate limit
     * that cleanly divides a supported display mode (e.g. 30/60 on 120 Hz or
     * 45 on 90/180 Hz), we vote for the limit so the panel can step down; when
     * the limit does not divide any supported mode (e.g. 45 on a 120 Hz panel),
     * we vote for the display's fastest mode instead — Android 15/16
     * SurfaceFlinger otherwise quantizes the layer down to 120/3 = 40 Hz and
     * beats against DXVK_FRAME_RATE=45 with ~5 ms jitter. Without any vote a
     * VRR panel may settle on 60 Hz under a FIFO swapchain.
     */
    private fun voteForRefreshRate() {
        val supported = display?.supportedModes?.map { it.refreshRate }?.toFloatArray() ?: FloatArray(0)
        val rate = layerFrameRateForCap(window.tree.frameRateLimit, supported) ?: return
        val layer = surfaceControl?.takeIf { it.isValid } ?: return
        SurfaceControl.Transaction().use {
            it.setFrameRate(layer, rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT).apply()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        window.tree.clientSurfaceLost(window.hwnd)
    }
}

/** A surface Wine draws one window into. */
@SuppressLint("ViewConstructor")
internal class WineView(context: Context, val window: WineWindow) :
    TextureView(context),
    TextureView.SurfaceTextureListener {
    private val tree: WindowTree get() = window.tree
    private var relAccumX = 0f
    private var relAccumY = 0f

    init {
        surfaceTextureListener = this
        visibility = VISIBLE
        isOpaque = false
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        window.setSurface(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        window.setSurface(surface)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        window.setSurface(null)
        // Keep the texture: Wine may still be drawing into it.
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        tree.framePresented()
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? =
        tree.cursor ?: super.onResolvePointerIcon(event, pointerIndex)

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!window.takesInput) return false
        if (event.source and InputDevice.SOURCE_CLASS_POINTER == 0) return super.onGenericMotionEvent(event)
        return tree.handleHardwareMouse(
            window.hwnd,
            event,
            window.windowGroup?.left ?: 0,
            window.windowGroup?.top ?: 0,
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!window.takesInput) return false
        val offsetX = window.windowGroup?.left ?: 0
        val offsetY = window.windowGroup?.top ?: 0
        if (tree.isTouchscreenFinger(event)) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                requestUnbufferedDispatch(event)
            }
            return tree.handleTouchscreenEvent(window.hwnd, event, offsetX, offsetY)
        }
        return tree.handleHardwareMouse(window.hwnd, event, offsetX, offsetY)
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        if (!window.takesInput) return false
        var rawDx = 0f
        var rawDy = 0f
        for (i in 0 until event.historySize) {
            rawDx += event.getHistoricalX(i)
            rawDy += event.getHistoricalY(i)
        }
        rawDx += event.x
        rawDy += event.y
        relAccumX += rawDx
        relAccumY += rawDy
        val dx = Math.round(relAccumX)
        val dy = Math.round(relAccumY)
        relAccumX -= dx
        relAccumY -= dy
        return tree.handleCapturedPointer(window.hwnd, event, dx, dy)
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        relAccumX = 0f
        relAccumY = 0f
        tree.releaseAllPointers()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in SYSTEM_KEYS) return super.dispatchKeyEvent(event)
        return tree.key(window.hwnd, event) || super.dispatchKeyEvent(event)
    }

    /** The desktop's view is where the soft keyboard types, while it is asked for. */
    override fun onCheckIsTextEditor(): Boolean = window === tree.desktop && tree.softKeyboard

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!onCheckIsTextEditor()) return null
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions =
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return KeyInputConnection(this)
    }

    private companion object {
        val SYSTEM_KEYS =
            setOf(
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE,
            )
    }
}

/**
 * Soft keyboard → key events. Wine's driver takes key codes, not text, so
 * committed text goes out as the key events that type it (BaseInputConnection
 * does this for non-editor views), and deletions become DEL presses.
 */
private class KeyInputConnection(view: View) : BaseInputConnection(view, false) {
    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        repeat(beforeLength) { press(KeyEvent.KEYCODE_DEL) }
        repeat(afterLength) { press(KeyEvent.KEYCODE_FORWARD_DEL) }
        return true
    }

    private fun press(code: Int) {
        sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}

/**
 * The root of the Wine view tree, exactly the size of the Wine desktop. The
 * host scales it to the screen; Android maps touch coordinates back through
 * the scale, so Wine always sees desktop pixels.
 */
@SuppressLint("ViewConstructor")
internal class TopView(context: Context, private val tree: WindowTree, width: Int, height: Int) :
    ViewGroup(context) {
    private var desktopWidth = width
    private var desktopHeight = height

    /** Takes the Wine desktop window's size, which changes with the display mode. */
    fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || (width == desktopWidth && height == desktopHeight)) return
        desktopWidth = width
        desktopHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(desktopWidth, desktopHeight)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        tree.desktopSized(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) =
        Unit // Children are placed by Wine's window positions.
}
