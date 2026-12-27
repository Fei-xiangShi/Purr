package life.fxs.purr.core.media.screenshare

import com.google.common.truth.Truth.assertThat
import livekit.org.webrtc.VideoCodecInfo
import livekit.org.webrtc.VideoDecoder
import livekit.org.webrtc.VideoDecoderFactory
import org.junit.Test

class ScreenShareDecoderFactoryTest {
    @Test
    fun `OBS allows AVC and retains HEVC preference`() {
        val avc = codec("H264")
        val hevc = codec("H265")
        val delegate = FakeDecoderFactory(avc, codec("VP8"), hevc)
        val factory = ScreenShareDecoderFactory(delegate)
        assertThat(factory.supportedCodecs.toList()).containsExactly(hevc, avc).inOrder()
        factory.createDecoder(avc)
        assertThat(delegate.requests).containsExactly(avc)
    }

    @Test
    fun `offer advertises only HEVC and preserves codec parameters`() {
        val hevc = VideoCodecInfo("H265", mapOf("profile-id" to "1"), emptyList())
        val factory = ScreenShareDecoderFactory(FakeDecoderFactory(codec("VP8"), hevc))
        assertThat(factory.supportedCodecs.toList()).containsExactly(hevc)
        assertThat(factory.supportedCodecs.single().params).containsEntry("profile-id", "1")
    }

    @Test
    fun `AVC only device can watch compatible mobile and desktop streams`() {
        val delegate = FakeDecoderFactory(codec("H264"))
        val factory = ScreenShareDecoderFactory(delegate)
        assertThat(factory.supportedCodecs.single().name).isEqualTo("H264")
        assertThat(factory.createDecoder(codec("H265"))).isNull()
        assertThat(factory.createDecoder(codec("H264"))).isNull()
        assertThat(delegate.requests.single().name).isEqualTo("H264")
    }

    @Test
    fun `unexpected codec is rejected before reaching the decoder`() {
        val delegate = FakeDecoderFactory(codec("H265"), codec("H264"))
        val factory = ScreenShareDecoderFactory(delegate)
        assertThat(factory.createDecoder(codec("VP9"))).isNull()
        assertThat(factory.createDecoder(codec("VP8"))).isNull()
        assertThat(delegate.requests).isEmpty()
    }

    @Test
    fun `delegate failure does not switch the negotiated codec`() {
        val delegate = FakeDecoderFactory(codec("H265"))
        val factory = ScreenShareDecoderFactory(delegate)
        val requestedCodec = codec("H265")
        assertThat(factory.createDecoder(requestedCodec)).isNull()
        assertThat(delegate.requests).containsExactly(requestedCodec)
    }

    private class FakeDecoderFactory(vararg val codecs: VideoCodecInfo) : VideoDecoderFactory {
        val requests = mutableListOf<VideoCodecInfo>()
        override fun getSupportedCodecs(): Array<VideoCodecInfo> = arrayOf(*codecs)
        override fun createDecoder(codecInfo: VideoCodecInfo): VideoDecoder? {
            requests += codecInfo
            return null
        }
    }

    private fun codec(name: String) = VideoCodecInfo(name, emptyMap(), emptyList())
}
