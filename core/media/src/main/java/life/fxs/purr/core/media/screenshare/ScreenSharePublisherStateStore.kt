package life.fxs.purr.core.media.screenshare

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Fresh owner publishing credentials fetched from the server while recovering. */
data class ScreenSharePublishCredentials(
    val bearerToken: String,
    val expiresAtEpochMillis: Long,
)

/** The server definitively refused new credentials (share ended, not owner, auth gone). */
class ScreenSharePublishCredentialsRejectedException(message: String) : Exception(message)

interface ScreenSharePublishCredentialRefresher {
    /**
     * @throws ScreenSharePublishCredentialsRejectedException when the server refuses
     * @throws Exception for transient failures that may be retried
     */
    suspend fun refreshPublishing(callId: String, shareId: String): ScreenSharePublishCredentials
}

@Singleton
class ScreenSharePublisherStateStore @Inject constructor() {
    private val mutableStatus = MutableStateFlow<ScreenSharePublisherStatus>(
        ScreenSharePublisherStatus.Idle,
    )
    val status: StateFlow<ScreenSharePublisherStatus> = mutableStatus.asStateFlow()

    fun requestingPermission(request: ScreenSharePublishRequest) {
        mutableStatus.value = ScreenSharePublisherStatus.RequestingPermission(request)
    }

    fun connecting(request: ScreenSharePublishRequest) {
        mutableStatus.value = ScreenSharePublisherStatus.Connecting(request)
    }

    fun live(request: ScreenSharePublishRequest) {
        if (canTransitionToLive(request)) {
            mutableStatus.value = ScreenSharePublisherStatus.Live(request)
        }
    }

    fun reconnecting(request: ScreenSharePublishRequest, attempt: Int) {
        if (canTransitionToLive(request)) {
            mutableStatus.value = ScreenSharePublisherStatus.Reconnecting(request, attempt)
        }
    }

    private fun canTransitionToLive(request: ScreenSharePublishRequest): Boolean {
        val current = mutableStatus.value
        return (current is ScreenSharePublisherStatus.Connecting ||
            current is ScreenSharePublisherStatus.Live ||
            current is ScreenSharePublisherStatus.Reconnecting) &&
            current.requestOrNull() == request
    }

    fun stopping(request: ScreenSharePublishRequest) {
        if (mutableStatus.value.requestOrNull()?.shareId == request.shareId) {
            mutableStatus.value = ScreenSharePublisherStatus.Stopping(request)
        }
    }

    fun failed(callId: String?, shareId: String?, message: String) {
        val active = mutableStatus.value.requestOrNull()
        if (active != null && shareId != null && active.shareId != shareId) return
        mutableStatus.value = ScreenSharePublisherStatus.Failed(callId, shareId, message)
    }

    fun idle(callId: String? = null, shareId: String? = null) {
        if (shareId != null && mutableStatus.value.requestOrNull()?.shareId != shareId) return
        val activeCallId = mutableStatus.value.callIdOrNull()
        if (callId == null || activeCallId == null || activeCallId == callId) {
            mutableStatus.value = ScreenSharePublisherStatus.Idle
        }
    }
}
