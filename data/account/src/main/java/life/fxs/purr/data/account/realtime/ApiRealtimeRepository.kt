package life.fxs.purr.data.account.realtime

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlinx.serialization.json.Json
import life.fxs.purr.core.common.AppResult
import life.fxs.purr.core.common.ApplicationScope
import life.fxs.purr.core.common.NetworkAvailability
import life.fxs.purr.core.network.asAppError
import life.fxs.purr.core.network.api.PurrCallApi
import life.fxs.purr.core.network.model.ActiveCallDto
import life.fxs.purr.core.network.model.RealtimeEventDto
import life.fxs.purr.core.network.realtime.ScreenShareRealtimeInvalidation
import life.fxs.purr.core.network.realtime.ScreenShareRealtimeInvalidations
import life.fxs.purr.data.account.network.SessionTokenHolder
import life.fxs.purr.domain.account.model.IncomingCall
import life.fxs.purr.domain.account.model.ActiveCall
import life.fxs.purr.domain.account.model.RealtimeState
import life.fxs.purr.domain.account.repository.RealtimeRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

private const val SNAPSHOT_EVENT = "snapshot"
private const val PRESENCE_EVENT = "presence_changed"
private const val CALL_STARTED_EVENT = "call_started"
private const val CALL_ENDED_EVENT = "call_ended"
private const val SCREEN_SHARE_CHANGED_EVENT = "screen_share_changed"

@Singleton
class ApiRealtimeRepository @Inject constructor(
    @RealtimeClient private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val sessionTokenHolder: SessionTokenHolder,
    private val api: PurrCallApi,
    @RealtimeEndpoint private val realtimeUrl: String,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val screenShareInvalidations: ScreenShareRealtimeInvalidations =
        ScreenShareRealtimeInvalidations(),
    private val networkAvailability: NetworkAvailability = NetworkAvailability.None,
) : RealtimeRepository {
    /** Replaceable by tests to make reconnect jitter deterministic. */
    internal var random: Random = Random.Default
    private var networkJob: Job? = null
    private val scope = applicationScope
    private val state = MutableStateFlow(RealtimeState())
    private val running = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = running.asStateFlow()
    private var shouldRun = false
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectAttempt = 0
    private var lifecycleGeneration = 0L
    private var callStateRevision = 0L
    private var refreshSequence = 0L
    private val consumedIncomingCalls = ConsumedIncomingCallRegistry()
    private val declinedInvitations = ConsumedIncomingCallRegistry()
    private val endedCalls = ConsumedIncomingCallRegistry()
    private val activeCallRefreshMutex = Mutex()

    override fun observeState(): Flow<RealtimeState> = state.asStateFlow()

    @Synchronized
    override fun start() {
        if (shouldRun) return
        shouldRun = true
        running.value = true
        lifecycleGeneration++
        networkJob?.cancel()
        networkJob = scope.launch {
            networkAvailability.available.collect { reconnectNow() }
        }
        openSocket()
    }

    @Synchronized
    override fun stop() {
        shouldRun = false
        running.value = false
        lifecycleGeneration++
        networkJob?.cancel()
        networkJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        socket?.close(NORMAL_CLOSURE_STATUS, "client stopped")
        socket = null
        reconnectAttempt = 0
        consumedIncomingCalls.clear()
        declinedInvitations.clear()
        endedCalls.clear()
        state.value = RealtimeState()
    }

    override suspend fun refreshActiveCall(): AppResult<Unit> = activeCallRefreshMutex.withLock { appResult {
        val requestIdentity = synchronized(this@ApiRealtimeRepository) {
            if (shouldRun) Triple(lifecycleGeneration, callStateRevision, ++refreshSequence) else null
        } ?: return@appResult
        val activeCall = api.getActiveCall().activeCall
        synchronized(this@ApiRealtimeRepository) {
            if (!shouldRun || requestIdentity != Triple(lifecycleGeneration, callStateRevision, refreshSequence)) {
                return@synchronized
            }
            val currentActiveCall = activeCall?.takeUnless { isSuppressed(it.callId, it.callState) }
            if (currentActiveCall?.callState == "active") consumedIncomingCalls.markConsumed(currentActiveCall.callId)
            val candidate = currentActiveCall.toIncomingCallOrNull(consumedIncomingCalls::contains)
            state.update { current -> current.copy(
                incomingCallCandidate = candidate,
                activeCall = currentActiveCall
                    ?.let { ActiveCall(it.callId, it.pairId, it.isIncoming) },
            ) }
        }
    } }

    override suspend fun declineIncomingCall(callId: String): AppResult<Unit> = appResult {
        val generation = synchronized(this@ApiRealtimeRepository) { lifecycleGeneration }
        api.endCall(callId)
        synchronized(this@ApiRealtimeRepository) {
            if (generation != lifecycleGeneration) return@synchronized
            callStateRevision++
            consumedIncomingCalls.markConsumed(callId)
            declinedInvitations.markConsumed(callId)
            state.update { current -> current.copy(
                incomingCallCandidate = current.incomingCallCandidate?.takeUnless { it.callId == callId },
                activeCall = current.activeCall?.takeUnless { it.callId == callId },
            ) }
        }
    }

    @Synchronized
    override fun consumeIncomingCall(callId: String) {
        callStateRevision++
        consumedIncomingCalls.markConsumed(callId)
        state.update { current ->
            if (current.incomingCallCandidate?.callId == callId) {
                current.copy(incomingCallCandidate = null)
            } else {
                current
            }
        }
    }

    /** Drops a possibly stale socket and reconnects immediately with a fresh backoff. */
    @Synchronized
    internal fun reconnectNow() {
        if (!shouldRun) return
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
        heartbeatJob?.cancel()
        heartbeatJob = null
        val stale = socket
        socket = null
        stale?.cancel()
        if (stale != null) {
            state.update { it.copy(isConnected = false, partnerOnline = null) }
        }
        openSocket()
    }

    @Synchronized
    private fun openSocket() {
        if (!shouldRun || socket != null) return
        val accessToken = sessionTokenHolder.accessToken()
        if (accessToken.isNullOrBlank()) {
            scheduleReconnect()
            return
        }
        val request = Request.Builder()
            .url(realtimeUrl)
            .header("Authorization", "Bearer $accessToken")
            .build()
        socket = okHttpClient.newWebSocket(request, Listener())
    }

    @Synchronized
    private fun handleOpen(webSocket: WebSocket) {
        if (!shouldRun) {
            webSocket.close(NORMAL_CLOSURE_STATUS, "connection no longer needed")
            return
        }
        if (socket !== webSocket) {
            webSocket.close(NORMAL_CLOSURE_STATUS, "stale connection")
            return
        }
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = null
        state.update { it.copy(isConnected = true) }
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MILLIS)
                webSocket.send(HEARTBEAT_MESSAGE)
            }
        }
    }

    @Synchronized
    private fun handleMessage(webSocket: WebSocket, text: String) {
        if (socket !== webSocket) return
        val event = runCatching { json.decodeFromString<RealtimeEventDto>(text) }.getOrNull() ?: return
        if (event.type in setOf(SNAPSHOT_EVENT, CALL_STARTED_EVENT, CALL_ENDED_EVENT)) {
            callStateRevision++
        }
        if (event.type == CALL_ENDED_EVENT) {
            event.callId?.let(consumedIncomingCalls::markConsumed)
            event.callId?.let(endedCalls::markConsumed)
        }
        if (event.type == SNAPSHOT_EVENT && event.callState == "active") {
            event.callId?.let(consumedIncomingCalls::markConsumed)
        }
        if (event.type == SCREEN_SHARE_CHANGED_EVENT) {
            event.callId?.let { callId ->
                screenShareInvalidations.publish(
                    ScreenShareRealtimeInvalidation(
                        callId = callId,
                        shareId = event.screenShareId,
                        status = event.screenShareStatus,
                        source = event.screenShareSource,
                        ownerUserId = event.screenShareOwnerUserId,
                    ),
                )
            }
        }
        state.update { current ->
            current.applyRealtimeEvent(
                event = event,
                currentUserId = sessionTokenHolder.userId(),
                isConsumed = consumedIncomingCalls::contains,
                isEnded = { isSuppressed(it, event.callState) },
            )
        }
    }

    private fun isSuppressed(callId: String, callState: String?): Boolean =
        endedCalls.contains(callId) || (callState != "active" && declinedInvitations.contains(callId))

    @Synchronized
    private fun handleClosed(webSocket: WebSocket) {
        if (socket !== webSocket) return
        socket = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        state.update { it.copy(isConnected = false, partnerOnline = null) }
        scheduleReconnect()
    }

    @Synchronized
    private fun scheduleReconnect() {
        if (!shouldRun || reconnectJob?.isActive == true) return
        val delayMillis = reconnectDelayMillis(reconnectAttempt, random)
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(delayMillis)
            synchronized(this@ApiRealtimeRepository) {
                reconnectJob = null
                openSocket()
            }
        }
    }

    private suspend fun appResult(block: suspend () -> Unit): AppResult<Unit> = try {
        block()
        AppResult.Success(Unit)
    } catch (throwable: Throwable) {
        if (throwable is CancellationException) throw throwable
        AppResult.Failure(throwable.asAppError())
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = handleOpen(webSocket)

        override fun onMessage(webSocket: WebSocket, text: String) = handleMessage(webSocket, text)

        // OkHttp reports onClosed only after this side closes too. Without answering the server's
        // close frame (deploy, shutdown) the dead socket stays "connected" until a ping times out.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE_STATUS, null)
            handleClosed(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = handleClosed(webSocket)

        override fun onFailure(webSocket: WebSocket, throwable: Throwable, response: Response?) = handleClosed(webSocket)
    }

    private companion object {
        const val NORMAL_CLOSURE_STATUS = 1000
        const val HEARTBEAT_MESSAGE = "heartbeat"
        const val HEARTBEAT_INTERVAL_MILLIS = 15_000L
    }
}

internal fun reconnectDelayMillis(attempt: Int, random: Random): Long {
    val base = minOf(
        RECONNECT_MAX_DELAY_MILLIS,
        RECONNECT_INITIAL_DELAY_MILLIS * (1L shl minOf(attempt, RECONNECT_MAX_SHIFT)),
    )
    return (base * random.nextDouble(1.0 - RECONNECT_JITTER, 1.0 + RECONNECT_JITTER)).toLong()
}

private const val RECONNECT_INITIAL_DELAY_MILLIS = 1_000L
private const val RECONNECT_MAX_DELAY_MILLIS = 30_000L
private const val RECONNECT_MAX_SHIFT = 5
private const val RECONNECT_JITTER = 0.2

internal fun RealtimeState.applyRealtimeEvent(
    event: RealtimeEventDto,
    currentUserId: String?,
    isConsumed: (String) -> Boolean = { false },
    isEnded: (String) -> Boolean = { false },
): RealtimeState = when (event.type) {
    SNAPSHOT_EVENT -> copy(
        activeCall = event.toActiveCallOrNull(currentUserId)?.takeUnless { isEnded(it.callId) },
        partnerOnline = event.partnerOnline,
        incomingCallCandidate = event.toIncomingCallOrNull(currentUserId)
            ?.takeUnless { isConsumed(it.callId) },
    )
    PRESENCE_EVENT -> copy(partnerOnline = event.partnerOnline)
    CALL_STARTED_EVENT -> event.toActiveCallOrNull(currentUserId)
        ?.takeUnless { isEnded(it.callId) }
        ?.let { started ->
            copy(
                activeCall = started,
                incomingCallCandidate = event.toIncomingCallOrNull(currentUserId)
                    ?.takeUnless { isConsumed(it.callId) },
            )
        } ?: this
    CALL_ENDED_EVENT -> copy(
        incomingCallCandidate = incomingCallCandidate?.takeUnless { it.callId == event.callId },
        activeCall = activeCall?.takeUnless { it.callId == event.callId },
    )
    else -> this
}

private fun RealtimeEventDto.toActiveCallOrNull(currentUserId: String?): ActiveCall? {
    return ActiveCall(
        callId = callId ?: return null,
        pairId = pairId ?: return null,
        isIncoming = (callerUserId ?: return null) != (currentUserId ?: return null),
    )
}

internal fun RealtimeEventDto.toIncomingCallOrNull(currentUserId: String?): IncomingCall? {
    if (currentUserId == null || (callState != null && callState != "waiting")) return null
    val eventCallId = callId ?: return null
    val eventPairId = pairId ?: return null
    val eventCallerUserId = callerUserId ?: return null
    val eventStartedAt = startedAtEpochMillis ?: return null
    if (eventCallerUserId == currentUserId) return null
    return IncomingCall(eventCallId, eventPairId, eventCallerUserId, eventStartedAt)
}

internal fun ActiveCallDto?.toIncomingCallOrNull(
    isConsumed: (String) -> Boolean = { false },
): IncomingCall? {
    val activeCall = this?.takeIf { it.isIncoming && (it.callState == null || it.callState == "waiting") } ?: return null
    if (isConsumed(activeCall.callId)) return null
    return IncomingCall(
        callId = activeCall.callId,
        pairId = activeCall.pairId,
        callerUserId = activeCall.callerUserId,
        startedAtEpochMillis = activeCall.startedAtEpochMillis,
    )
}
