package life.fxs.purr.feature.call

import android.content.Context
import android.view.View
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import life.fxs.purr.core.media.screenshare.ScreenShareFailureCode
import life.fxs.purr.core.media.screenshare.WhepPlaybackController
import life.fxs.purr.core.media.screenshare.WhepPlaybackRequest
import life.fxs.purr.core.media.screenshare.WhepPlaybackStatus
import life.fxs.purr.domain.call.model.CallConnectionState
import life.fxs.purr.domain.call.model.ScreenShareSession
import life.fxs.purr.domain.call.model.ScreenShareStatus

internal class RemoteScreenPlayback(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<CallState>,
    private val whepPlaybackController: WhepPlaybackController,
    private val activeCallId: () -> String?,
) {
    private val currentCallId: String? get() = activeCallId()
    val shareId: String? get() = currentWhepRequest?.shareId
    private var currentWhepRequest: WhepPlaybackRequest? = null
    private var whepRetryJob: Job? = null
    private var whepRetryAttempt = 0
    private var whepLiveSinceMillis: Long? = null

    init {
        scope.launch {
            whepPlaybackController.status.collect(::onWhepStatusChanged)
        }
    }

    fun createRemoteScreenRenderer(context: Context): View =
        whepPlaybackController.createVideoRenderer(context)

    fun releaseRemoteScreenRenderer(view: View) {
        whepPlaybackController.releaseVideoRenderer(view)
    }

    fun startIfReady(
        share: ScreenShareSession?,
        isOwnedByCurrentUser: Boolean,
    ) {
        val voiceState = state.value.session?.connectionState
        val voiceMediaReady = voiceState == CallConnectionState.Connected ||
            voiceState == CallConnectionState.Reconnecting
        val endpoint = share?.playback
        if (
            voiceMediaReady &&
            share != null && share.callId == currentCallId &&
            share.isWatchableInApp(isOwnedByCurrentUser) &&
            share.status == ScreenShareStatus.Live &&
            endpoint != null
        ) {
            val playbackRequest = WhepPlaybackRequest(
                callId = share.callId,
                shareId = share.shareId,
                url = endpoint.url,
                bearerToken = endpoint.bearerToken,
                expiresAtEpochMillis = endpoint.expiresAtEpochMillis,
            )
            if (currentWhepRequest.shouldReplaceWith(playbackRequest)) {
                if (currentWhepRequest?.shareId != playbackRequest.shareId) whepRetryAttempt = 0
                whepLiveSinceMillis = null
                cancelWhepAutoRetry()
                currentWhepRequest = playbackRequest
                whepPlaybackController.start(playbackRequest)
            }
        }
    }

    fun retry() {
        if (currentCallId == null || state.value.screenShare.remoteState != RemoteScreenShareUiState.Failed) return
        val request = currentWhepRequest ?: return
        if (request.callId != currentCallId || state.value.screenShare.session?.shareId != request.shareId) return
        cancelWhepAutoRetry()
        whepRetryAttempt = 0
        state.update { it.copy(screenShare = it.screenShare.copy(
            remoteState = RemoteScreenShareUiState.Connecting, errorMessage = null)) }
        restartRemotePlaybackWithLatestCredentials(request.shareId)
    }

    private fun cancelWhepAutoRetry() {
        whepRetryJob?.cancel()
        whepRetryJob = null
    }

    /**
     * The owner can briefly lose its WHIP connection and re-publish under the same LIVE share.
     * Retry viewer playback a bounded number of times before exposing a failure.
     */
    private fun scheduleWhepAutoRetry(failed: WhepPlaybackStatus.Failed): Boolean {
        if (failed.code !in WHEP_AUTO_RETRY_CODES || currentCallId == null) return false
        val screenShare = state.value.screenShare
        val share = screenShare.session
        if (share == null || !share.isWatchableInApp(screenShare.isOwnedByCurrentUser) ||
            share.status != ScreenShareStatus.Live ||
            share.shareId != failed.request.shareId || share.callId != currentCallId ||
            failed.request != currentWhepRequest
        ) return false
        val liveSince = whepLiveSinceMillis
        whepLiveSinceMillis = null
        // A stream that played stably for a while earns a fresh retry budget.
        if (liveSince != null && System.currentTimeMillis() - liveSince >= WHEP_STABLE_PLAYBACK_MILLIS) {
            whepRetryAttempt = 0
        }
        val delayMillis = WHEP_RETRY_DELAYS_MILLIS.getOrNull(whepRetryAttempt) ?: return false
        whepRetryAttempt += 1
        cancelWhepAutoRetry()
        val shareId = share.shareId
        whepRetryJob = scope.launch {
            delay(delayMillis)
            restartRemotePlaybackWithLatestCredentials(shareId)
        }
        return true
    }

    private fun restartRemotePlaybackWithLatestCredentials(shareId: String) {
        val screenShare = state.value.screenShare
        val share = screenShare.session
        val endpoint = share?.playback
        if (currentCallId == null || share == null || endpoint == null ||
            endpoint.expiresAtEpochMillis <= System.currentTimeMillis() ||
            !share.isWatchableInApp(screenShare.isOwnedByCurrentUser) ||
            share.status != ScreenShareStatus.Live || share.shareId != shareId || share.callId != currentCallId ||
            currentWhepRequest?.shareId != shareId
        ) {
            // No usable credentials any more: surface the manual retry state. A share change
            // or hangup is handled by its own flow and cancels this job.
            if (currentWhepRequest?.shareId == shareId) {
                state.update { it.copy(screenShare = it.screenShare.copy(
                    remoteState = RemoteScreenShareUiState.Failed)) }
            }
            return
        }
        val request = WhepPlaybackRequest(
            callId = share.callId,
            shareId = share.shareId,
            url = endpoint.url,
            bearerToken = endpoint.bearerToken,
            expiresAtEpochMillis = endpoint.expiresAtEpochMillis,
        )
        currentWhepRequest = request
        whepPlaybackController.start(request)
    }

    fun stop() {
        val shareId = currentWhepRequest?.shareId
        cancelWhepAutoRetry()
        whepRetryAttempt = 0
        whepLiveSinceMillis = null
        currentWhepRequest = null
        if (shareId != null) whepPlaybackController.stop(shareId)
    }

    private fun onWhepStatusChanged(status: WhepPlaybackStatus) {
        if (currentCallId == null) return
        if (status is WhepPlaybackStatus.Idle) return
        if (status is WhepPlaybackStatus.Stopped &&
            (currentWhepRequest == null || status.shareId != currentWhepRequest?.shareId)
        ) return
        val request = when (status) {
            is WhepPlaybackStatus.Connecting -> status.request
            is WhepPlaybackStatus.Buffering -> status.request
            is WhepPlaybackStatus.Live -> status.request
            is WhepPlaybackStatus.Failed -> status.request
            is WhepPlaybackStatus.Idle,
            is WhepPlaybackStatus.Stopped,
            -> null
        }
        if (request != null && request != currentWhepRequest) {
            return
        }
        if (status is WhepPlaybackStatus.Live) {
            if (whepLiveSinceMillis == null) whepLiveSinceMillis = System.currentTimeMillis()
        } else if (status is WhepPlaybackStatus.Failed) {
            if (scheduleWhepAutoRetry(status)) {
                // Keep the viewer in a buffering state while retries are pending.
                state.update { current ->
                    current.copy(screenShare = current.screenShare.copy(
                        remoteState = RemoteScreenShareUiState.Buffering,
                        retryMessage = "${status.message}，正在重试（$whepRetryAttempt/${WHEP_RETRY_DELAYS_MILLIS.size}）",
                        errorMessage = null))
                }
                return
            }
            whepLiveSinceMillis = null
            whepPlaybackController.reportFailure(status.request, status.code)
        }
        val remoteState = when (status) {
            WhepPlaybackStatus.Idle -> RemoteScreenShareUiState.None
            is WhepPlaybackStatus.Connecting -> RemoteScreenShareUiState.Connecting
            is WhepPlaybackStatus.Buffering -> RemoteScreenShareUiState.Buffering
            is WhepPlaybackStatus.Live -> RemoteScreenShareUiState.Live
            is WhepPlaybackStatus.Failed -> RemoteScreenShareUiState.Failed
            is WhepPlaybackStatus.Stopped -> RemoteScreenShareUiState.Stopped
        }
        state.update { current ->
            current.copy(
                screenShare = current.screenShare.copy(
                    remoteState = remoteState,
                    retryMessage = null,
                    remoteAspectRatio = if (status is WhepPlaybackStatus.Live &&
                        status.width > 0 && status.height > 0
                    ) {
                        (status.width.toFloat() / status.height).coerceIn(0.2f, 5f)
                    } else {
                        current.screenShare.remoteAspectRatio
                    },
                    errorMessage = (status as? WhepPlaybackStatus.Failed)?.message
                        ?: current.screenShare.errorMessage,
                ),
            )
        }
    }

    private companion object {
        val WHEP_RETRY_DELAYS_MILLIS = listOf(2_000L, 3_000L, 5_000L, 8_000L, 10_000L, 10_000L, 10_000L)
        const val WHEP_STABLE_PLAYBACK_MILLIS = 15_000L
        val WHEP_AUTO_RETRY_CODES = setOf(
            ScreenShareFailureCode.ConnectTimeout,
            ScreenShareFailureCode.NetworkUnavailable,
            ScreenShareFailureCode.IceConnection,
            ScreenShareFailureCode.FirstFrameTimeout,
            ScreenShareFailureCode.PlaybackStalled,
            ScreenShareFailureCode.StreamEnded,
        )
    }
}

private fun WhepPlaybackRequest?.shouldReplaceWith(next: WhepPlaybackRequest): Boolean {
    val current = this ?: return true
    return current.callId != next.callId || current.shareId != next.shareId || current.url != next.url
}
