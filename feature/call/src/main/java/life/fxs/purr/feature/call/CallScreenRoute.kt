package life.fxs.purr.feature.call

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import life.fxs.purr.domain.call.model.CallPreparationRequest
import life.fxs.purr.domain.call.model.CallTiming
import life.fxs.purr.domain.call.model.canShowLocalAudioActivity
import life.fxs.purr.domain.call.model.canShowRemoteAudioActivity

@Composable
fun CallScreenRoute(
    request: CallPreparationRequest,
    partnerName: String = "对方",
    partnerAvatarUrl: String? = null,
    partnerAvatarModifier: Modifier = Modifier,
    onCallSurfaceVisibilityChanged: (Boolean) -> Unit = {},
    onCallEnded: () -> Unit,
    viewModel: CallViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val localAudioLevelState = viewModel.localAudioLevel.collectAsStateWithLifecycle()
    val remoteAudioLevelState = viewModel.remoteAudioLevel.collectAsStateWithLifecycle()
    val showLocalAudioActivity = !state.screenState.isTerminalPresentation() &&
        state.session?.canShowLocalAudioActivity == true
    val showRemoteAudioActivity = !state.screenState.isTerminalPresentation() &&
        state.session?.canShowRemoteAudioActivity == true
    val context = androidx.compose.ui.platform.LocalContext.current
    val callDurationSeconds = rememberCallDurationSeconds(
        timing = state.session?.timing ?: CallTiming(),
        callId = state.session?.callId,
    )
    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val activity = context.findActivity()
        val permanentlyDenied = !granted && activity != null &&
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
        viewModel.onIntent(
            CallIntent.MicrophonePermissionResult(
                granted = granted,
                permanentlyDenied = permanentlyDenied,
            ),
        )
    }
    val requestMicrophonePermission = {
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            viewModel.onIntent(CallIntent.MicrophonePermissionResult(granted = true))
        } else {
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { requestMicrophonePermission() }
    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.onIntent(
            CallIntent.ScreenCapturePermissionResult(
                resultCode = result.resultCode,
                data = result.data,
            ),
        )
    }

    LaunchedEffect(viewModel, context) {
        viewModel.effects.collect { effect ->
            when (effect) {
                CallEffect.OpenAppSettings -> context.openAppSettings()
                CallEffect.NavigateHome -> onCallEnded()
                is CallEffect.RequestScreenCapturePermission -> {
                    val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
                }
                CallEffect.RequestMicrophonePermission -> {
                    if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        requestMicrophonePermission()
                    }
                }
                is CallEffect.ShowMessage -> Toast.makeText(
                    context,
                    effect.message,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // Only the call identity restarts this effect: a display name that arrives or changes
    // while the screen is open must not start the call again.
    val currentPartnerName by rememberUpdatedState(partnerName)
    LaunchedEffect(request) {
        val partnerName = currentPartnerName
        when (request) {
            is CallPreparationRequest.NewOutgoing -> viewModel.onIntent(
                CallIntent.StartNewOutgoingCall(
                    pairId = request.pairId,
                    remoteDisplayName = partnerName,
                ),
            )
            is CallPreparationRequest.Existing -> viewModel.onIntent(
                CallIntent.OpenExistingCall(
                    pairId = request.pairId,
                    callId = request.callId,
                    remoteDisplayName = partnerName,
                    direction = request.direction,
                ),
            )
        }
    }

    CallNavHost(
        state = state,
        callDurationSeconds = callDurationSeconds,
        // Levels are passed as providers and read in the leaf that draws them, so audio
        // samples do not recompose the whole call surface (including the video panel).
        localAudioLevel = {
            if (showLocalAudioActivity) localAudioLevelState.value else 0f
        },
        remoteAudioLevel = {
            if (showRemoteAudioActivity) remoteAudioLevelState.value else 0f
        },
        partnerName = partnerName,
        partnerAvatarUrl = partnerAvatarUrl,
        partnerAvatarModifier = partnerAvatarModifier,
        onCallSurfaceVisibilityChanged = onCallSurfaceVisibilityChanged,
        onMuteToggle = { viewModel.onIntent(CallIntent.MuteToggle) },
        onRouteSelect = { route -> viewModel.onIntent(CallIntent.RouteSelect(route)) },
        onOpenScreenSharePicker = { viewModel.onIntent(CallIntent.OpenScreenSharePicker) },
        onDismissScreenSharePicker = { viewModel.onIntent(CallIntent.DismissScreenSharePicker) },
        onSelectPublishQuality = { viewModel.onIntent(CallIntent.SelectPublishQuality(it)) },
        onStartMobileScreenShare = { viewModel.onIntent(CallIntent.StartMobileScreenShare) },
        onStartObsScreenShare = { viewModel.onIntent(CallIntent.StartObsScreenShare) },
        onStopScreenShare = { viewModel.onIntent(CallIntent.StopScreenShare) },
        onRetryRemoteScreenShare = { viewModel.onIntent(CallIntent.RetryRemoteScreenShare) },
        onDismissObsSetup = { viewModel.onIntent(CallIntent.DismissObsSetup) },
        createRemoteScreenRenderer = viewModel::createRemoteScreenRenderer,
        releaseRemoteScreenRenderer = viewModel::releaseRemoteScreenRenderer,
        onEndCall = { viewModel.onIntent(CallIntent.EndCall) },
    )
}

@Composable
private fun rememberCallDurationSeconds(timing: CallTiming, callId: String?): Long {
    val elapsedSeconds = remember(callId) { mutableLongStateOf(0L) }
    LaunchedEffect(callId, timing) {
        fun synchronizedDurationSeconds(): Long = timing
            .durationAtMonotonicMillis(System.nanoTime() / 1_000_000L)
            .div(1_000L)
        elapsedSeconds.longValue = synchronizedDurationSeconds()
        if (!timing.isRunning) return@LaunchedEffect
        while (true) {
            delay(CALL_DURATION_TICK_INTERVAL_MILLIS)
            elapsedSeconds.longValue = synchronizedDurationSeconds()
        }
    }
    return elapsedSeconds.longValue
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun Context.openAppSettings() {
    startActivity(
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

private const val CALL_DURATION_TICK_INTERVAL_MILLIS = 250L
