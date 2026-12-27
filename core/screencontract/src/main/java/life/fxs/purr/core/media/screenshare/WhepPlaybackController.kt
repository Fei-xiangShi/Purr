package life.fxs.purr.core.media.screenshare

import android.content.Context
import android.view.View
import kotlinx.coroutines.flow.StateFlow

data class WhepPlaybackRequest(
    val callId: String,
    val shareId: String,
    val url: String,
    val bearerToken: String,
    val expiresAtEpochMillis: Long,
)

sealed interface WhepPlaybackStatus {
    data object Idle : WhepPlaybackStatus
    data class Connecting(val request: WhepPlaybackRequest) : WhepPlaybackStatus
    data class Buffering(val request: WhepPlaybackRequest) : WhepPlaybackStatus
    data class Live(val request: WhepPlaybackRequest, val width: Int = 0, val height: Int = 0) : WhepPlaybackStatus
    data class Failed(
        val request: WhepPlaybackRequest,
        val message: String,
        val code: ScreenShareFailureCode = ScreenShareFailureCode.Playback,
    ) : WhepPlaybackStatus
    data class Stopped(val shareId: String?) : WhepPlaybackStatus
}

interface WhepPlaybackController {
    val status: StateFlow<WhepPlaybackStatus>
    fun start(request: WhepPlaybackRequest)
    fun stop(shareId: String? = null)

    /**
     * Records a final playback failure. Failed statuses are not reported by the controller
     * itself so the owner of the retry policy can report once after retries are exhausted.
     */
    fun reportFailure(request: WhepPlaybackRequest, code: ScreenShareFailureCode)
    fun createVideoRenderer(context: Context): View
    fun releaseVideoRenderer(view: View)
}
