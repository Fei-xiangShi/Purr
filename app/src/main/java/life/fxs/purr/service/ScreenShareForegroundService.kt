package life.fxs.purr.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import life.fxs.purr.R
import life.fxs.purr.core.common.NetworkAvailability
import life.fxs.purr.core.media.screenshare.ScreenCapturePermission
import life.fxs.purr.core.media.screenshare.ScreenShareQuality
import life.fxs.purr.core.media.screenshare.ScreenShareDiagnosticsStore
import life.fxs.purr.core.media.screenshare.ScreenShareQualitySample
import life.fxs.purr.core.media.screenshare.ScreenShareFailureReporter
import life.fxs.purr.core.media.screenshare.ScreenShareFailureCode
import life.fxs.purr.core.media.screenshare.ScreenShareFailureException
import life.fxs.purr.core.media.screenshare.ScreenSharePublishCredentialRefresher
import life.fxs.purr.core.media.screenshare.ScreenSharePublishCredentialsRejectedException
import life.fxs.purr.core.media.screenshare.ScreenSharePublishRequest
import life.fxs.purr.core.media.screenshare.ScreenSharePublisherStateStore
import life.fxs.purr.core.media.screenshare.ScreenSharePublisherStatus
import life.fxs.purr.core.media.screenshare.requestOrNull
import life.fxs.purr.core.screenpublisher.RootEncoderWhipScreenPublisher

@AndroidEntryPoint
class ScreenShareForegroundService : Service() {
    @Inject
    lateinit var stateStore: ScreenSharePublisherStateStore
    @Inject lateinit var diagnostics: ScreenShareDiagnosticsStore
    @Inject lateinit var failures: ScreenShareFailureReporter
    @Inject lateinit var credentialRefresher: ScreenSharePublishCredentialRefresher
    @Inject lateinit var networkAvailability: NetworkAvailability
    private var networkMonitor: Job? = null
    private var diagnosticsEpoch = 0L

    private var publisher: RootEncoderWhipScreenPublisher? = null
    private var activeRequest: ScreenSharePublishRequest? = null
    private var explicitStop = false
    private var terminalFailure = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val expectedCallId = intent.getStringExtra(EXTRA_CALL_ID)
                val expectedShareId = intent.getStringExtra(EXTRA_SHARE_ID)
                if (activeRequest == null || (activeRequest?.callId == expectedCallId &&
                        (expectedShareId == null || activeRequest?.shareId == expectedShareId))
                ) stopPublishing(explicit = true)
            }
            ACTION_START -> startPublishing(intent)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startPublishing(intent: Intent) {
        val request = intent.toPublishRequest()
        if (request != null && (stateStore.status.value !is ScreenSharePublisherStatus.Connecting ||
                stateStore.status.value.requestOrNull() != request)
        ) {
            if (activeRequest == null) stopSelf()
            return
        }
        if (request != null && activeRequest == request && publisher != null) return
        val permissionData = intent.permissionData()
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        if (request == null || permissionData == null || resultCode != Activity.RESULT_OK) {
            fail(request, "屏幕录制授权已失效", ScreenShareFailureCode.PermissionEnded)
            return
        }
        if (System.currentTimeMillis() >= request.expiresAtEpochMillis) {
            fail(request, "投屏凭证已过期，请重新发起", ScreenShareFailureCode.CredentialsExpired)
            return
        }

        // Android 14 requires the mediaProjection foreground service to be promoted before
        // exchanging the one-shot permission token for a MediaProjection instance.
        try {
            startProjectionForeground(request)
        } catch (error: RuntimeException) {
            fail(request, "无法启动屏幕录制前台服务", ScreenShareFailureCode.ServiceStart)
            return
        }

        val projection = try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            manager.getMediaProjection(resultCode, permissionData)
                ?: error("MediaProjection unavailable")
        } catch (error: SecurityException) {
            fail(request, "屏幕录制授权已失效或已被使用", ScreenShareFailureCode.PermissionEnded)
            return
        } catch (error: RuntimeException) {
            fail(request, "无法获取屏幕录制权限", ScreenShareFailureCode.ServiceStart)
            return
        }

        activeRequest = null
        stopPublisherSafely()
        activeRequest = request
        explicitStop = false
        terminalFailure = false
        stateStore.connecting(request)
        val epoch = diagnostics.beginPublishing(request.callId, request.shareId)
        diagnosticsEpoch = epoch
        try {
            publisher = RootEncoderWhipScreenPublisher(
                applicationContext,
                projection,
                request,
                object : RootEncoderWhipScreenPublisher.Listener {
                    override fun onCleanupFailed(request: ScreenSharePublishRequest) {
                        failures.report(request.callId, request.shareId, ScreenShareFailureCode.Cleanup)
                    }
                    override fun onQuality(request: ScreenSharePublishRequest, width: Int, height: Int,
                        fps: Double, bitrate: Long, targetBitrate: Int, queued: Int, capacity: Int,
                        videoDrops: Long, audioDrops: Long, codec: String,
                    ) {
                        diagnostics.publish(epoch, ScreenShareQualitySample(
                            sampledAtMillis = android.os.SystemClock.elapsedRealtime(),
                            width = width, height = height,
                            framesPerSecond = fps.takeIf(Double::isFinite),
                            bitrateKbps = bitrate.takeIf { it >= 0 }?.div(1_000.0),
                            targetBitrateKbps = targetBitrate / 1_000.0,
                            queuedFrames = queued, queueCapacity = capacity,
                            droppedVideoFrames = videoDrops, droppedAudioFrames = audioDrops,
                            codec = codec,
                        ))
                    }
                    override fun onLive(request: ScreenSharePublishRequest) {
                        mainExecutor.execute {
                            if (activeRequest == request && !terminalFailure && !explicitStop) {
                                stateStore.live(request)
                                updateNotification(request, reconnecting = false)
                            }
                        }
                    }

                    override fun onReconnecting(request: ScreenSharePublishRequest, attempt: Int) {
                        mainExecutor.execute {
                            if (activeRequest == request && !terminalFailure && !explicitStop) {
                                stateStore.reconnecting(request, attempt)
                                updateNotification(request, reconnecting = true)
                            }
                        }
                    }

                    override fun onStopped(request: ScreenSharePublishRequest) {
                        mainExecutor.execute {
                            if (activeRequest != request) return@execute
                            if (!terminalFailure) stateStore.idle(request.callId, request.shareId)
                            stopSelf()
                        }
                    }

                    override fun onFailed(request: ScreenSharePublishRequest, message: String, code: ScreenShareFailureCode) {
                        mainExecutor.execute {
                            if (activeRequest != request) return@execute
                            terminalFailure = true
                            failures.report(request.callId, request.shareId, code)
                            stateStore.failed(request.callId, request.shareId, message)
                            stopSelf()
                        }
                    }
                },
                { current ->
                    // Runs on the publisher's recovery thread, never on the main thread.
                    try {
                        val credentials = runBlocking {
                            withTimeout(CREDENTIAL_REFRESH_TIMEOUT_MILLIS) {
                                credentialRefresher.refreshPublishing(current.callId, current.shareId)
                            }
                        }
                        RootEncoderWhipScreenPublisher.Credentials(
                            credentials.bearerToken,
                            credentials.expiresAtEpochMillis,
                        )
                    } catch (rejected: ScreenSharePublishCredentialsRejectedException) {
                        throw RootEncoderWhipScreenPublisher.CredentialsRejectedException(
                            rejected.message ?: "rejected",
                        )
                    }
                },
            )
            publisher?.start()
            networkMonitor = CoroutineScope(Dispatchers.Main.immediate).launch {
                networkAvailability.available.collectLatest {
                    delay(NETWORK_SETTLE_MILLIS)
                    publisher?.checkDefaultNetwork()
                }
            }
        } catch (error: Throwable) {
            if (publisher == null) runCatching { projection.stop() }
            fail(request, error.message ?: "设备无法启动屏幕和系统音频编码",
                (error as? ScreenShareFailureException)?.code ?: ScreenShareFailureCode.EncoderStart)
        }
    }

    private fun startProjectionForeground(request: ScreenSharePublishRequest) {
        createNotificationChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(request, reconnecting = false),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            },
        )
    }

    private fun buildNotification(request: ScreenSharePublishRequest, reconnecting: Boolean) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (reconnecting) "投屏重新连接中" else "Purr 正在共享屏幕")
            .setContentText(
                if (reconnecting) {
                    "网络不稳定，正在自动恢复投屏，语音通话保持连接"
                } else {
                    "屏幕画面与系统声音正在直播，语音通话保持连接"
                },
            )
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                0,
                "停止投屏",
                PendingIntent.getService(
                    this,
                    STOP_REQUEST_CODE,
                    stopIntent(this, request.callId, request.shareId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    private fun updateNotification(request: ScreenSharePublishRequest, reconnecting: Boolean) {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification(request, reconnecting))
        } catch (_: RuntimeException) {
            // The status text is best effort and must not affect the publisher.
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "屏幕共享",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "显示通话中的屏幕共享状态"
                setSound(null, null)
            },
        )
    }

    private fun stopPublishing(explicit: Boolean) {
        explicitStop = explicitStop || explicit
        activeRequest?.let(stateStore::stopping)
        stopPublisherSafely()
        activeRequest?.let { request ->
            if (!terminalFailure) stateStore.idle(request.callId, request.shareId)
        }
        activeRequest = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(request: ScreenSharePublishRequest?, message: String, code: ScreenShareFailureCode) {
        if (!terminalFailure) failures.report(request?.callId, request?.shareId, code)
        terminalFailure = true
        stateStore.failed(request?.callId, request?.shareId, message)
        stopPublisherSafely()
        activeRequest = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val request = activeRequest
        if (publisher != null && !explicitStop && !terminalFailure) {
            terminalFailure = true
            failures.report(request?.callId, request?.shareId, ScreenShareFailureCode.ServiceStart)
            stateStore.failed(request?.callId, request?.shareId, "投屏服务被系统终止")
        }
        stopPublisherSafely()
        activeRequest = null
        super.onDestroy()
    }

    private fun stopPublisherSafely() {
        networkMonitor?.cancel()
        networkMonitor = null
        diagnostics.stopPublishing(diagnosticsEpoch)
        val current = publisher
        publisher = null
        try {
            current?.stop()
        } catch (_: RuntimeException) {
            failures.report(activeRequest?.callId, activeRequest?.shareId, ScreenShareFailureCode.Cleanup)
            // A screen-publisher failure must never terminate the LiveKit call process.
        } catch (_: LinkageError) {
            failures.report(activeRequest?.callId, activeRequest?.shareId, ScreenShareFailureCode.Cleanup)
            // Third-party binary mismatches are contained to screen sharing.
        }
    }

    companion object {
        private const val NETWORK_SETTLE_MILLIS = 2_000L
        private const val CREDENTIAL_REFRESH_TIMEOUT_MILLIS = 15_000L
        private const val ACTION_START = "life.fxs.purr.action.START_SCREEN_SHARE"
        private const val ACTION_STOP = "life.fxs.purr.action.STOP_SCREEN_SHARE"
        private const val EXTRA_CALL_ID = "call_id"
        private const val EXTRA_SHARE_ID = "share_id"
        private const val EXTRA_WHIP_URL = "whip_url"
        private const val EXTRA_BEARER_TOKEN = "bearer_token"
        private const val EXTRA_QUALITY = "video_quality"
        private const val EXTRA_EXPIRES_AT = "expires_at"
        private const val EXTRA_RESULT_CODE = "projection_result_code"
        private const val EXTRA_PERMISSION_DATA = "projection_permission_data"
        private const val CHANNEL_ID = "purr_screen_share"
        private const val NOTIFICATION_ID = 2_403
        private const val STOP_REQUEST_CODE = 2_404

        fun startIntent(
            context: Context,
            request: ScreenSharePublishRequest,
            permission: ScreenCapturePermission,
        ): Intent = Intent(context, ScreenShareForegroundService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_CALL_ID, request.callId)
            .putExtra(EXTRA_SHARE_ID, request.shareId)
            .putExtra(EXTRA_WHIP_URL, request.whipUrl)
            .putExtra(EXTRA_BEARER_TOKEN, request.bearerToken)
            .putExtra(EXTRA_EXPIRES_AT, request.expiresAtEpochMillis)
            .putExtra(EXTRA_QUALITY, request.quality.name)
            .putExtra(EXTRA_RESULT_CODE, permission.resultCode)
            .putExtra(EXTRA_PERMISSION_DATA, permission.data)

        fun stopIntent(context: Context, callId: String, shareId: String? = null): Intent =
            Intent(context, ScreenShareForegroundService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_CALL_ID, callId)
                .putExtra(EXTRA_SHARE_ID, shareId)
    }

    private fun Intent.toPublishRequest(): ScreenSharePublishRequest? {
        val callId = getStringExtra(EXTRA_CALL_ID)?.takeIf(String::isNotBlank) ?: return null
        val shareId = getStringExtra(EXTRA_SHARE_ID)?.takeIf(String::isNotBlank) ?: return null
        val url = getStringExtra(EXTRA_WHIP_URL)?.takeIf(String::isNotBlank) ?: return null
        val token = getStringExtra(EXTRA_BEARER_TOKEN)?.takeIf(String::isNotBlank) ?: return null
        val expiresAt = getLongExtra(EXTRA_EXPIRES_AT, 0L).takeIf { it > 0L } ?: return null
        val qualityName = getStringExtra(EXTRA_QUALITY)
        val quality = ScreenShareQuality.entries.firstOrNull { it.name == qualityName }
            ?: ScreenShareQuality.FULL_HD60
        return ScreenSharePublishRequest(callId, shareId, url, token, expiresAt, quality)
    }

    @Suppress("DEPRECATION")
    private fun Intent.permissionData(): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(EXTRA_PERMISSION_DATA, Intent::class.java)
    } else {
        getParcelableExtra(EXTRA_PERMISSION_DATA)
    }
}
