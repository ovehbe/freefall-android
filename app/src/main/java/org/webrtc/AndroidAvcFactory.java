package org.webrtc;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import java.util.Arrays;

/**
 * Prefer the stock encoder, then use Android's own software AVC codec on
 * devices where WebRTC's hardware filter excludes every AVC encoder.
 * This small adapter uses package-private types in the pinned WebRTC AAR.
 */
public final class AndroidAvcFactory implements VideoEncoderFactory {
    private final VideoEncoderFactory base;
    private final VideoCodecInfo[] supported;
    private String software;
    private Integer format;

    public AndroidAvcFactory(EglBase.Context context) {
        base = new DefaultVideoEncoderFactory(context, false, true);
        VideoCodecInfo[] original = base.getSupportedCodecs();
        if (Arrays.stream(original).noneMatch(c -> c.name.equalsIgnoreCase("H264"))) {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder() || !info.isSoftwareOnly() ||
                        !MediaCodecUtils.codecSupportsType(info, VideoCodecMimeType.H264)) continue;
                MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType("video/avc");
                format = MediaCodecUtils.selectColorFormat(MediaCodecUtils.ENCODER_COLOR_FORMATS, caps);
                if (format != null) {
                    software = info.getName();
                    break;
                }
            }
        }
        if (software == null) {
            supported = original;
        } else {
            supported = Arrays.copyOf(original, original.length + 1);
            supported[original.length] = H264Utils.DEFAULT_H264_BASELINE_PROFILE_CODEC;
        }
    }

    @Override public VideoCodecInfo[] getSupportedCodecs() { return supported.clone(); }

    @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
        if (software == null || !info.name.equalsIgnoreCase("H264")) return base.createEncoder(info);
        return new HardwareVideoEncoder(new MediaCodecWrapperFactoryImpl(), software,
                VideoCodecMimeType.H264, null, format, info.params, 10, 0, new BaseBitrateAdjuster(), null);
    }
}
