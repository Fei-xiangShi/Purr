package life.fxs.purr.data.call.diagnostics

import com.google.common.truth.Truth.assertThat
import io.livekit.android.room.track.Track
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import life.fxs.purr.data.call.audio.WEBRTC_STATS_SAMPLE_INTERVAL_MILLIS
import livekit.org.webrtc.RTCStatsReport
import org.junit.Test

class TrackStatsTest {
    @Test
    fun missingCallbackDoesNotBlockNextSample() = runTest {
        val track = mockk<Track>()
        coEvery { track.getRTCStats() } coAnswers { awaitCancellation() }
        assertThat(track.readStats()).isNull()
        assertThat(testScheduler.currentTime).isEqualTo(WEBRTC_STATS_SAMPLE_INTERVAL_MILLIS)
        val report = mockk<RTCStatsReport>()
        coEvery { track.getRTCStats() } returns report
        assertThat(track.readStats()).isSameInstanceAs(report)
    }

    @Test
    fun disposedTrackIsUnavailableButCancellationPropagates() = runTest {
        val track = mockk<Track>()
        coEvery { track.getRTCStats() } throws IllegalStateException()
        assertThat(track.readStats()).isNull()
        coEvery { track.getRTCStats() } throws CancellationException("room closed")
        val failure = runCatching { track.readStats() }.exceptionOrNull()
        assertThat(failure).isInstanceOf(CancellationException::class.java)
        assertThat(failure).hasMessageThat().isEqualTo("room closed")
    }
}
