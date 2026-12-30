package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

import java.io.IOException;

/**
 * Turns pictures or sound into the packets of one track, converting what comes in another size or layout. Feed one, then
 * read packets until null, and feed null once at the end. It is used from one thread at a time.
 */
public abstract class Encoder extends Codec {
    protected final Encoding encoding;
    private long base;      // PRESENTATION TIME OF THE FIRST FRAME OF THE CURRENT UNTIMED RUN, IN MICROSECONDS
    private long run;       // UNTIMED FRAMES STAMPED SINCE base
    private long lastUs = Long.MIN_VALUE;

    protected Encoder(final MediaInfo.Track track, final Encoding encoding) {
        super(track);
        this.encoding = encoding == null ? Encoding.DEFAULT.repeat(0) : encoding.repeat() < 0 ? encoding.repeat(0) : encoding;
    }

    // PUBLIC API
    /** Feeds one picture, read during the call, or null to drain at the end. */
    public void frame(final IFrame frame) throws IOException {
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_ENCODER_NO_PICTURE) + "Failed to encode the picture, " + this.track.codec() + " is sound, call samples(Samples)");
    }

    /** Feeds one block of sound, read during the call, or null to drain at the end. */
    public void samples(final Samples samples) throws IOException {
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_ENCODER_NO_SOUND) + "Failed to encode the samples, " + this.track.codec() + " is a picture, call frame(IFrame)");
    }

    /** Returns the next packet, or null when it needs more input. */
    public abstract Packet packet() throws IOException;

    // INTERNAL API
    /**
     * Returns when a picture shows, in microseconds: its own time, or exactly one frame after the previous one when it has
     * none. Call it once per picture.
     */
    protected final long timeUs(final IFrame frame) {
        final double fps = rate(this.track.fps());
        final boolean timed = frame.timeMs() != Frame.NO_TIME;
        if (timed && frame.timeMs() < 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODER_NEGATIVE_TIME) + "Failed to encode the picture due to negative time: " + frame.timeMs() + "ms");
        final long us;
        if (!timed) {
            // COUNTED FROM THE START OF THE RUN, SO THE ROUNDING OF ONE FRAME NEVER ADDS UP
            if (this.run == 0 && this.lastUs != Long.MIN_VALUE) {
                this.base = this.lastUs;
                this.run = 1;
            }
            us = this.base + Math.round(this.run++ * 1_000_000.0 / fps);
        } else {
            us = Math.multiplyExact(frame.timeMs(), 1_000L);
        }
        if (us <= this.lastUs)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODER_TIME) + "Failed to encode the picture due to non-increasing time: " + us + "us after " + this.lastUs + "us");
        if (timed) this.run = 0;
        return this.lastUs = us;
    }

    // UTILITY
    /** Returns the exact rate behind a rounded one: 23.976, 29.97, 59.94 and the like are fractions of 1001. */
    protected static double rate(final float fps) {
        if (!(fps > 0f && fps < Float.POSITIVE_INFINITY)) return 30.0;
        final double ntsc = Math.round(fps * 1.001) * 1_000.0 / 1_001.0;
        return Math.abs(fps - Math.round(fps)) > 0.001 && Math.abs(fps - ntsc) < 0.005 ? ntsc : fps;
    }
}
