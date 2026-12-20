package com.asteri.wear

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The remote's own options, kept on the watch. */
data class WatchOptions(
    /** Stay on the always-on display instead of returning to the watch face. */
    val alwaysOn: Boolean = true,
    /** Close five minutes after playback stops. */
    val closeWhenIdle: Boolean = true,
    /** Open by itself when playback starts on the phone. */
    val openOnPlay: Boolean = true,
    /** Close when the watch comes off the wrist, and do not open by itself while it is off. */
    val closeOffWrist: Boolean = true,
)

class WatchSettings private constructor(
    context: Context,
) {
    private val preferences = context.getSharedPreferences("remote", Context.MODE_PRIVATE)
    private val _options = MutableStateFlow(read())
    val options: StateFlow<WatchOptions> = _options.asStateFlow()

    private fun read() =
        WatchOptions(
            alwaysOn = preferences.getBoolean(ALWAYS_ON, true),
            closeWhenIdle = preferences.getBoolean(CLOSE_WHEN_IDLE, true),
            openOnPlay = preferences.getBoolean(OPEN_ON_PLAY, true),
            closeOffWrist = preferences.getBoolean(CLOSE_OFF_WRIST, true),
        )

    fun update(options: WatchOptions) {
        preferences.edit {
            putBoolean(ALWAYS_ON, options.alwaysOn)
            putBoolean(CLOSE_WHEN_IDLE, options.closeWhenIdle)
            putBoolean(OPEN_ON_PLAY, options.openOnPlay)
            putBoolean(CLOSE_OFF_WRIST, options.closeOffWrist)
        }
        _options.value = options
    }

    companion object {
        private const val ALWAYS_ON = "always_on"
        private const val CLOSE_WHEN_IDLE = "close_when_idle"
        private const val OPEN_ON_PLAY = "open_on_play"
        private const val CLOSE_OFF_WRIST = "close_off_wrist"

        @Volatile
        private var instance: WatchSettings? = null

        fun get(context: Context): WatchSettings =
            instance ?: synchronized(this) {
                instance ?: WatchSettings(context.applicationContext).also { instance = it }
            }
    }
}
