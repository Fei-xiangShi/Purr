package life.fxs.purr.data.call.livekit

import io.livekit.android.room.Room
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CallRoom(val callId: String, val room: Room)

internal fun Room.callPeer(callId: String) = remoteParticipants.entries.firstOrNull {
    it.key.value.endsWith("-$callId")
}

interface CallRoomStateProvider {
    val room: StateFlow<CallRoom?>
}

@Singleton
class MutableCallRoomStateProvider @Inject constructor() : CallRoomStateProvider {
    private val mutableRoom = MutableStateFlow<CallRoom?>(null)

    override val room: StateFlow<CallRoom?> = mutableRoom.asStateFlow()

    fun update(room: CallRoom?) {
        mutableRoom.value = room
    }
}
