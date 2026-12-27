package life.fxs.purr.feature.call

import android.app.Activity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import life.fxs.purr.core.common.AppResult
import life.fxs.purr.core.media.screenshare.ScreenCapturePermission
import life.fxs.purr.core.media.screenshare.ScreenSharePublishRequest
import life.fxs.purr.core.media.screenshare.ScreenSharePublisherController
import life.fxs.purr.core.media.screenshare.WhepPlaybackController
import life.fxs.purr.core.presentation.toCallUserMessage
import life.fxs.purr.domain.call.model.ScreenShareSnapshot
import life.fxs.purr.domain.call.model.ScreenShareSource
import life.fxs.purr.domain.call.model.ScreenShareStatus
import life.fxs.purr.domain.call.usecase.CreateScreenShareUseCase
import life.fxs.purr.domain.call.usecase.ObserveScreenShareUseCase
import life.fxs.purr.domain.call.usecase.StopScreenShareUseCase

internal class CallScreenShareCoordinator(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<CallState>,
    private val effects: MutableSharedFlow<CallEffect>,
    private val observeScreenShareUseCase: ObserveScreenShareUseCase,
    private val createScreenShareUseCase: CreateScreenShareUseCase,
    private val stopScreenShareUseCase: StopScreenShareUseCase,
    private val screenSharePublisherController: ScreenSharePublisherController,
    whepPlaybackController: WhepPlaybackController,
) {
    private var currentCallId: String? = null
    val playback = RemoteScreenPlayback(scope, state, whepPlaybackController) { currentCallId }
    private var screenShareJob: Job? = null
    private var screenShareCreationJob: Job? = null
    private var pendingPublishRequest: ScreenSharePublishRequest? = null

    fun bind(callId: String) {
        if (currentCallId != callId) {
            detach()
            currentCallId = callId
        }
        if (screenShareJob?.isActive != true) {
            screenShareJob = scope.launch {
                observeScreenShareUseCase(callId).collect(::onScreenShareChanged)
            }
        }
        val screen = state.value.screenShare
        playback.startIfReady(screen.session, screen.isOwnedByCurrentUser)
    }

    fun detach(stopPublisherFor: String? = null, stopOnServer: Boolean = false) {
        val shareId = pendingPublishRequest?.shareId ?: state.value.screenShare.session?.shareId
        currentCallId = null
        screenShareJob?.cancel()
        screenShareJob = null
        pendingPublishRequest = null
        playback.stop()
        if (stopPublisherFor == null) return
        screenSharePublisherController.stop(stopPublisherFor)
        if (stopOnServer) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { stopScreenShareUseCase(stopPublisherFor, shareId) }
            }
        }
    }

    fun onIntent(intent: CallIntent.ScreenShare) {
        when (intent) {
            CallIntent.OpenScreenSharePicker -> openScreenSharePicker()
            CallIntent.DismissScreenSharePicker -> dismissScreenSharePicker()
            is CallIntent.SelectPublishQuality -> {
                if (state.value.screenShare.session?.status !in ACTIVE_SCREEN_SHARE_STATUSES &&
                    !state.value.screenShare.isCreating && pendingPublishRequest == null
                ) {
                    state.update { it.copy(screenShare = it.screenShare.copy(publishQuality = intent.quality)) }
                }
            }
            CallIntent.StartMobileScreenShare -> createScreenShare(ScreenShareSource.Mobile)
            CallIntent.StartObsScreenShare -> createScreenShare(ScreenShareSource.Obs)
            is CallIntent.ScreenCapturePermissionResult -> handleScreenCapturePermission(intent)
            CallIntent.StopScreenShare -> stopScreenShare()
            CallIntent.RetryRemoteScreenShare -> playback.retry()
            CallIntent.DismissObsSetup -> dismissObsSetup()
        }
    }

    private fun openScreenSharePicker() {
        if (state.value.screenState != CallScreenState.Active) return
        state.update { current ->
            current.copy(
                screenShare = current.screenShare.copy(sourcePickerVisible = true),
            )
        }
    }

    private fun dismissScreenSharePicker() {
        state.update { current ->
            current.copy(
                screenShare = current.screenShare.copy(sourcePickerVisible = false),
            )
        }
    }

    private fun dismissObsSetup() {
        state.update { current ->
            current.copy(
                screenShare = current.screenShare.copy(obsSetupVisible = false),
            )
        }
    }

    private fun createScreenShare(source: ScreenShareSource) {
        val callId = currentCallId ?: return
        if (state.value.screenState != CallScreenState.Active) return
        if (state.value.screenShare.session?.status in ACTIVE_SCREEN_SHARE_STATUSES) return
        if (screenShareCreationJob?.isActive == true) return
        val quality = state.value.screenShare.publishQuality
        state.update { it.copy(screenShare = it.screenShare.copy(isCreating = true)) }
        screenShareCreationJob = scope.launch {
            try {
                // A created server share must be compensated even if navigation
                // cancels the screen while the HTTP response is in flight.
                withContext(NonCancellable) {
                    dismissScreenSharePicker()
                    when (val result = createScreenShareUseCase(callId, source)) {
                        is AppResult.Success -> {
                            if (currentCallId != callId ||
                                state.value.session?.connectionState?.isResumable != true
                            ) {
                                stopScreenShareUseCase(callId, result.value.shareId)
                                return@withContext
                            }
                            val publishing = result.value.publishing
                            if (publishing == null) {
                                effects.emit(CallEffect.ShowMessage("服务器未返回投屏发布凭证"))
                                stopScreenShareUseCase(callId, result.value.shareId)
                                return@withContext
                            }
                            if (source == ScreenShareSource.Obs) {
                                state.update { current ->
                                    current.copy(
                                        screenShare = current.screenShare.copy(
                                            session = result.value,
                                            isOwnedByCurrentUser = true,
                                            obsPublishing = publishing,
                                            obsSetupVisible = true,
                                        ),
                                    )
                                }
                                return@withContext
                            }
                            val request = ScreenSharePublishRequest(
                                callId = result.value.callId,
                                shareId = result.value.shareId,
                                whipUrl = publishing.whip.url,
                                bearerToken = publishing.whip.bearerToken,
                                expiresAtEpochMillis = publishing.whip.expiresAtEpochMillis,
                                quality = quality,
                            )
                            pendingPublishRequest = request
                            screenSharePublisherController.prepare(request)
                            effects.emit(CallEffect.RequestScreenCapturePermission(request))
                        }
                        is AppResult.Failure -> {
                            if (currentCallId != callId) return@withContext
                            effects.emit(
                                CallEffect.ShowMessage(
                                    result.error.toCallUserMessage("无法开始屏幕共享，请稍后重试"),
                                ),
                            )
                        }
                    }
                }
            } finally {
                state.update { it.copy(screenShare = it.screenShare.copy(isCreating = false)) }
            }
        }
    }

    private fun handleScreenCapturePermission(result: CallIntent.ScreenCapturePermissionResult) {
        val request = pendingPublishRequest ?: return
        pendingPublishRequest = null
        if (currentCallId != request.callId ||
            state.value.session?.connectionState?.isResumable != true
        ) return
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            screenSharePublisherController.permissionDenied(request)
            scope.launch {
                effects.emit(CallEffect.ShowMessage("未授予屏幕录制权限，语音通话不受影响"))
            }
            return
        }
        screenSharePublisherController.start(
            request,
            ScreenCapturePermission(result.resultCode, result.data),
        )
    }

    private fun stopScreenShare() {
        val callId = currentCallId ?: return
        val shareId = pendingPublishRequest?.shareId ?: state.value.screenShare.session?.shareId ?: return
        pendingPublishRequest = null
        playback.stop()
        scope.launch {
            when (val result = stopScreenShareUseCase(callId, shareId)) {
                is AppResult.Success -> Unit
                is AppResult.Failure -> effects.emit(
                    CallEffect.ShowMessage(
                        result.error.toCallUserMessage("本地投屏已停止，但服务器状态同步失败"),
                    ),
                )
            }
        }
    }

    private fun onScreenShareChanged(snapshot: ScreenShareSnapshot) {
        if (snapshot.callId != currentCallId ||
            state.value.session?.connectionState?.isResumable != true
        ) return
        val share = snapshot.session
        val isViewer = share != null && share.isWatchableInApp(snapshot.isOwnedByCurrentUser)
        val baseRemoteState = when {
            !isViewer -> RemoteScreenShareUiState.None
            share.status == ScreenShareStatus.Authorized -> RemoteScreenShareUiState.Preparing
            share.status == ScreenShareStatus.Live && playback.shareId == share.shareId ->
                state.value.screenShare.remoteState
            share.status == ScreenShareStatus.Live -> RemoteScreenShareUiState.Connecting
            share.status == ScreenShareStatus.Stopping || share.status == ScreenShareStatus.Stopped ->
                RemoteScreenShareUiState.Stopped
            share.status == ScreenShareStatus.Failed || share.status == ScreenShareStatus.Expired ->
                RemoteScreenShareUiState.Failed
            else -> RemoteScreenShareUiState.None
        }
        state.update { current ->
            current.copy(
                screenShare = current.screenShare.copy(
                    session = share,
                    isOwnedByCurrentUser = snapshot.isOwnedByCurrentUser,
                    localState = snapshot.localState,
                    remoteState = baseRemoteState,
                    retryMessage = current.screenShare.retryMessage.takeIf {
                        baseRemoteState == RemoteScreenShareUiState.Buffering && current.screenShare.session?.shareId == share?.shareId
                    },
                    errorMessage = share?.errorMessage ?: snapshot.syncErrorMessage
                        ?: current.screenShare.errorMessage.takeIf {
                            current.screenShare.session?.shareId == share?.shareId &&
                                baseRemoteState == RemoteScreenShareUiState.Failed
                        },
                    obsSetupVisible = current.screenShare.obsSetupVisible &&
                        share?.status in ACTIVE_SCREEN_SHARE_STATUSES,
                    obsPublishing = if (share?.source == ScreenShareSource.Obs && snapshot.isOwnedByCurrentUser) {
                        share.publishing ?: current.screenShare.obsPublishing.takeIf {
                            current.screenShare.session?.shareId == share.shareId &&
                                share.status in ACTIVE_SCREEN_SHARE_STATUSES
                        }
                    } else {
                        null
                    },
                ),
            )
        }

        if (isViewer && share.status == ScreenShareStatus.Live && share.playback != null) {
            playback.startIfReady(share, snapshot.isOwnedByCurrentUser)
        } else {
            playback.stop()
        }
    }

    private companion object {
        val ACTIVE_SCREEN_SHARE_STATUSES = setOf(
            ScreenShareStatus.Authorized,
            ScreenShareStatus.Live,
            ScreenShareStatus.Stopping,
        )
    }
}
