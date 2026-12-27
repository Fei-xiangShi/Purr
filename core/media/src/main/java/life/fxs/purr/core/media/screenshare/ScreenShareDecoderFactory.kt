package life.fxs.purr.core.media.screenshare

import livekit.org.webrtc.VideoCodecInfo
import livekit.org.webrtc.VideoDecoder
import livekit.org.webrtc.VideoDecoderFactory

internal class ScreenShareDecoderFactory(
    private val delegate: VideoDecoderFactory,
) : VideoDecoderFactory {
    private val codecs = delegate.supportedCodecs
        .filter { it.name.equals("H265", true) || it.name.equals("H264", true) }
        .sortedByDescending { it.name.equals("H265", true) }
        .toTypedArray()

    override fun getSupportedCodecs(): Array<VideoCodecInfo> = codecs.copyOf()

    override fun createDecoder(codecInfo: VideoCodecInfo): VideoDecoder? {
        if (codecs.none { it.name.equals(codecInfo.name, true) }) return null
        return delegate.createDecoder(codecInfo)
    }
}
