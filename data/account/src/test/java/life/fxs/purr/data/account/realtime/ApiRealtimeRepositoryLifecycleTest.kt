package life.fxs.purr.data.account.realtime

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import life.fxs.purr.core.network.api.PurrCallApi
import life.fxs.purr.core.network.model.ActiveCallDto
import life.fxs.purr.core.network.model.ActiveCallResponseDto
import life.fxs.purr.data.account.network.SessionTokenHolder
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import life.fxs.purr.core.common.NetworkAvailability
import org.junit.Test
import io.mockk.verify

@OptIn(ExperimentalCoroutinesApi::class)
class ApiRealtimeRepositoryLifecycleTest {
    @Test
    fun `successful decline clears resumable call before websocket confirmation`() = runTest {
        val api = mockk<PurrCallApi>(relaxed = true) {
            io.mockk.coEvery { getActiveCall() } returns ActiveCallResponseDto(activeCall = incomingCall())
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = mockk(relaxed = true),
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply { update("token", "refresh", "user-a") },
            api = api,
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = backgroundScope,
        )
        repository.start()
        repository.refreshActiveCall()
        assertThat(repository.observeState().first().activeCall).isNotNull()
        repository.declineIncomingCall("call-1")
        assertThat(repository.observeState().first().activeCall).isNull()
        repository.refreshActiveCall()
        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
        assertThat(repository.observeState().first().activeCall).isNull()
        io.mockk.coEvery { api.getActiveCall() } returns ActiveCallResponseDto(
            activeCall = incomingCall().copy(callState = "active"),
        )
        repository.refreshActiveCall()
        assertThat(repository.observeState().first().activeCall?.callId).isEqualTo("call-1")
        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
        repository.stop()
    }

    @Test
    fun `server initiated close is acknowledged and reconnects`() = runTest {
        val listener = slot<WebSocketListener>()
        val socket = mockk<WebSocket>(relaxed = true)
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), capture(listener)) } returns socket
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply {
                update(accessToken = "token", refreshToken = "refresh", userId = "user-a")
            },
            api = mockk(relaxed = true),
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = backgroundScope,
        )
        repository.start()
        listener.captured.onOpen(socket, mockk(relaxed = true))
        assertThat(repository.observeState().first().isConnected).isTrue()

        listener.captured.onClosing(socket, 1001, "server shutting down")

        verify(exactly = 1) { socket.close(1000, null) }
        assertThat(repository.observeState().first().isConnected).isFalse()
        testScheduler.advanceTimeBy(5_000L)
        runCurrent()
        verify(exactly = 2) { client.newWebSocket(any(), any()) }
        repository.stop()
    }

    @Test
    fun `isRunning follows start and stop`() = runTest {
        val webSocket = mockk<WebSocket>(relaxed = true)
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), any()) } returns webSocket
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply {
                update(accessToken = "token", refreshToken = "refresh", userId = "user-a")
            },
            api = mockk(relaxed = true),
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = this,
        )

        assertThat(repository.isRunning.value).isFalse()
        repository.start()
        assertThat(repository.isRunning.value).isTrue()
        repository.stop()
        assertThat(repository.isRunning.value).isFalse()
    }

    @Test
    fun `response from a previous authenticated lifecycle cannot restore a call`() = runTest {
        val response = CompletableDeferred<ActiveCallResponseDto>()
        val api = mockk<PurrCallApi> {
            io.mockk.coEvery { getActiveCall() } coAnswers { response.await() }
        }
        val webSocket = mockk<WebSocket>(relaxed = true)
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), any()) } returns webSocket
        }
        val tokenHolder = SessionTokenHolder().apply {
            update(accessToken = "token", refreshToken = "refresh", userId = "user-a")
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = tokenHolder,
            api = api,
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = this,
        )

        repository.start()
        val staleRefresh = async { repository.refreshActiveCall() }
        runCurrent()
        repository.stop()
        repository.start()
        response.complete(ActiveCallResponseDto(activeCall = incomingCall()))
        staleRefresh.await()

        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
    }

    @Test
    fun `slow poll and stale snapshot cannot revive an ended incoming call`() = runTest {
        val response = CompletableDeferred<ActiveCallResponseDto>()
        val api = mockk<PurrCallApi> {
            io.mockk.coEvery { getActiveCall() } coAnswers { response.await() }
        }
        val listener = slot<WebSocketListener>()
        val socket = mockk<WebSocket>(relaxed = true)
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), capture(listener)) } returns socket
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply {
                update("token", "refresh", "user-a")
            },
            api = api,
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = backgroundScope,
        )
        repository.start()
        val snapshot = """{"type":"snapshot","callId":"call-1","pairId":"pair-1","callerUserId":"user-b","startedAtEpochMillis":1}"""
        listener.captured.onMessage(socket, snapshot)
        assertThat(repository.observeState().first().incomingCallCandidate?.callId).isEqualTo("call-1")
        val refresh = async { repository.refreshActiveCall() }
        runCurrent()
        listener.captured.onMessage(socket, """{"type":"call_ended","callId":"call-1"}""")
        response.complete(ActiveCallResponseDto(incomingCall()))
        refresh.await()
        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
        listener.captured.onMessage(socket, snapshot)
        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
        assertThat(repository.observeState().first().activeCall).isNull()
        // Prompt consumption and server-ended tombstones have separate lifetimes.
        // Evict the consumed prompt without evicting the authoritative ended ID.
        repeat(128) { repository.consumeIncomingCall("other-$it") }
        repository.refreshActiveCall()
        assertThat(repository.observeState().first().incomingCallCandidate).isNull()
        assertThat(repository.observeState().first().activeCall).isNull()
        repository.stop()
    }

    @Test
    fun `slow empty poll cannot remove a newer incoming call event`() = runTest {
        val response = CompletableDeferred<ActiveCallResponseDto>()
        val api = mockk<PurrCallApi> {
            io.mockk.coEvery { getActiveCall() } coAnswers { response.await() }
        }
        val listener = slot<WebSocketListener>()
        val socket = mockk<WebSocket>(relaxed = true)
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), capture(listener)) } returns socket
        }
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply { update("token", "refresh", "user-a") },
            api = api,
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = backgroundScope,
        )
        repository.start()
        val refresh = async { repository.refreshActiveCall() }
        runCurrent()
        listener.captured.onMessage(socket,
            """{"type":"call_started","callId":"call-1","pairId":"pair-1","callerUserId":"user-b","startedAtEpochMillis":1}""",
        )
        response.complete(ActiveCallResponseDto(null))
        refresh.await()
        assertThat(repository.observeState().first().incomingCallCandidate?.callId).isEqualTo("call-1")
        repository.stop()
    }

    @Test
    fun `network availability reconnects immediately and stop ends the subscription`() = runTest {
        val sockets = mutableListOf<WebSocket>()
        val client = mockk<OkHttpClient> {
            every { newWebSocket(any(), any()) } answers {
                mockk<WebSocket>(relaxed = true).also(sockets::add)
            }
        }
        val signals = MutableSharedFlow<Unit>()
        val repository = ApiRealtimeRepository(
            okHttpClient = client,
            json = Json,
            sessionTokenHolder = SessionTokenHolder().apply { update("token", "refresh", "user-a") },
            api = mockk(relaxed = true),
            realtimeUrl = "wss://example.invalid/realtime",
            applicationScope = backgroundScope,
            networkAvailability = object : NetworkAvailability {
                override val available: Flow<Unit> = signals
            },
        )
        repository.start()
        runCurrent()
        assertThat(sockets).hasSize(1)

        signals.emit(Unit)
        runCurrent()
        assertThat(sockets).hasSize(2)
        verify(exactly = 1) { sockets[0].cancel() }

        repository.stop()
        runCurrent()
        assertThat(signals.subscriptionCount.value).isEqualTo(0)
        signals.emit(Unit)
        runCurrent()
        assertThat(sockets).hasSize(2)
    }

    @Test
    fun `reconnect delay applies bounded jitter to exponential backoff`() {
        val low = reconnectDelayMillis(2, kotlin.random.Random(1))
        assertThat(low).isAtLeast(3_200L)
        assertThat(low).isAtMost(4_800L)
        repeat(50) { attempt ->
            val delay = reconnectDelayMillis(attempt, kotlin.random.Random(attempt))
            assertThat(delay).isAtLeast(800L)
            assertThat(delay).isAtMost(36_000L)
        }
        val capped = reconnectDelayMillis(20, kotlin.random.Random(3))
        assertThat(capped).isAtLeast(24_000L)
        assertThat(capped).isAtMost(36_000L)
    }

    private fun incomingCall() = ActiveCallDto(
        callId = "call-1",
        pairId = "pair-1",
        callerUserId = "user-b",
        isIncoming = true,
        startedAtEpochMillis = 1L,
    )
}
