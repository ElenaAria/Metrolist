package com.metrolist.android.wear

import com.asteri.wear.protocol.WearPaths
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/** Receives messages from the Asteri watch app; the Data Layer only delivers them from the same package and signature. */
class WatchListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (!event.path.startsWith(WearPaths.PREFIX)) return
        WatchBridge.get(this).onMessage(event.sourceNodeId, event.path, event.data)
    }
}
