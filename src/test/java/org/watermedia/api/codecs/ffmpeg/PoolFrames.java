package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;

import static org.watermedia.natives.ffmpeg.global.avutil.av_frame_clone;

/** Hands the frames of a pool over as one {@link FFDecoder} does, to the tests of the engine that shows them. */
public final class PoolFrames implements AutoCloseable {
    private final VkPool pool = new VkPool();

    /** Returns a reference to a frame of 8 bits, timed at 0 for 40 ms. */
    public VkFrame frame(final AVFrame frame, final PixelFormat format, final Colorimetry color) { return new VkFrame(av_frame_clone(frame), this.pool.of(frame), format, 8, color, 0L, 40L); }

    @Override
    public void close() { this.pool.close(); }
}
