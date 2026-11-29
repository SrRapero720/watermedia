package org.watermedia.api.codecs.common;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;

/** Canvas operations shared by the animated readers: clipped rectangle disposal and the packed BGRA hand-off. */
public final class Canvas {
    private Canvas() {}

    /** Fills the rectangle, clipped to the canvas, with one ARGB value. */
    public static void fill(final int[] canvas, final int stride, final int height, final int x, final int y,
                            final int w, final int h, final int argb) {
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(stride, x + w);
        final int y1 = Math.min(height, y + h);
        if (x1 <= x0 || y1 <= y0) return; // FULLY OFF-CANVAS FRAMES ARE LEGAL
        for (int row = y0; row < y1; row++) Arrays.fill(canvas, row * stride + x0, row * stride + x1, argb);
    }

    /** Copies the rectangle, clipped to the canvas, into a packed snapshot and returns it, grown when {@code saved} is too small. */
    public static int[] save(final int[] canvas, final int[] saved, final int stride, final int height, final int x, final int y,
                             final int w, final int h) {
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(stride, x + w);
        final int y1 = Math.min(height, y + h);
        if (x1 <= x0 || y1 <= y0) return saved;
        final int cw = x1 - x0;
        final int[] out = saved != null && saved.length >= cw * (y1 - y0) ? saved : new int[cw * (y1 - y0)];
        for (int row = y0, o = 0; row < y1; row++, o += cw) System.arraycopy(canvas, row * stride + x0, out, o, cw);
        return out;
    }

    /** Restores the rectangle, clipped to the canvas, from the packed snapshot {@link #save} took of the same rectangle. */
    public static void restore(final int[] canvas, final int[] saved, final int stride, final int height, final int x, final int y,
                               final int w, final int h) {
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(stride, x + w);
        final int y1 = Math.min(height, y + h);
        if (x1 <= x0 || y1 <= y0) return;
        final int cw = x1 - x0;
        for (int row = y0, o = 0; row < y1; row++, o += cw) System.arraycopy(saved, o, canvas, row * stride + x0, cw);
    }

    /** Hands the clipped rectangle of the ARGB canvas over as little-endian BGRA, keeping what the previous hand-off wrote elsewhere. */
    public static void write(final int[] canvas, final int width, final int height, final int x, final int y,
                             final int w, final int h, final IntBuffer ints, final ByteBuffer bytes) {
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(width, x + w);
        final int y1 = Math.min(height, y + h);
        if (x1 > x0 && y1 > y0) {
            // FULL ROWS ARE ONE CONTIGUOUS COPY, A NARROWER RECTANGLE COPIES ONLY ITS SPAN OF EACH ROW
            if (x0 == 0 && x1 == width) ints.put(y0 * width, canvas, y0 * width, (y1 - y0) * width);
            else for (int row = y0, o = y0 * width + x0; row < y1; row++, o += width) ints.put(o, canvas, o, x1 - x0);
        }
        // THE BUFFER IS ALWAYS HANDED OFF WHOLE, POSITIONED AT ZERO AND READY TO READ
        bytes.position(0).limit(width * height * 4);
    }
}
