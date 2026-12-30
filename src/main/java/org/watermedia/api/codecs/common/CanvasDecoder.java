package org.watermedia.api.codecs.common;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Base of the house-made picture decoders: each composes its pictures on one reused canvas and reports what changed, so
 * a copy that already holds a recent picture is brought up to date without writing it whole.
 */
public abstract class CanvasDecoder extends Decoder {
    private static final int HISTORY = 16;
    private static final int MAX_CHANGES = 4;
    private static final int WHOLE = -1;            // THE PICTURE CHANGED EVERYWHERE, OR ITS DECODER DID NOT SAY WHERE
    private static final int UNREPORTED = -2;       // compose() IS RUNNING AND REPORTED NOTHING YET
    private static final int ROW_COST_BYTES = 512;  // ONE ROW COPY COSTS ABOUT AS MUCH AS 512 MORE BYTES OF A CONTIGUOUS COPY (MEASURED)

    // PICTURE serial (1 = THE FIRST) KEEPS ITS CHANGED RECTANGLES (x, y, w, h) AT changes[serial % HISTORY]
    private final int[][] changes = new int[HISTORY][4 * MAX_CHANGES];
    private final int[] changeCount = new int[HISTORY];
    private long serial;
    private boolean torn; // THE CANVAS CHANGED WITHOUT A PICTURE COMING OUT
    private ByteBuffer canvas; // LATEST PICTURE, OWNED BY THE DECODER
    private long timeMs = Frame.NO_TIME;
    private long durationMs;

    protected CanvasDecoder(final MediaInfo.Track track) { super(track); }

    // PUBLIC API
    @Override
    public final IFrame frame() throws IOException {
        if (!this.advance()) return null;
        final ByteBuffer pixels = ByteBuffer.allocateDirect(this.canvas.remaining()).order(this.canvas.order());
        pixels.put(this.canvas.duplicate()).flip();
        return this.frame(pixels);
    }

    // INTERNAL API
    /** Returns whether another packet lets it decode ahead before the next {@link #advance()}. */
    public boolean wants() { return false; }

    /** Composes the next picture on the canvas; false when it needs another packet. */
    public final boolean advance() throws IOException {
        // A DECODER THAT STAYS SILENT CHANGED ALL OF IT
        final int slot = (int) ((this.serial + 1) % HISTORY);
        this.changeCount[slot] = UNREPORTED;
        final ByteBuffer next = this.compose();
        // WHAT IT REPORTED WITHOUT GIVING A PICTURE BELONGS TO THE NEXT ONE
        if (next == null) {
            this.torn |= this.changeCount[slot] != UNREPORTED;
            return false;
        }
        if (this.torn) this.changeCount[slot] = WHOLE;
        this.torn = false;
        if (this.changeCount[slot] == UNREPORTED) this.changeCount[slot] = WHOLE;
        this.canvas = next;
        this.serial++;
        return true;
    }

    /** Returns the number of the latest picture, to pass to {@link #copy} with a buffer that holds it. */
    public final long serial() { return this.serial; }

    /** Returns when the latest picture shows. */
    public final long timeMs() { return this.timeMs; }

    /** Returns how long the latest picture shows. */
    public final long durationMs() { return this.durationMs; }

    /** Returns the latest picture over pixels that hold it. */
    public final Frame frame(final ByteBuffer pixels) {
        final PixelFormat format = this.track.format() == null ? PixelFormat.BGRA : this.track.format();
        return new Frame(pixels, this.track.width(), this.track.height(), format, 8,
                format == PixelFormat.GRAY ? Colorimetry.guess(format, this.track.width(), this.track.height()) : Colorimetry.SRGB, this.timeMs, this.durationMs);
    }

    /** Returns the latest picture on the canvas itself, valid until the next {@link #advance()} and never written by the caller. */
    public final Frame peek() { return this.frame(this.canvas.duplicate().order(this.canvas.order())); }

    /**
     * Writes the latest picture into {@code dst} from its position. When it still holds the picture numbered
     * {@code since}, only what changed after it is written; pass -1 when it holds anything else.
     */
    public final void copy(final ByteBuffer dst, final long since) {
        final ByteBuffer src = this.canvas;
        final int bpp = this.track.format() == PixelFormat.GRAY ? 1 : 4;
        final int width = this.track.width();
        final int bytes = src.remaining();
        final int to = dst.position();
        final int from = src.position();
        if (dst.remaining() < bytes)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CANVAS_SHORT) + "Failed to copy the picture due to a buffer smaller than it: " + dst.remaining() + " of " + bytes + " bytes");

        // AN UNKNOWN COPY OR ONE OLDER THAN THE HISTORY TAKES THE WHOLE PICTURE, AND SO DO CHANGES WHOSE ROW COPIES WOULD COST MORE
        boolean whole = since <= 0L || since > this.serial || this.serial - since >= HISTORY;
        long cost = 0L;
        for (long s = since + 1; !whole && s <= this.serial; s++) {
            final int count = this.changeCount[(int) (s % HISTORY)];
            final int[] rects = this.changes[(int) (s % HISTORY)];
            if (count < 0) whole = true;
            for (int r = 0; r < count; r++) cost += (long) rects[r * 4 + 3] * (ROW_COST_BYTES + (long) rects[r * 4 + 2] * bpp);
        }
        if (whole || cost >= bytes) {
            dst.put(to, src, from, bytes);
            return;
        }
        for (long s = since + 1; s <= this.serial; s++) {
            final int[] rects = this.changes[(int) (s % HISTORY)];
            for (int r = 0, count = this.changeCount[(int) (s % HISTORY)]; r < count; r++) {
                final int x = rects[r * 4], y = rects[r * 4 + 1], w = rects[r * 4 + 2], h = rects[r * 4 + 3];
                for (int row = y, o = (y * width + x) * bpp; row < y + h; row++, o += width * bpp) dst.put(to + o, src, from + o, w * bpp);
            }
        }
    }

    /** Lets go of the canvas; a decoder that overrides it calls this too. */
    @Override
    public void close() { this.canvas = null; }

    // PROTECTED HOOKS
    /** Composes the next picture into a reused direct buffer in the track's format, positioned at zero, or returns null when it needs a packet. */
    protected abstract ByteBuffer compose() throws IOException;

    /** States, from {@link #compose()}, when its picture shows and for how long. */
    protected final void shown(final long timeMs, final long durationMs) {
        this.timeMs = timeMs;
        this.durationMs = durationMs;
    }

    /**
     * Reports, from {@link #compose()}, a rectangle that differs from the previous picture, clipped here. A decoder that
     * reports none, or too many, changed the whole picture.
     */
    protected final void changed(final int x, final int y, final int w, final int h) {
        final int slot = (int) ((this.serial + 1) % HISTORY);
        if (this.changeCount[slot] == WHOLE) return;
        if (this.changeCount[slot] == UNREPORTED) this.changeCount[slot] = 0;
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = (int) Math.min(this.track.width(), (long) x + w);
        final int y1 = (int) Math.min(this.track.height(), (long) y + h);
        if (x1 <= x0 || y1 <= y0) return;
        final int count = this.changeCount[slot];
        if (count == MAX_CHANGES) {
            this.changeCount[slot] = WHOLE;
            return;
        }
        final int[] rects = this.changes[slot];
        rects[count * 4] = x0;
        rects[count * 4 + 1] = y0;
        rects[count * 4 + 2] = x1 - x0;
        rects[count * 4 + 3] = y1 - y0;
        this.changeCount[slot] = count + 1;
    }
}
