package club.touchtech.openmemeband.features.remote

import android.content.Context

class BandRemotePrefs(context: Context) {
    companion object {
        private const val SP_NAME = "omb_band_remote_prefs"
        private const val KEY_MOUSE_MODE = "mouse_mode"
        private const val KEY_DRAG_MODE = "drag_mode"
        const val DRAG_MODE_LEGACY = "legacy"
        const val DRAG_MODE_TRUE_DRAG = "trueDrag"
    }

    private val sp = context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    var mouseMode: Boolean
        get() = sp.getBoolean(KEY_MOUSE_MODE, false)
        set(value) = sp.edit().putBoolean(KEY_MOUSE_MODE, value).apply()

    var dragMode: String
        get() = sp.getString(KEY_DRAG_MODE, DRAG_MODE_LEGACY) ?: DRAG_MODE_LEGACY
        set(value) = sp.edit().putString(KEY_DRAG_MODE, value).apply()
}
