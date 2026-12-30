package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;

/**
 * A picture in RAM, tightly packed in its format.
 *
 * @param pixels     its planes one after another, from the buffer's position
 * @param width      width in pixels
 * @param height     height in pixels
 * @param format     pixel layout
 * @param bits       bits each sample spans: 8, 10, 12, 16, or 32 for float
 * @param color      how its values map to color
 * @param timeMs     when it shows, or {@link #NO_TIME}
 * @param durationMs how long it shows, 0 when unknown
 */
public record Frame(ByteBuffer pixels, int width, int height, PixelFormat format, int bits, Colorimetry color,
                    long timeMs, long durationMs) implements IFrame {
    /** Unknown time of a frame, a packet or a block of sound. */
    public static final long NO_TIME = Long.MIN_VALUE;

    public Frame {
        if (pixels == null || format == null || color == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FRAME_NULL) + "Failed to create the frame due to null pixels, format or color");
        if (width <= 0 || height <= 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FRAME_DIMENSIONS) + "Failed to create the frame due to invalid size: " + width + "x" + height);
        if (bits != 8 && bits != 10 && bits != 12 && bits != 16 && bits != 32) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FRAME_BITS) + "Failed to create the frame due to unsupported bits per sample: " + bits);
        if (pixels.remaining() < format.frameBytes(width, height, bits))
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FRAME_SHORT) + "Failed to create the frame due to missing pixels: " + pixels.remaining() + " bytes, " + width + "x" + height + " " + format + " needs " + format.frameBytes(width, height, bits));
        durationMs = Math.max(0L, durationMs);
    }

    // PUBLIC API
    /** Creates an 8-bit sRGB picture without time: the muxer stamps it. */
    public static Frame of(final ByteBuffer pixels, final int width, final int height, final PixelFormat format) {
        return new Frame(pixels, width, height, format, 8, Colorimetry.SRGB, NO_TIME, 0L);
    }

    /** Returns this same frame. */
    @Override
    public Frame download() { return this; }
}
