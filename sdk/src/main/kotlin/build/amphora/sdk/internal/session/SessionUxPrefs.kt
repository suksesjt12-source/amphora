package build.amphora.sdk.internal.session

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Session-window state remembered from one session to the next: where the
 * performance HUD and the menu handle sit, the HUD's opacity and lock, and the
 * counters that retire first-run hints.
 *
 * `:wine` only. Every reader and writer runs in the session process
 * ([SessionActivity], [SessionHost], the HUD overlay). SharedPreferences caches
 * its file per process and never sees another process's writes, so the app
 * process must not open this file.
 *
 * Fractions are clamped on read, so a stale or hand-edited value cannot push an
 * overlay off screen. The file and key names are on users' devices: never rename them.
 */
internal class SessionUxPrefs(private val prefs: SharedPreferences) {

    /** HUD horizontal position: 0 is the left edge, 1 the right. */
    var hudXFraction: Float
        get() = fraction(KEY_HUD_X, DEFAULT_HUD_X)
        set(value) = prefs.edit { putFloat(KEY_HUD_X, value) }

    /** HUD vertical position: 0 is the top edge, 1 the bottom. */
    var hudYFraction: Float
        get() = fraction(KEY_HUD_Y, DEFAULT_HUD_Y)
        set(value) = prefs.edit { putFloat(KEY_HUD_Y, value) }

    /** HUD background opacity; an unknown stored key reads as [HudOpacity.Balanced]. */
    var hudOpacity: HudOpacity
        get() = HudOpacity.of(prefs.getString(KEY_HUD_OPACITY, null))
        set(value) = prefs.edit { putString(KEY_HUD_OPACITY, value.key) }

    /** Whether the HUD ignores drags. */
    var hudLocked: Boolean
        get() = prefs.getBoolean(KEY_HUD_LOCKED, DEFAULT_HUD_LOCKED)
        set(value) = prefs.edit { putBoolean(KEY_HUD_LOCKED, value) }

    /** Menu handle position along the top edge: 0 is the left edge, 1 the right. */
    var menuHandleFraction: Float
        get() = fraction(KEY_MENU_HANDLE_X, DEFAULT_MENU_HANDLE_X)
        set(value) = prefs.edit { putFloat(KEY_MENU_HANDLE_X, value) }

    /** Whether the top-edge menu handle is drawn during play. */
    var menuHandleVisible: Boolean
        get() = prefs.getBoolean(KEY_MENU_HANDLE_VISIBLE, DEFAULT_MENU_HANDLE_VISIBLE)
        set(value) = prefs.edit { putBoolean(KEY_MENU_HANDLE_VISIBLE, value) }

    /** Number of sessions that have shown the menu hint so far. */
    var menuHintCount: Int
        get() = prefs.getInt(KEY_MENU_HINT_COUNT, DEFAULT_MENU_HINT_COUNT)
        set(value) = prefs.edit { putInt(KEY_MENU_HINT_COUNT, value) }

    /** Whether Direct Touch emits periodic pointer movement events while a game is active. */
    var directTouchMovementKeepalive: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_TOUCH_KEEPALIVE, false)
        set(value) = prefs.edit { putBoolean(KEY_DIRECT_TOUCH_KEEPALIVE, value) }

    /** Whether the trackpad-mode guide has been shown; it shows once per install. */
    var trackpadGuideShown: Boolean
        get() = prefs.getBoolean(KEY_TRACKPAD_GUIDE_SHOWN, DEFAULT_TRACKPAD_GUIDE_SHOWN)
        set(value) = prefs.edit { putBoolean(KEY_TRACKPAD_GUIDE_SHOWN, value) }

    /** Whether a layout entry has been explicitly stored under [key] (including an explicit reset). */
    fun hasLayout(key: String): Boolean = prefs.contains(key)

    /** A custom on-screen control layout ([OverlayLayouts] encoding) under [key], or null for the default. */
    fun layout(key: String): String? = prefs.getString(key, null)

    fun setLayout(key: String, encoded: String, keepEmpty: Boolean = false) = prefs.edit {
        if (encoded.isEmpty() && !keepEmpty) remove(key) else putString(key, encoded)
    }

    /** Custom KBM / gamepad-to-KBM keybinding overrides ([KbmBindings] encoding) under [key]. */
    fun kbmBindings(key: String): String? = prefs.getString(key, null)

    fun setKbmBindings(key: String, encoded: String) = prefs.edit {
        if (encoded.isEmpty()) remove(key) else putString(key, encoded)
    }

    private fun fraction(key: String, default: Float): Float = prefs.getFloat(key, default).coerceIn(0f, 1f)

    companion object {
        private const val FILE_NAME = "amphora_session_ux"

        private const val KEY_HUD_X = "hud_x_fraction"
        private const val KEY_HUD_Y = "hud_y_fraction"
        private const val KEY_HUD_OPACITY = "hud_opacity"
        private const val KEY_HUD_LOCKED = "hud_locked"
        private const val KEY_MENU_HANDLE_X = "menu_handle_x_fraction"
        private const val KEY_MENU_HANDLE_VISIBLE = "menu_handle_visible"
        private const val KEY_MENU_HINT_COUNT = "menu_hint_count"
        private const val KEY_TRACKPAD_GUIDE_SHOWN = "trackpad_guide_shown"
        private const val KEY_DIRECT_TOUCH_KEEPALIVE = "direct_touch_movement_keepalive"

        private const val DEFAULT_HUD_X = 1f
        private const val DEFAULT_HUD_Y = 0f
        private const val DEFAULT_HUD_LOCKED = false
        private const val DEFAULT_MENU_HANDLE_X = 0.5f
        private const val DEFAULT_MENU_HANDLE_VISIBLE = true
        private const val DEFAULT_MENU_HINT_COUNT = 0
        private const val DEFAULT_TRACKPAD_GUIDE_SHOWN = false

        fun of(context: Context): SessionUxPrefs =
            SessionUxPrefs(context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE))
    }
}
