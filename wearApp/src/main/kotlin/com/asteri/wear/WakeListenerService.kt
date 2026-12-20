package com.asteri.wear

import com.asteri.wear.protocol.WearPaths
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.runBlocking

/** Opens the remote when the phone starts playing, as the user's options allow. */
class WakeListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != WearPaths.WAKE || MainActivity.visible) return
        val options = WatchSettings.get(this).options.value
        if (!options.openOnPlay) return
        // Listener callbacks run on a background thread, so waiting for the sensor's first reading is fine here.
        if (options.closeOffWrist && !runBlocking { WristState.isOnWrist(this@WakeListenerService) }) return
        PlaybackChip.openRemote(this)
    }
}
