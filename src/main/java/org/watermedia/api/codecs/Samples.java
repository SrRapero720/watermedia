package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.SampleType;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;

/**
 * One block of interleaved PCM. Channels follow FFmpeg's default order, except four, which are always front left, front
 * right, back left and back right.
 *
 * @param pcm        whole sample frames, from the buffer's position
 * @param type       sample type
 * @param channels   interleaved channels, 1 to 8
 * @param sampleRate sample frames per second, 4000 to 384000
 * @param timeMs     when it sounds, or {@link Frame#NO_TIME} to follow the previous block
 */
public record Samples(ByteBuffer pcm, SampleType type, int channels, int sampleRate, long timeMs) {
    public Samples {
        if (pcm == null || type == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SAMPLES_NULL) + "Failed to create the samples due to null PCM or type");
        if (channels < 1 || channels > 8) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SAMPLES_CHANNELS) + "Failed to create the samples due to channel count out of range [1,8]: " + channels);
        if (sampleRate < 4_000 || sampleRate > 384_000) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SAMPLES_RATE) + "Failed to create the samples due to sample rate out of range [4000,384000]: " + sampleRate);
        if (pcm.remaining() % (channels * type.bytes()) != 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SAMPLES_SPLIT) + "Failed to create the samples due to a split sample frame: " + pcm.remaining() + " bytes");
    }

    // PUBLIC API
    /** Creates a block without time, which follows the previous one. */
    public static Samples of(final ByteBuffer pcm, final SampleType type, final int channels, final int sampleRate) {
        return new Samples(pcm, type, channels, sampleRate, Frame.NO_TIME);
    }

    /** Returns how many samples each channel has. */
    public int count() { return this.pcm.remaining() / (this.channels * this.type.bytes()); }
}
