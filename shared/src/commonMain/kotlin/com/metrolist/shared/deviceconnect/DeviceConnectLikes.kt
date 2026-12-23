package com.metrolist.shared.deviceconnect

import com.metrolist.shared.state.SongLikeChange
import com.metrolist.shared.state.SongLikeState
import kotlinx.coroutines.flow.Flow

/** The liked songs that Device Connect keeps in step between connected devices of one account. */
internal interface DeviceConnectLikes {
    /** Changes the user made on this device. */
    val changes: Flow<SongLikeChange>

    fun apply(change: SongLikeChange)

    /** Catches up on likes made while the devices were not connected. */
    fun onPeerConnected()

    object Library : DeviceConnectLikes {
        override val changes: Flow<SongLikeChange> get() = SongLikeState.userLikeChanges

        override fun apply(change: SongLikeChange) = SongLikeState.applyPeerLike(change)

        override fun onPeerConnected() = SongLikeState.refreshLikesFromRemoteAsync()
    }
}
