package life.fxs.purr.data.call.repository

import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import life.fxs.purr.core.common.AppResult
import life.fxs.purr.core.media.screenshare.ScreenSharePublisherController
import life.fxs.purr.core.media.screenshare.ScreenSharePublisherStatus
import life.fxs.purr.core.model.SelfProfile
import life.fxs.purr.core.network.api.PurrCallApi
import life.fxs.purr.core.network.model.CreateScreenShareRequestDto
import life.fxs.purr.core.network.model.ScreenShareDto
import life.fxs.purr.core.network.model.ScreenShareEnvelopeDto
import life.fxs.purr.core.network.model.ScreenShareMediaEndpointDto
import life.fxs.purr.core.network.model.ScreenSharePublishingDto
import life.fxs.purr.core.network.realtime.ScreenShareRealtimeInvalidation
import life.fxs.purr.core.network.realtime.ScreenShareRealtimeInvalidations
import life.fxs.purr.domain.account.model.AuthSession
import life.fxs.purr.domain.account.repository.AuthRepository
import life.fxs.purr.domain.call.model.ScreenShareSource
import life.fxs.purr.domain.call.model.ScreenShareStatus
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenShareRepositoryImplTest {
    private val api = mockk<PurrCallApi>()
    private val authRepository = mockk<AuthRepository>()
    private val invalidations = ScreenShareRealtimeInvalidations()
    private val publisherController = mockk<ScreenSharePublisherController>()
    private val publisherStatus = MutableStateFlow<ScreenSharePublisherStatus>(
        ScreenSharePublisherStatus.Idle,
    )

    init {
        every { authRepository.currentSession() } returns AuthSession(
            accessToken = "access",
            refreshToken = "refresh",
            self = SelfProfile(userId = "self", displayName = "Self"),
        )
        every { publisherController.status } returns publisherStatus
        every { publisherController.stop(any()) } just Runs
    }

    @Test
    fun `create maps mobile publishing credentials into domain session`() = runTest {
        coEvery {
            api.createScreenShare("call-1", CreateScreenShareRequestDto("mobile"))
        } returns ScreenShareEnvelopeDto(sampleDto())
        val repository = createRepository()

        val result = repository.create("call-1", ScreenShareSource.Mobile) as AppResult.Success

        assertThat(result.value.source).isEqualTo(ScreenShareSource.Mobile)
        assertThat(result.value.status).isEqualTo(ScreenShareStatus.Authorized)
        assertThat(result.value.publishing?.whip?.url).isEqualTo("https://media.test/whip")
        assertThat(result.value.publishing?.whip?.bearerToken).isEqualTo("publish-token")
        assertThat(result.value.watchUrl).isEqualTo("https://media.test/watch/share-1")
    }

    @Test
    fun `refresh preserves one-time publishing credentials for the same share`() = runTest {
        coEvery { api.createScreenShare(any(), any()) } returns
            ScreenShareEnvelopeDto(sampleDto())
        coEvery { api.getScreenShare("call-1") } returns ScreenShareEnvelopeDto(
            sampleDto(
                status = "live",
                publishing = null,
                playback = sampleEndpoint("https://media.test/whep", "play-token"),
            ),
        )
        val repository = createRepository()
        repository.create("call-1", ScreenShareSource.Mobile)

        val refreshed = repository.refresh("call-1") as AppResult.Success

        assertThat(refreshed.value?.publishing?.whip?.bearerToken).isEqualTo("publish-token")
        assertThat(refreshed.value?.playback?.url).isEqualTo("https://media.test/whep")
        assertThat(refreshed.value?.watchUrl).isEqualTo("https://media.test/watch/share-1")
    }

    @Test
    fun `late compensation cannot stop a newer share on the same call`() = runTest {
        coEvery { api.getScreenShare("call-1") } returns ScreenShareEnvelopeDto(
            sampleDto(status = "live").copy(shareId = "share-2"),
        )
        val repository = createRepository()
        repository.refresh("call-1")

        val result = repository.stop("call-1", "share-1") as AppResult.Success

        assertThat(result.value?.shareId).isEqualTo("share-2")
        io.mockk.verify(exactly = 0) { publisherController.stop(any()) }
        coVerify(exactly = 0) { api.stopScreenShare(any(), any()) }
    }

    @Test
    fun `leaving before share discovery never sends an unscoped stop`() = runTest {
        val repository = createRepository()
        repository.stop("call-1")
        coVerify(exactly = 0) { api.stopScreenShare(any(), any()) }
    }

    @Test
    fun `failed publisher cleanup retries transient outage with original share id`() = runTest {
        var attempts = 0
        coEvery { api.stopScreenShare("call-1", "share-1") } coAnswers {
            if (++attempts == 1) throw java.io.IOException("offline")
            ScreenShareEnvelopeDto(sampleDto(status = "stopped", publishing = null))
        }
        createRepository()
        publisherStatus.value = ScreenSharePublisherStatus.Failed("call-1", "share-1", "encoder failed")
        runCurrent()
        assertThat(attempts).isEqualTo(1)
        advanceTimeBy(10_000)
        runCurrent()
        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun `publisher failure automatically stops matching server share once`() = runTest {
        coEvery { api.getScreenShare("call-1") } returns ScreenShareEnvelopeDto(sampleDto())
        coEvery { api.stopScreenShare("call-1", "share-1") } returns ScreenShareEnvelopeDto(
            sampleDto(status = "stopped", publishing = null),
        )
        val repository = createRepository()
        val snapshots = mutableListOf<life.fxs.purr.domain.call.model.ScreenShareSnapshot>()
        backgroundScope.launch { repository.observe("call-1").collect { snapshots += it } }
        runCurrent()

        publisherStatus.value = ScreenSharePublisherStatus.Failed(
            callId = "call-1",
            shareId = "share-1",
            message = "encoder failed",
        )
        runCurrent()
        publisherStatus.value = ScreenSharePublisherStatus.Failed(
            callId = "call-1",
            shareId = "share-1",
            message = "encoder failed again",
        )
        runCurrent()

        coVerify(exactly = 1) { api.stopScreenShare("call-1", "share-1") }
        assertThat(snapshots.last().localState).isEqualTo(
            life.fxs.purr.domain.call.model.LocalScreenShareState.Failed("share-1", "encoder failed again"),
        )
    }

    @Test
    fun `reconnecting publisher neither deletes the share nor is stopped while server share is live`() = runTest {
        coEvery { api.getScreenShare("call-1") } returns ScreenShareEnvelopeDto(
            sampleDto(status = "live", publishing = null),
        )
        val repository = createRepository()
        val snapshots = mutableListOf<life.fxs.purr.domain.call.model.ScreenShareSnapshot>()
        val observation = backgroundScope.launch { repository.observe("call-1").collect { snapshots += it } }
        runCurrent()

        val request = life.fxs.purr.core.media.screenshare.ScreenSharePublishRequest(
            callId = "call-1",
            shareId = "share-1",
            whipUrl = "https://media.test/whip",
            bearerToken = "publish-token",
            expiresAtEpochMillis = 61_000L,
        )
        publisherStatus.value = ScreenSharePublisherStatus.Reconnecting(request, 2)
        runCurrent()

        assertThat(snapshots.last().localState)
            .isEqualTo(life.fxs.purr.domain.call.model.LocalScreenShareState.Reconnecting("share-1"))
        coVerify(exactly = 0) { api.stopScreenShare(any(), any()) }
        io.mockk.verify(exactly = 0) { publisherController.stop(any()) }
        observation.cancel()
    }

    @Test
    fun `publishing refresh returns new credentials and classifies rejection`() = runTest {
        coEvery { api.refreshScreenSharePublishing("call-1", "share-1") } returns ScreenSharePublishingDto(
            whip = sampleEndpoint("https://media.test/whip", "fresh-token"),
        )
        val repository = createRepository()
        val credentials = repository.refreshPublishing("call-1", "share-1")
        assertThat(credentials.bearerToken).isEqualTo("fresh-token")
        assertThat(credentials.expiresAtEpochMillis).isEqualTo(61_000L)

        coEvery { api.refreshScreenSharePublishing("call-1", "share-1") } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(
                409,
                "{\"message\":\"ended\"}".toResponseBody("application/json".toMediaType()),
            ),
        )
        val rejected = runCatching { repository.refreshPublishing("call-1", "share-1") }.exceptionOrNull()
        assertThat(rejected).isInstanceOf(
            life.fxs.purr.core.media.screenshare.ScreenSharePublishCredentialsRejectedException::class.java,
        )

        coEvery { api.refreshScreenSharePublishing("call-1", "share-1") } throws java.io.IOException("offline")
        val transient = runCatching { repository.refreshPublishing("call-1", "share-1") }.exceptionOrNull()
        assertThat(transient).isInstanceOf(java.io.IOException::class.java)
    }

    @Test
    fun `realtime invalidation triggers immediate server refresh`() = runTest {
        coEvery { api.getScreenShare("call-1") } returnsMany listOf(
            ScreenShareEnvelopeDto(null),
            ScreenShareEnvelopeDto(
                sampleDto(
                    status = "live",
                    publishing = null,
                    playback = sampleEndpoint("https://media.test/whep", "play-token"),
                ),
            ),
        )
        val repository = createRepository()
        val observation = backgroundScope.launch {
            repository.observe("call-1").collect()
        }
        runCurrent()

        invalidations.publish(
            ScreenShareRealtimeInvalidation(
                callId = "call-1",
                shareId = "share-1",
                status = "live",
                source = "mobile",
                ownerUserId = "partner",
            ),
        )
        runCurrent()

        coVerify(exactly = 2) { api.getScreenShare("call-1") }
        observation.cancel()
    }

    private fun kotlinx.coroutines.test.TestScope.createRepository() = ScreenShareRepositoryImpl(
        api = api,
        authRepository = authRepository,
        invalidations = invalidations,
        publisherController = publisherController,
        applicationScope = backgroundScope,
    )

    private fun sampleDto(
        status: String = "authorized",
        publishing: ScreenSharePublishingDto? = ScreenSharePublishingDto(
            whip = sampleEndpoint("https://media.test/whip", "publish-token"),
        ),
        playback: ScreenShareMediaEndpointDto? = null,
    ) = ScreenShareDto(
        shareId = "share-1",
        callId = "call-1",
        ownerUserId = "self",
        source = "mobile",
        status = status,
        mediaPath = "calls/call-1/share-1",
        createdAtEpochMillis = 1_000L,
        expiresAtEpochMillis = 61_000L,
        publishing = publishing,
        playback = playback,
        watchUrl = "https://media.test/watch/share-1",
    )

    private fun sampleEndpoint(url: String, token: String) = ScreenShareMediaEndpointDto(
        url = url,
        bearerToken = token,
        expiresAtEpochMillis = 61_000L,
    )
}
