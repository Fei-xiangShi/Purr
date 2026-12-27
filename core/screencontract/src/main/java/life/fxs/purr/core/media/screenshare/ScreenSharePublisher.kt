package life.fxs.purr.core.media.screenshare

import android.content.Intent
import kotlinx.coroutines.flow.StateFlow

data class ScreenSharePublishRequest(
    val callId: String,
    val shareId: String,
    val whipUrl: String,
    val bearerToken: String,
    val expiresAtEpochMillis: Long,
    val quality: ScreenShareQuality = ScreenShareQuality.FULL_HD60,
)

data class ScreenCapturePermission(
    val resultCode: Int,
    val data: Intent,
)

sealed interface ScreenSharePublisherStatus {
    data object Idle : ScreenSharePublisherStatus
    data class RequestingPermission(val request: ScreenSharePublishRequest) : ScreenSharePublisherStatus
    data class Connecting(val request: ScreenSharePublishRequest) : ScreenSharePublisherStatus
    data class Live(val request: ScreenSharePublishRequest) : ScreenSharePublisherStatus

    /** WHIP dropped; sources and MediaProjection are kept while the publisher retries. */
    data class Reconnecting(
        val request: ScreenSharePublishRequest,
        val attempt: Int,
    ) : ScreenSharePublisherStatus
    data class Stopping(val request: ScreenSharePublishRequest) : ScreenSharePublisherStatus
    data class Failed(
        val callId: String?,
        val shareId: String?,
        val message: String,
    ) : ScreenSharePublisherStatus
}

interface ScreenSharePublisherController {
    val status: StateFlow<ScreenSharePublisherStatus>
    fun prepare(request: ScreenSharePublishRequest)
    fun start(request: ScreenSharePublishRequest, permission: ScreenCapturePermission)
    fun permissionDenied(request: ScreenSharePublishRequest)
    fun stop(callId: String? = null)
}

fun ScreenSharePublisherStatus.requestOrNull(): ScreenSharePublishRequest? = when (this) {
    is ScreenSharePublisherStatus.RequestingPermission -> request
    is ScreenSharePublisherStatus.Connecting -> request
    is ScreenSharePublisherStatus.Live -> request
    is ScreenSharePublisherStatus.Reconnecting -> request
    is ScreenSharePublisherStatus.Stopping -> request
    is ScreenSharePublisherStatus.Idle,
    is ScreenSharePublisherStatus.Failed,
    -> null
}

fun ScreenSharePublisherStatus.callIdOrNull(): String? = when (this) {
    is ScreenSharePublisherStatus.Failed -> callId
    else -> requestOrNull()?.callId
}
