package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;

/**
 * ByteBuffer-backed, frame-by-frame image decoder.
 *
 * <p>An {@code ImageReader} is constructed by {@link CodecsAPI#reader(ByteBuffer)} once the
 * format has been identified from the leading magic bytes. The {@code ByteBuffer} passed to a
 * concrete subclass is positioned <strong>past the format header</strong>: the reader assumes
 * the format is correct and starts parsing the body directly. Headers are never re-validated.
 *
 * <p>The reader pulls from the underlying buffer only the bytes it needs to produce the next
 * frame. After {@link #next()} returns, the decoded frame is available as a direct
 * {@link ByteBuffer} laid out in {@link #pixelFormat()}; {@link ReaderFilter}s added through
 * {@link #addFilter(ReaderFilter)} transform it first, so {@link #frameWidth()} and
 * {@link #frameHeight()} carry the geometry of what {@code next()} actually returned.
 * The frame buffer is owned by the reader and reused across calls; a caller that needs to retain
 * a frame copies it out before the next {@code next()}, and never writes into it, because animated
 * readers only rewrite the rows the next frame changes. The source buffer is shared, not copied:
 * its contents must not change until the reader is closed.
 *
 * <p>A reader is used from one thread at a time. {@link #close()} is the only method safe to call
 * from another thread: it is idempotent, and {@link #hasNext()}, {@link #next()}, {@link #reset()}
 * and {@link #readAll()} then throw {@link IllegalStateException} while the descriptors stay readable.
 */
public abstract class ImageReader implements Closeable {
    /**
     * Aggregate ceiling on the pixel bytes {@link #readAll()} will retain across every frame of one
     * image, and the last line of defence against a container that declares far more animation than
     * it carries. Sized at roughly twice the largest legitimate sample measured (an ordinary
     * 32-frame animated GIF already decodes to 261 MiB), because a budget tight enough to be
     * interesting is also tight enough to reject real content.
     */
    public static final long MAX_DECODED_BYTES = 512L << 20;
    // CHANGED REGIONS OF THE LATEST FRAMES, SO copyTo() BRINGS AN OLDER COPY UP TO DATE WITHOUT COPYING THE WHOLE FRAME
    private static final int HISTORY = 16;
    private static final int MAX_CHANGES = 4;
    private static final int WHOLE = -1;            // THE FRAME CHANGED EVERYWHERE, OR ITS READER DID NOT SAY WHERE
    private static final int UNREPORTED = -2;       // decode() IS RUNNING AND REPORTED NOTHING YET
    private static final int ROW_COST_BYTES = 512;  // ONE ROW COPY COSTS ABOUT AS MUCH AS 512 MORE BYTES OF A CONTIGUOUS COPY (MEASURED)

    protected final ByteBuffer data;
    protected final PixelFormat requestedFormat;
    // THE METADATA EVERY READER FILLS; metadata() HANDS OUT FROZEN COPIES SO A CONSUMER NEVER SEES IT CHANGE
    protected final ImageMetadata metadata = new ImageMetadata();
    // ORDERED SO A POST-PROCESSOR CHAIN RUNS IN INSERTION ORDER (E.G. DOWNSCALE THEN RECOLOR)
    protected final List<ReaderFilter> filters = new ArrayList<>(2);
    protected long delayMs;
    // OUTPUT OF THE LATEST next() AFTER THE FILTER CHAIN; fresh MARKS A FILTER-ALLOCATED BUFFER THE CALLER MAY KEEP
    private ByteBuffer frame;
    private int frameWidth, frameHeight;
    private boolean fresh;
    private ByteBuffer converted; // REUSED OUTPUT OF THE FORMAT CONVERSION PASS
    // FRAME serial (1 = THE FIRST next()) KEEPS ITS CHANGED RECTANGLES (x, y, w, h) AT changes[serial % HISTORY]
    private long serial;
    private final int[][] changes = new int[HISTORY][4 * MAX_CHANGES];
    private final int[] changeCount = new int[HISTORY];
    private volatile boolean closed;

    protected ImageReader(final ByteBuffer data) { this(data, null); }

    protected ImageReader(final ByteBuffer data, final PixelFormat requestedFormat) {
        if (requestedFormat != null && requestedFormat != PixelFormat.BGRA && requestedFormat != PixelFormat.RGBA && requestedFormat != PixelFormat.GRAY)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_FORMAT) + "Failed to create the image reader due to unsupported output format, readers deliver BGRA, RGBA or GRAY: " + requestedFormat);
        this.data = data.slice();
        this.requestedFormat = requestedFormat;
    }

    // PUBLIC API
    /** Format short name (e.g. {@code "PNG"}, {@code "GIF"}). */
    public String name() {
        // FORMAT NAMES ARE UPPERCASE ("PNG", "WEBP") WHATEVER THE CLASS CASING IS
        final String simpleName = this.getClass().getSimpleName();
        final String format = simpleName.endsWith("Reader")
                ? simpleName.substring(0, simpleName.length() - "Reader".length())
                : simpleName;
        return format.toUpperCase(Locale.ROOT);
    }

    /** Image width in pixels. Available immediately after construction. */
    public abstract int width();
    /** Image height in pixels. Available immediately after construction. */
    public abstract int height();

    /** Width of the frame returned by the latest {@link #next()}, after filters; {@link #width()} before the first. */
    public int frameWidth() { return this.frame == null ? this.width() : this.frameWidth; }
    /** Height of the frame returned by the latest {@link #next()}, after filters; {@link #height()} before the first. */
    public int frameHeight() { return this.frame == null ? this.height() : this.frameHeight; }

    /**
     * Pixel layout of the single, tightly packed buffer returned by {@link #next()}: the layout
     * requested at construction ({@link PixelFormat#BGRA}, {@link PixelFormat#RGBA} or
     * {@link PixelFormat#GRAY}, converted by the reader when it is not its own), otherwise the
     * reader's own layout, which is BGRA for every built-in reader except a grayscale JPEG, which
     * stays GRAY.
     */
    public final PixelFormat pixelFormat() {
        return this.requestedFormat != null ? this.requestedFormat : this.decodedFormat();
    }

    /**
     * Pre-generated animation summary computed during construction. Animated formats walk the
     * container chunk structure (without decoding pixel data) to populate this; static formats
     * return {@link LegacyImageData.Scan#EMPTY}.
     */
    public abstract LegacyImageData.Scan scan();

    /** Total plays of an animation: {@link LegacyImageData#REPEAT_FOREVER} (0) to loop forever, otherwise the count; a static image reports 1. */
    public int repeat() { return this.scan().repeat(); }
    /** Total frame count; one for a static image. */
    public int frameCount() { return this.scan().frameCount(); }
    /** Total playback duration in milliseconds. Static images return {@code 0}. */
    public long duration() { return this.scan().duration(); }
    /** Per-frame delays in milliseconds, as a copy the caller owns. Static images return a single {@code 0}. */
    public long[] delays() { return this.scan().delays(); }
    /** Delay in milliseconds of the frame the latest {@link #next()} returned; {@code 0} before the first frame. */
    public long delay() { return this.delayMs; }

    /**
     * Average FPS when both duration and frame count are known. Animated image formats may be
     * variable-frame-rate, so callers that need exact timing must use {@link #delays()}.
     */
    public float averageFps() {
        final long duration = this.duration();
        final int frames = this.frameCount();
        return duration > 0L && frames > 1 ? (frames * 1_000f) / duration : 0f;
    }

    /** True when per-frame delays may differ; a single frame never does. */
    public boolean variableFrameRate() {
        return this.frameCount() > 1;
    }

    /** Normalized image metadata as a frozen snapshot, or {@link ImageMetadata#EMPTY} while nothing was read. */
    public final ImageMetadata metadata() {
        return this.metadata.empty() ? ImageMetadata.EMPTY : this.metadata.frozen();
    }

    /**
     * Appends a filter to the chain run on every frame produced by {@link #next()} and {@link #readAll()}.
     * @throws IllegalArgumentException when {@code filter} is null
     */
    public void addFilter(final ReaderFilter filter) {
        if (filter == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_NULL_FILTER) + "Failed to add the filter due to null filter");
        this.filters.add(filter);
    }

    /**
     * Decodes every available frame and returns a detached {@link LegacyImageData} instance.
     * Frames the reader would reuse are copied, frames a filter allocated are retained as they are,
     * and the resulting geometry is the last filter's output.
     * @throws IllegalStateException when the reader is closed
     */
    public LegacyImageData readAll() throws IOException {
        this.checkOpen();
        final List<ByteBuffer> frames = new ArrayList<>();
        final List<Long> frameDelays = new ArrayList<>();
        long retained = 0L;
        while (this.hasNext()) {
            final ByteBuffer decoded = this.next();
            // BACKSTOP AGAINST THE ANIMATION BOMB: FRAME COST IS FIXED AT CANVAS SIZE WHILE FRAME COUNT COMES FROM
            // THE CONTAINER. CHARGED BEFORE THE COPY, SO THE FRAME THAT BREAKS THE BUDGET IS NEVER RETAINED
            retained += decoded.remaining();
            if (retained > MAX_DECODED_BYTES)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_BUDGET) + "Failed to read all frames due to the decoded animation exceeding the budget: " + retained
                        + " bytes over " + frames.size() + " frames (max " + MAX_DECODED_BYTES + ")");
            // A REUSED READER FRAME IS COPIED OUT; A FILTER-ALLOCATED ONE IS KEPT AS IT IS
            frames.add(this.fresh ? decoded : ByteBuffer.allocateDirect(decoded.remaining()).order(decoded.order()).put(decoded.duplicate()).flip());
            frameDelays.add(this.delayMs);
        }
        if (frames.isEmpty()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_NO_FRAMES) + "Failed to read all frames due to no frames decoded by " + this.name());
        final long[] delayArray = new long[frameDelays.size()];
        for (int i = 0; i < delayArray.length; i++) delayArray[i] = frameDelays.get(i);
        return new LegacyImageData(frames.toArray(ByteBuffer[]::new), this.pixelFormat(), this.frameWidth(), this.frameHeight(),
                delayArray, this.repeat());
    }

    /**
     * Rewinds the reader back to the first frame without re-parsing or re-buffering the source.
     * <p>
     * Animated readers that support rewinding reposition their internal cursor at the first
     * frame and clear any inter-frame state (canvas, disposal, counters) so the next
     * {@link #next()} call decodes frame 0 again. Metadata accessors ({@link #scan()},
     * {@link #width()}, {@link #delays()}, ...) are unaffected.
     *
     * @return {@code true} when the reader was rewound, {@code false} when rewinding is not
     *         supported by this implementation
     * @throws IllegalStateException when the reader is closed
     */
    public final boolean reset() {
        this.checkOpen();
        if (!this.rewind()) return false;
        this.frame = null;
        this.delayMs = 0L;
        return true;
    }

    /**
     * Returns whether another decoded frame can be produced. Implementations may validate and
     * skip non-frame container records while answering this.
     * @throws IllegalStateException when the reader is closed
     */
    public final boolean hasNext() throws IOException {
        this.checkOpen();
        return this.hasMore();
    }

    /**
     * Decodes the next frame, converts it to {@link #pixelFormat()} when a layout was requested and
     * runs it through the filter chain.
     *
     * @return the frame buffer, positioned at zero, ready to read and read-only for the caller
     * @throws NoSuchElementException when no frame remains
     * @throws IOException on I/O error or malformed bitstream
     * @throws IllegalStateException when the reader is closed
     */
    public final ByteBuffer next() throws IOException {
        this.checkOpen();
        // A CONCURRENT close() ENDS THE FRAMES AHEAD UNDER hasMore(): WHATEVER IT ANSWERS OR THROWS THEN IS A STATE ERROR TOO
        boolean more = false;
        Exception locating = null;
        try {
            more = this.hasMore();
        } catch (final IOException | RuntimeException e) {
            locating = e;
        }
        if (this.closed)
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_CLOSED_LOCATING) + "Failed to read the next frame, the " + this.name() + " reader was closed while locating it", locating);
        if (locating instanceof final IOException io) throw io;
        if (locating instanceof final RuntimeException runtime) throw runtime;
        if (!more) throw new NoSuchElementException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_NO_MORE) + "Failed to read the next frame due to no more " + this.name() + " frames");
        // THE FRAME ABOUT TO DECODE STARTS WITH NO CHANGE REPORTED: A READER THAT STAYS SILENT CHANGED ALL OF IT
        final int slot = (int) ((this.serial + 1) % HISTORY);
        this.changeCount[slot] = UNREPORTED;
        ByteBuffer decoded = null;
        ByteBuffer delivered = null;
        RuntimeException failure = null;
        try {
            decoded = this.decode();
            delivered = this.requestedFormat == null ? decoded : this.convert(decoded, this.decodedFormat(), this.requestedFormat);
        } catch (final RuntimeException e) {
            failure = e;
        }
        // A CONCURRENT close() DROPS THE BUFFERS UNDER THE DECODER, OR LETS IT ALLOCATE THEM AGAIN AFTER dispose(): A STATE
        // ERROR, NOT A CODEC FAULT, AND WHATEVER THE DECODER BUILT AFTER THE CLOSE IS DROPPED AGAIN
        if (this.closed) {
            this.dispose();
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_CLOSED_DECODING) + "Failed to read the next frame, the " + this.name() + " reader was closed while decoding", failure);
        }
        if (failure != null) throw failure;
        ReaderFilter.Frame f = new ReaderFilter.Frame(delivered, this.width(), this.height(), this.pixelFormat());
        // EACH FILTER CONSUMES THE PREVIOUS OUTPUT'S GEOMETRY; A NO-OP CHAIN HANDS BACK THE READER'S REUSED BUFFER
        for (final ReaderFilter filter: this.filters) f = filter.compute(f);
        this.fresh = f.buffer() != decoded && f.buffer() != this.converted;
        this.frameWidth = f.width();
        this.frameHeight = f.height();
        if (this.changeCount[slot] == UNREPORTED) this.changeCount[slot] = WHOLE;
        this.serial++;
        return this.frame = f.buffer();
    }

    /**
     * Copies the frame the latest {@link #next()} returned into {@code dst}, positioned at zero and ready to read, and
     * returns the number to pass as {@code since} next time.
     * <p>
     * When {@code dst} still holds the frame an earlier call returned {@code since} for, only what changed after it is
     * written, which for an animation that redraws a small area is a fraction of the frame. Pass {@code -1} for a buffer
     * that holds anything else. A copy too old for the reader's short history, a filter chain or a reader that does not
     * track its changes writes the whole frame.
     *
     * @throws IllegalStateException when the reader is closed or no frame was read yet
     * @throws IllegalArgumentException when {@code dst} is smaller than the frame
     */
    public final long copyTo(final ByteBuffer dst, final long since) {
        this.checkOpen();
        final ByteBuffer src = this.frame;
        if (src == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_COPY_NO_FRAME) + "Failed to copy the frame due to no frame read yet");
        final int bpp = this.pixelFormat() == PixelFormat.GRAY ? 1 : 4;
        final int width = this.frameWidth;
        final int bytes = width * this.frameHeight * bpp;
        if (dst.capacity() < bytes)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_COPY_SMALL) + "Failed to copy the frame due to a destination smaller than the frame: " + dst.capacity() + " of " + bytes + " bytes");

        // THE RECTANGLES DESCRIBE THE READER'S OWN GEOMETRY, SO A FILTER CHAIN, AN UNKNOWN COPY OR ONE OLDER THAN THE HISTORY
        // TAKES THE WHOLE FRAME, AND SO DO CHANGES WHOSE ROW COPIES WOULD COST MORE THAN ONE CONTIGUOUS COPY OF IT
        boolean whole = !this.filters.isEmpty() || since < 0L || since > this.serial || this.serial - since >= HISTORY;
        long cost = 0L;
        for (long s = since + 1; !whole && s <= this.serial; s++) {
            final int count = this.changeCount[(int) (s % HISTORY)];
            final int[] rects = this.changes[(int) (s % HISTORY)];
            if (count < 0) whole = true;
            for (int r = 0; r < count; r++) cost += (long) rects[r * 4 + 3] * (ROW_COST_BYTES + (long) rects[r * 4 + 2] * bpp);
        }
        if (whole || cost >= bytes) {
            dst.put(0, src, 0, bytes);
        } else {
            for (long s = since + 1; s <= this.serial; s++) {
                final int[] rects = this.changes[(int) (s % HISTORY)];
                for (int r = 0, count = this.changeCount[(int) (s % HISTORY)]; r < count; r++) {
                    final int x = rects[r * 4], y = rects[r * 4 + 1], w = rects[r * 4 + 2], h = rects[r * 4 + 3];
                    for (int row = y, o = (y * width + x) * bpp; row < y + h; row++, o += width * bpp) dst.put(o, src, o, w * bpp);
                }
            }
        }
        dst.position(0).limit(bytes);
        return this.serial;
    }

    @Override
    public final void close() {
        // THE TRANSITION IS ATOMIC SO TWO CLOSERS NEVER BOTH REACH dispose(). A next() IN FLIGHT DISPOSES AGAIN AND FAILS AS A STATE ERROR
        synchronized (this) {
            if (this.closed) return;
            this.closed = true;
        }
        this.frame = null;
        this.converted = null;
        this.dispose();
    }

    // INTERNAL API
    // LAYOUT OF THE BUFFER decode() RETURNS; A READER THAT HONOURS requestedFormat ITSELF REPORTS IT HERE
    protected abstract PixelFormat decodedFormat();

    // REPOSITIONS AT THE FIRST FRAME AND CLEARS THE INTER-FRAME STATE; FALSE WHEN THE READER CANNOT REWIND
    protected boolean rewind() {
        return false;
    }

    // ANSWERS hasNext(): MAY VALIDATE AND SKIP NON-FRAME CONTAINER RECORDS ON THE WAY TO THE NEXT FRAME
    protected abstract boolean hasMore() throws IOException;

    /** Decodes the next frame (the base class verified one remains) into a reused direct buffer in {@link #decodedFormat()}, positioned at zero. */
    protected abstract ByteBuffer decode() throws IOException;

    // RELEASES WHAT THE READER HOLDS BEYOND ITS BUFFERS ON THE CLOSING THREAD, AND AGAIN ON THE DECODING THREAD WHEN A next()
    // RACED THE CLOSE, SO IT MUST BE IDEMPOTENT
    protected void dispose() {}

    // REPORTS, FROM decode(), A RECTANGLE OF THE DELIVERED FRAME THAT DIFFERS FROM THE PREVIOUS ONE (CLIPPED HERE). A READER
    // THAT REPORTS NOTHING CHANGED THE WHOLE FRAME, AND ONE THAT REPORTS MORE THAN MAX_CHANGES IS TREATED THE SAME
    protected final void changed(final int x, final int y, final int w, final int h) {
        final int slot = (int) ((this.serial + 1) % HISTORY);
        if (this.changeCount[slot] == WHOLE) return;
        if (this.changeCount[slot] == UNREPORTED) this.changeCount[slot] = 0;
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(this.width(), x + w);
        final int y1 = Math.min(this.height(), y + h);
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

    // HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_IMAGEREADER_CLOSED) + "Failed to use the " + this.name() + " reader, it is closed");
    }

    // THE CONVERSION PASS BETWEEN THE READER'S LAYOUT AND THE REQUESTED ONE, ALWAYS INTO A REUSED BUFFER: A DECODER MAY
    // HAND BACK THE SAME BYTES ON REPLAY, SO SWIZZLING IN PLACE WOULD FLIP THEM TWICE. GRAY EXPANDS, COLOUR REDUCES TO BT.601 LUMA
    private ByteBuffer convert(final ByteBuffer decoded, final PixelFormat from, final PixelFormat to) {
        if (from == to) return decoded;
        final int pixels = this.width() * this.height();
        final int bytes = to == PixelFormat.GRAY ? pixels : pixels * 4;
        ByteBuffer out = this.converted;
        if (out == null || out.capacity() < bytes) this.converted = out = ByteBuffer.allocateDirect(bytes).order(decoded.order());
        out.clear().limit(bytes);
        // WHOLE PIXELS GO THROUGH LITTLE-ENDIAN INT VIEWS: BYTE 0 IS THE LOW BYTE ON EVERY HOST, SO SWAPPING BYTES 0 AND 2 SWAPS RED AND BLUE
        if (from != PixelFormat.GRAY && to != PixelFormat.GRAY) {
            final IntBuffer src = decoded.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            final IntBuffer dst = out.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int i = 0; i < pixels; i++) {
                final int p = src.get(i);
                dst.put(i, (p & 0xFF00FF00) | ((p >>> 16) & 0xFF) | ((p & 0xFF) << 16));
            }
        } else if (from == PixelFormat.GRAY) {
            final IntBuffer dst = out.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int i = 0; i < pixels; i++) dst.put(i, 0xFF000000 | ((decoded.get(i) & 0xFF) * 0x010101));
        } else {
            final IntBuffer src = decoded.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            final int red = from == PixelFormat.BGRA ? 16 : 0;
            final int blue = from == PixelFormat.BGRA ? 0 : 16;
            for (int i = 0; i < pixels; i++) {
                final int p = src.get(i);
                out.put(i, (byte) ((77 * ((p >>> red) & 0xFF) + 150 * ((p >>> 8) & 0xFF) + 29 * ((p >>> blue) & 0xFF) + 128) >> 8));
            }
        }
        return out;
    }
}
