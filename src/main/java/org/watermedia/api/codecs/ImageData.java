package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.util.List;

/**
 * Every picture of a small source.
 *
 * @param frames     its frames in order, at least one, all of one size and layout
 * @param width      width in pixels
 * @param height     height in pixels
 * @param format     pixel layout
 * @param durationMs length of one pass, 0 for a still image
 * @param repeat     total plays, {@link #REPEAT_FOREVER} or the count, 1 for a still image
 */
public record ImageData(List<Frame> frames, int width, int height, PixelFormat format, long durationMs, int repeat) {
    /** Plays that never end. */
    public static final int REPEAT_FOREVER = 0;

    public ImageData {
        if (frames == null || frames.isEmpty()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_NO_FRAMES) + "Failed to create the image due to no frames");
        for (final Frame frame: frames) if (frame == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_NULL_FRAME) + "Failed to create the image due to a null frame");
        frames = List.copyOf(frames);
        for (final Frame frame: frames) if (frame.width() != width || frame.height() != height || frame.format() != format)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_MIXED) + "Failed to create the image due to a frame of another size or format: " + frame.width() + "x" + frame.height() + " " + frame.format());
        if (durationMs < 0 || repeat < REPEAT_FOREVER) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_TIMING) + "Failed to create the image due to negative duration or repeat");
    }

    /** Creates an image from its frames, taking the size, the layout and the duration from them. */
    public static ImageData of(final List<Frame> frames, final int repeat) {
        if (frames == null || frames.isEmpty()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_OF_EMPTY) + "Failed to create the image due to no frames");
        final Frame first = frames.get(0);
        long total = 0L;
        for (final Frame frame: frames) {
            if (frame == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGE_OF_NULL_FRAME) + "Failed to create the image due to a null frame");
            total += frame.durationMs();
        }
        return new ImageData(frames, first.width(), first.height(), first.format(), frames.size() > 1 ? total : 0L, repeat);
    }
}
