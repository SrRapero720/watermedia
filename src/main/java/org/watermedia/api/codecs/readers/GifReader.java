package org.watermedia.api.codecs.readers;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.common.gif.ColorTable;
import org.watermedia.api.codecs.common.gif.GraphicExtension;
import org.watermedia.api.codecs.common.gif.ImageDescriptor;
import org.watermedia.api.codecs.common.gif.ScreenDescriptor;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Streaming GIF87a / GIF89a reader.
 *
 * <p>Receives a {@link ByteBuffer} positioned immediately after the 6-byte signature
 * ({@code GIF87a} or {@code GIF89a}); the signature is consumed by {@code CodecsAPI}. The
 * constructor reads the Logical Screen Descriptor and the optional Global Color Table, then walks
 * the block stream once to collect the frame delays, the loop count, comments and application
 * extensions. {@link #hasNext()} locates the upcoming frames (control blocks, Image Descriptor and
 * LZW data), whose LZW data decodes ahead on shared codec threads ({@link Lookahead}) while each
 * {@link #next()} composes one frame onto the canvas.
 */
public final class GifReader extends ImageReader {
    private static final Marker IT = MarkerManager.getMarker(GifReader.class.getSimpleName());

    // SECURITY CAPS
    // COMMENTS AND APPLICATION EXTENSIONS LIVE AS LONG AS THE READER: RECORDS PAST EITHER CAP ARE SKIPPED
    private static final int MAX_METADATA_RECORDS = 1_024;
    private static final int MAX_METADATA_BYTES = 8 << 20;
    private static final int MAX_SUBBLOCK_BYTES = Integer.MAX_VALUE - 8; // LZW PAYLOAD OF ONE FRAME, SO ITS int TOTAL NEVER OVERFLOWS

    // BLOCK INTRODUCERS AND EXTENSION LABELS
    private static final int IMAGE_SEPARATOR = 0x2C;
    private static final int EXTENSION_INTRODUCER = 0x21;
    private static final int TRAILER = 0x3B;
    private static final int APPLICATION_EXTENSION_LABEL = 0xFF;
    private static final int COMMENT_EXTENSION_LABEL = 0xFE;
    private static final int APPLICATION_HEADER_BYTES = 11;
    // LOOPING APPLICATION EXTENSIONS (NETSCAPE AND ITS ADOBE TWIN): SUB-ID 1, THEN A LITTLE-ENDIAN LOOP COUNT
    private static final String NETSCAPE_LOOP = "NETSCAPE2.0";
    private static final String ANIMEXTS_LOOP = "ANIMEXTS1.0";

    // LZW
    private static final int MIN_LZW_CODE_SIZE = 2;
    private static final int MAX_LZW_CODE_SIZE = 8;
    private static final int MAX_CODES = 4_096; // 12-BIT CODES
    private static final int SHORT_RUN = 16; // SHORTER STRINGS ARE COPIED BY HAND, LONGER ONES BY System.arraycopy

    // INTERLACED RENDERING
    private static final int[] PASS_STARTS = {0, 4, 2, 1};
    private static final int[] PASS_INCREMENTS = {8, 8, 4, 2};

    private static final long DELAY_UNIT_MS = 10L; // GCE DELAYS COUNT CENTISECONDS
    private static final int OPAQUE_BLACK = 0xFF000000;

    // PARSED HEADER STATE
    private final ScreenDescriptor lsd;
    private final ColorTable globalColorTable;
    private final int backgroundColor;
    private final int bodyStart;           // FIRST BLOCK AFTER THE GLOBAL COLOR TABLE; reset() REPLAYS FROM HERE
    private final LegacyImageData.Scan scan;

    // CANVAS STATE: ALLOCATED ON THE FIRST FRAME, SO A STREAM WITHOUT FRAMES NEVER PAYS FOR IT
    private int[] canvas;
    private int[] restoreFrame;            // PACKED SNAPSHOT OF THE FRAME RECTANGLE FOR DISPOSAL METHOD 3
    private ByteBuffer directOut;          // BGRA OUTPUT BUFFER (REUSED)
    private IntBuffer directOutInts;

    // FRAME CONTROL BETWEEN CONSECUTIVE FRAMES
    private GraphicExtension previousGce;
    private ImageDescriptor previousId;

    // LOCATOR STATE: THE BLOCK WALK RUNS AHEAD OF decode() BY THE FRAMES THE LOOKAHEAD DECODES EARLY. ahead IS ALSO THE
    // LOCK OF THE FREE LIST AND done, BECAUSE close() MAY DISPOSE THEM FROM ANOTHER THREAD
    private final Lookahead<Frame, Integer> lookahead;
    private final ArrayDeque<Frame> ahead = new ArrayDeque<>(); // LOCATED AND NOT COMPOSED YET, IN FRAME ORDER
    private final ArrayDeque<Scratch> free = new ArrayDeque<>(); // SCRATCH OF COMPOSED FRAMES, READY FOR THE NEXT FRAME LOCATED
    private Scratch wide;                  // THE ONE SCRATCH OF FRAMES THAT NEED MORE INDICES THAN THE CANVAS HOLDS
    private CodecException failure;        // A BROKEN BLOCK WALK FOUND AHEAD: THE hasNext() THAT REACHES IT THROWS IT
    private boolean done;                  // THE WALK REACHED THE TRAILER OR THE END OF THE DATA
    private int located;                   // FRAMES LOCATED IN THE CURRENT PASS
    private int frames;                    // FRAMES decode() TOOK IN THE CURRENT PASS
    private long decodedIndices;           // LZW INDICES DECODED IN THE CURRENT PASS

    public GifReader(final ByteBuffer data) throws CodecException { this(data, null); }

    public GifReader(final ByteBuffer data, final PixelFormat requestedFormat) throws CodecException {
        super(data, requestedFormat);
        this.lsd = ScreenDescriptor.read(this.data);
        // CAP THE CANVAS BEFORE ANYTHING IS ALLOCATED: A 7-BYTE SCREEN DESCRIPTOR DECLARING 16K x 16K BUYS 1 GiB OF
        // CANVAS, 1 GiB OF DIRECT BUFFER AND 1 GiB OF DISPOSAL-3 SNAPSHOT BEFORE ANY FRAME BYTE IS PARSED
        if (!Limits.fits(this.lsd.width(), this.lsd.height()))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_CANVAS_SIZE) + "Failed to read GIF due to oversized canvas: " + this.lsd.width() + "x" + this.lsd.height()
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.globalColorTable = this.lsd.globalColorTableFlag() ? ColorTable.read(this.lsd.globalColorCount(), this.data) : null;
        this.backgroundColor = this.globalColorTable != null && this.lsd.backgroundColorIndex() < this.globalColorTable.size()
                ? this.globalColorTable.colors()[this.lsd.backgroundColorIndex()] : OPAQUE_BLACK;
        this.bodyStart = this.data.position();
        this.scan = this.scan(this.data.duplicate());
        // A FRAME DECODED AHEAD HOLDS ONE INDEX PER CANVAS PIXEL AND THE TWO LZW TABLES
        this.lookahead = new Lookahead<>(Lookahead.depth((long) this.lsd.width() * this.lsd.height() + 2L * MAX_CODES * Integer.BYTES),
                frame -> decompress(frame.minCode(), frame.chain(), frame.capacity(), frame.scratch()));
    }

    @Override public int width() { return this.lsd.width(); }
    @Override public int height() { return this.lsd.height(); }
    @Override public LegacyImageData.Scan scan() { return this.scan; }

    // INTERNAL API
    @Override protected PixelFormat decodedFormat() { return PixelFormat.BGRA; }

    @Override
    protected boolean hasMore() throws CodecException {
        synchronized (this.ahead) {
            // THE FRAME DUE NOW, THEN AS MANY AHEAD AS THE LOOKAHEAD WANTS, NEVER PAST A FRAME THAT FAILED TO LOCATE
            while (!this.done && this.failure == null && (this.ahead.isEmpty() || this.lookahead.wants() && this.ahead.getLast().error() == null)) {
                try {
                    if (!this.locate()) break;
                } catch (final CodecException e) {
                    // A BROKEN WALK BEHIND LOCATED FRAMES WAITS FOR THE CALL THAT REACHES IT, AS IF NOTHING RAN AHEAD
                    if (this.ahead.isEmpty()) throw e;
                    this.failure = e;
                }
            }
            if (this.ahead.isEmpty() && this.failure != null) {
                final CodecException failure = this.failure;
                this.failure = null;
                throw failure;
            }
            return !this.ahead.isEmpty();
        }
    }

    @Override
    protected ByteBuffer decode() throws CodecException {
        // THE OLDEST LOCATED FRAME AND ITS LZW INDICES, DECODED AHEAD OR RIGHT HERE. A FRAME THAT FAILED TO LOCATE THROWS NOW,
        // FROM THE next() THAT REACHES IT, AS IT ALWAYS DID
        final Frame frame;
        final int decoded;
        synchronized (this.ahead) {
            frame = this.ahead.removeFirst();
            this.frames++;
            if (frame.error() != null) throw frame.error();
            decoded = this.lookahead.take();
        }
        final ImageDescriptor id = frame.id();
        final GraphicExtension gce = frame.gce();

        // THE readAll() BUDGET CHARGES CANVAS BYTES, SO A FRAME FAR LARGER THAN A TINY CANVAS WOULD HIDE ITS LZW WORK FROM IT.
        // A PASS MAY DECODE TWO CANVASES PER FRAME PLUS ONE FRAME AT THE PIXEL CAP, WHICH NO REAL OVERHANG COMES NEAR
        final int width = this.lsd.width();
        final int height = this.lsd.height();
        this.decodedIndices += decoded;
        if (this.decodedIndices > Limits.MAX_PIXELS + 2L * this.frames * width * height)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_DECODE_BUDGET) + "Failed to read the GIF frame due to frames far larger than the canvas: " + this.decodedIndices
                    + " indices over " + this.frames + " frames on a " + width + "x" + height + " canvas");

        if (this.canvas == null) {
            this.canvas = new int[width * height];
            this.directOut = ByteBuffer.allocateDirect(this.canvas.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            this.directOutInts = this.directOut.asIntBuffer();
        }
        final ImageDescriptor p = this.previousId;
        final boolean first = p == null;
        boolean disposed = false;
        if (first) {
            Arrays.fill(this.canvas, gce != null && gce.transparentColorFlag() ? 0 : this.backgroundColor);
        } else {
            // DISPOSE THE PREVIOUS FRAME'S RECTANGLE: 2 RESTORES THE BACKGROUND (TRANSPARENT WHEN THAT FRAME WAS),
            // 3 THE SNAPSHOT TAKEN BEFORE IT WAS DRAWN
            final int disposal = this.previousGce != null ? this.previousGce.disposalMethod() : 0;
            if (disposal == 2)
                Canvas.fill(this.canvas, width, height, p.left(), p.top(), p.width(), p.height(),
                        this.previousGce.transparentColorFlag() ? 0 : this.backgroundColor);
            else if (disposal == 3 && this.restoreFrame != null)
                Canvas.restore(this.canvas, this.restoreFrame, width, height, p.left(), p.top(), p.width(), p.height());
            disposed = disposal == 2 || disposal == 3;
        }
        if (gce != null && gce.disposalMethod() == 3)
            this.restoreFrame = Canvas.save(this.canvas, this.restoreFrame, width, height, id.left(), id.top(), id.width(), id.height());

        this.renderImage(frame, decoded);
        // THE INDICES ARE PAINTED, SO THE SCRATCH SERVES THE NEXT FRAME LOCATED (THE WIDE ONE STAYS IN ITS OWN FIELD)
        if (frame.scratch() != this.wide) {
            synchronized (this.ahead) {
                this.free.push(frame.scratch());
            }
        }
        // A SINGLE-FRAME GIF IS A STILL IMAGE: ITS GCE DELAY TIMES NOTHING
        this.delayMs = this.scan.frameCount() > 1 ? Limits.delay((gce != null ? gce.delayTime() : 0) * DELAY_UNIT_MS) : 0L;
        this.previousGce = gce;
        this.previousId = id;

        // ONLY THE RECTANGLES THE PREVIOUS DISPOSAL AND THIS FRAME TOUCHED ARE HANDED OFF AGAIN, EACH ON ITS OWN, SO TWO
        // DISTANT RECTANGLES NEVER COST THE CANVAS BETWEEN THEM
        if (first) {
            Canvas.write(this.canvas, width, height, 0, 0, width, height, this.directOutInts, this.directOut);
            this.changed(0, 0, width, height);
        } else {
            if (disposed) {
                Canvas.write(this.canvas, width, height, p.left(), p.top(), p.width(), p.height(), this.directOutInts, this.directOut);
                this.changed(p.left(), p.top(), p.width(), p.height());
            }
            Canvas.write(this.canvas, width, height, id.left(), id.top(), id.width(), id.height(), this.directOutInts, this.directOut);
            this.changed(id.left(), id.top(), id.width(), id.height());
        }
        return this.directOut;
    }

    @Override
    protected boolean rewind() {
        // THE CANVAS AND restoreFrame NEED NO CLEARING: FRAME 0 FULLY REFILLS AND HANDS OFF THE CANVAS, AND
        // DISPOSAL-3 SNAPSHOTS ARE ALWAYS SAVED BEFORE BEING RESTORED WITHIN THE SAME PASS
        synchronized (this.ahead) {
            // THE FRAMES LOCATED AHEAD ARE DROPPED ONCE NO JOB RUNS, SO THEIR SCRATCH JOINS THE FREE LIST FOR THE NEXT PASS
            for (final Frame frame: this.lookahead.clear()) if (frame.scratch() != this.wide) this.free.push(frame.scratch());
            this.ahead.clear();
            this.done = false;
        }
        this.data.position(this.bodyStart);
        this.failure = null;
        this.previousGce = null;
        this.previousId = null;
        // THE FRAME CAP AND THE DECODE BUDGET BOUND ONE PASS, NOT THE LIFETIME OF A FOREVER-LOOPING READER
        this.located = 0;
        this.frames = 0;
        this.decodedIndices = 0L;
        return true;
    }

    @Override
    protected void dispose() {
        // A CLOSED READER THE HOST KEEPS AROUND MUST NOT PIN THE CANVAS, AND A next() IN FLIGHT FAILS AS A STATE ERROR
        this.canvas = null;
        this.restoreFrame = null;
        this.directOut = null;
        this.directOutInts = null;
        // A close() FROM ANOTHER THREAD WAITS FOR THE FRAME BEING LOCATED OR TAKEN AND FOR THE LZW JOBS STILL RUNNING, SO NONE
        // READS THE SOURCE ONCE IT RETURNS, AND A hasNext() THAT RACED IT LOCATES NOTHING MORE
        synchronized (this.ahead) {
            this.lookahead.close();
            this.ahead.clear();
            this.free.clear();
            this.wide = null;
            this.done = true;
        }
    }

    // FRAME DECODE
    // LOCATES THE NEXT FRAME AND QUEUES IT WITH ITS LZW JOB: FALSE AT THE TRAILER OR FOR A FRAME THAT MUST WAIT UNTIL IT IS DUE.
    // A BROKEN BLOCK WALK THROWS, A BROKEN FRAME IS QUEUED WITH ITS ERROR FOR decode() TO THROW
    private boolean locate() throws CodecException {
        final int mark = this.data.position();
        GraphicExtension gce = null;
        while (true) {
            final int b = this.data.hasRemaining() ? this.data.get() & 0xFF : TRAILER;
            if (b == TRAILER) {
                this.done = true;
                return false;
            }
            if (b == IMAGE_SEPARATOR) break;
            if (b == EXTENSION_INTRODUCER) {
                // THE GRAPHIC CONTROL EXTENSION DRIVES THE NEXT FRAME, AND scan() ALREADY READ EVERY OTHER EXTENSION
                final int label = this.data.hasRemaining() ? this.data.get() & 0xFF : -1;
                if (label == GraphicExtension.GCE_LABEL) gce = GraphicExtension.read(this.data);
                else skipBlocks(this.data);
            }
            // ANY OTHER BYTE IS SKIPPED, EXACTLY AS scan() SKIPS IT
        }
        if (++this.located > Limits.MAX_FRAMES)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_FRAME_LIMIT) + "Failed to read GIF due to frame count over the limit: " + this.located + " (max " + Limits.MAX_FRAMES + ")");

        // EVERYTHING UP TO THE END OF THE FRAME'S SUB-BLOCK CHAIN IS CHECKED HERE, AND A FAILURE BELONGS TO THE FRAME
        final ImageDescriptor id;
        final ColorTable colors;
        final int minCode;
        final int start;
        int payload = 0;
        try {
            id = ImageDescriptor.read(this.data);
            // A DESCRIPTOR MAY HANG PAST THE CANVAS (REAL ENCODERS DO IT): THE RASTER DECODES AT ITS OWN SIZE AND
            // blitRow CLIPS IT, SO ONLY ITS AREA NEEDS A BUDGET. 16-BIT AXES MULTIPLY TO 4 GIGAPIXELS OF LZW SCRATCH
            if ((long) id.width() * id.height() > Limits.MAX_PIXELS)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_FRAME_SIZE) + "Failed to read the GIF frame due to oversized dimensions: " + id.width() + "x" + id.height() + " (max " + Limits.MAX_PIXELS + " pixels)");
            colors = id.localColorTableFlag() ? ColorTable.read(id.localColorCount(), this.data) : this.globalColorTable;
            if (colors == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_NO_COLOR_TABLE) + "Failed to read the GIF frame due to missing color table");

            // LZW: 1 BYTE MIN CODE SIZE + SUB-BLOCKS, WALKED HERE AND DECODED IN PLACE BY THE JOB. UNLIKE METADATA, A BROKEN
            // CHAIN HERE FAILS THE FRAME
            if (!this.data.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_LZW_EOF) + "Failed to read the LZW minimum code size due to unexpected end of data");
            minCode = this.data.get() & 0xFF;
            if (minCode < MIN_LZW_CODE_SIZE || minCode > MAX_LZW_CODE_SIZE)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_LZW_MIN_CODE) + "Failed to read the LZW minimum code size due to invalid value: " + minCode);
            start = this.data.position();
            while (true) {
                if (!this.data.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_SUBBLOCK_EOF) + "Failed to read the GIF sub-block chain due to unexpected end of data");
                final int size = this.data.get() & 0xFF;
                if (size == 0) break;
                if (this.data.remaining() < size)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_SUBBLOCK_TRUNCATED) + "Failed to read the GIF sub-block due to truncated data: " + size + " bytes declared, " + this.data.remaining() + " available");
                final int total = payload + size;
                if (total < 0 || total > MAX_SUBBLOCK_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_SUBBLOCK_SIZE) + "Failed to read the GIF sub-block due to oversized data: " + total);
                this.data.position(this.data.position() + size);
                payload = total;
            }
        } catch (final CodecException e) {
            this.ahead.addLast(new Frame(gce, null, null, 0, null, 0, null, e));
            return true;
        }

        // ONLY THE ROWS THAT LAND ON THE CANVAS ARE DECODED: LZW IS SEQUENTIAL, SO THE STREAM STOPS AFTER THE LAST
        // VISIBLE ROW (IN PASS ORDER FOR INTERLACED FRAMES) AND A FRAME HANGING BELOW THE CANVAS COSTS NOTHING
        final int visibleRows = Math.max(0, Math.min(this.lsd.height() - id.top(), id.height()));
        int needed = visibleRows;
        if (id.interlacedFlag()) {
            int count = 0;
            needed = 0;
            for (int pass = 0; pass < PASS_STARTS.length; pass++) {
                for (int y = PASS_STARTS[pass]; y < id.height(); y += PASS_INCREMENTS[pass]) {
                    count++;
                    if (y < visibleRows) needed = count;
                }
            }
        }
        needed *= id.width();
        // A CODE SPENDS AT LEAST minCode + 1 BITS AND EMITS AT MOST MAX_CODES INDICES, SO THE SCRATCH NEVER OUTGROWS THE DATA
        final int capacity = (int) Math.min(needed, (long) payload * 8 / (minCode + 1) * MAX_CODES);

        // A FRAME AHEAD THAT MIGHT BREAK THE DECODE BUDGET, OR NEEDS MORE SCRATCH THAN THE CANVAS THE DEPTH WAS SIZED BY, IS
        // LOCATED AGAIN WHEN IT IS DUE: NO WORK THE BUDGET WOULD REFUSE RUNS AHEAD AND A WIDE DESCRIPTOR NEVER MULTIPLIES ITS SCRATCH
        final long canvasPixels = (long) this.lsd.width() * this.lsd.height();
        if (!this.ahead.isEmpty()) {
            long committed = this.decodedIndices + capacity;
            for (final Frame queued: this.ahead) committed += queued.capacity();
            if (capacity > canvasPixels || committed > Limits.MAX_PIXELS + 2L * this.located * canvasPixels) {
                this.data.position(mark);
                this.located--;
                return false;
            }
        }

        // A FRAME WIDER THAN THE CANVAS ONLY DECODES WHEN DUE, SO ONE SCRATCH SERVES THEM ALL AS IN A SERIAL DECODE
        final Scratch scratch;
        if (capacity > canvasPixels) {
            if (this.wide == null) this.wide = new Scratch();
            scratch = this.wide;
        } else {
            scratch = this.free.isEmpty() ? new Scratch() : this.free.pop();
        }
        final Frame frame = new Frame(gce, id, colors, minCode, this.data.slice(start, this.data.position() - start).asReadOnlyBuffer(), capacity, scratch, null);
        this.ahead.addLast(frame);
        this.lookahead.offer(frame);
        return true;
    }

    private void renderImage(final Frame frame, final int pixelCount) {
        final GraphicExtension gce = frame.gce();
        final ImageDescriptor id = frame.id();
        final byte[] indexes = frame.scratch().indices;
        final int transparentIndex = gce != null && gce.transparentColorFlag() ? gce.transparentColorIndex() : -1;
        final int[] canvas = this.canvas;
        final int[] colors = frame.colors().colors();
        final int colorLen = colors.length;
        final int canvasWidth = this.lsd.width();
        final int canvasHeight = this.lsd.height();
        final int idLeft = id.left();
        final int idTop = id.top();
        final int idWidth = id.width();
        final int idHeight = id.height();

        // FAST PATH: THE IMAGE DESCRIPTOR COVERS THE WHOLE CANVAS EXACTLY, SO NO PIXEL NEEDS CLIPPING
        if (!id.interlacedFlag() && idLeft == 0 && idTop == 0 && idWidth == canvasWidth && idHeight == canvasHeight) {
            for (int i = 0; i < pixelCount; i++) {
                final int ci = indexes[i] & 0xFF;
                if (ci != transparentIndex && ci < colorLen) canvas[i] = colors[ci];
            }
            return;
        }

        // GENERAL PATH: HOIST THE CLIP RECT ONCE INSTEAD OF PER-PIXEL CHECKS
        final int clipXStart = Math.max(0, idLeft);
        final int clipYStart = Math.max(0, idTop);
        final int clipXEnd = Math.min(canvasWidth, idLeft + idWidth);
        final int clipYEnd = Math.min(canvasHeight, idTop + idHeight);

        int srcIdx = 0;
        if (id.interlacedFlag()) {
            for (int pass = 0; pass < PASS_STARTS.length; pass++) {
                final int passStart = PASS_STARTS[pass];
                final int passInc = PASS_INCREMENTS[pass];
                for (int y = passStart; y < idHeight; y += passInc) {
                    srcIdx = blitRow(indexes, srcIdx, Math.min(idWidth, pixelCount - srcIdx), idWidth, idLeft, idTop + y,
                            canvas, canvasWidth, clipXStart, clipXEnd, clipYStart, clipYEnd, colors, colorLen, transparentIndex);
                    if (srcIdx >= pixelCount) return;
                }
            }
        } else {
            for (int y = 0; y < idHeight; y++) {
                srcIdx = blitRow(indexes, srcIdx, Math.min(idWidth, pixelCount - srcIdx), idWidth, idLeft, idTop + y,
                        canvas, canvasWidth, clipXStart, clipXEnd, clipYStart, clipYEnd, colors, colorLen, transparentIndex);
                if (srcIdx >= pixelCount) return;
            }
        }
    }

    // THE LZW JOB OF ONE FRAME, ON ANY THREAD: DECODES INTO ITS SCRATCH AND RETURNS HOW MANY INDICES IT WROTE, AT MOST capacity.
    // THE CODES ARE READ IN PLACE FROM THE CHECKED SUB-BLOCK CHAIN, SKIPPING ITS SIZE BYTES. A STREAM THAT ENDS EARLY LEAVES
    // THE REST OF THE FRAME UNPAINTED, LIKE BROWSERS DO, SO MISSING DATA COSTS NO WORK
    private static int decompress(final int minCode, final ByteBuffer chain, final int capacity, final Scratch scratch) throws CodecException {
        final int clearCode = 1 << minCode;
        final int endOfInfoCode = clearCode + 1;
        if (scratch.indices.length < capacity) scratch.indices = new byte[capacity];
        final byte[] output = scratch.indices;
        final int[] offset = scratch.offset;
        final int[] length = scratch.length;
        Arrays.fill(length, 0, clearCode, 1);

        // EVERY STRING OF THE DICTIONARY WAS ALREADY WRITTEN TO THE OUTPUT ONCE, SO A CODE IS STORED AS WHERE ITS STRING
        // SITS AND HOW LONG IT IS, AND DECODING IT IS ONE COPY OF THAT RUN. A NEW ENTRY IS THE PREVIOUS STRING PLUS THE
        // FIRST INDEX OF THE CURRENT ONE, WHICH THE OUTPUT ALREADY HOLDS SIDE BY SIDE AT THE PREVIOUS STRING'S OFFSET
        int codeSize = minCode + 1;
        int codeMask = (1 << codeSize) - 1;
        int available = clearCode + 2;
        int datum = 0;
        int bits = 0;
        int pos = 0;      // NEXT BYTE OF THE CHAIN
        int blockEnd = 0; // END OF THE CURRENT SUB-BLOCK, WHERE THE SIZE BYTE OF THE NEXT ONE SITS
        int oldCode = -1;
        int oldAt = 0;
        int pi = 0;

        while (pi < capacity) {
            while (bits < codeSize) {
                if (pos == blockEnd) {
                    final int size = chain.get(pos++) & 0xFF;
                    if (size == 0) return pi;
                    blockEnd = pos + size;
                }
                datum |= (chain.get(pos++) & 0xFF) << bits;
                bits += 8;
            }
            final int code = datum & codeMask;
            datum >>>= codeSize;
            bits -= codeSize;

            if (code == clearCode) {
                codeSize = minCode + 1;
                codeMask = (1 << codeSize) - 1;
                available = clearCode + 2;
                oldCode = -1;
                continue;
            }
            if (code == endOfInfoCode || code > available) return pi;
            if (oldCode == -1) {
                // THE FIRST CODE AFTER A CLEAR MUST BE A LITERAL. code == available (clearCode + 2) PASSES THE
                // BOUNDS CHECK ABOVE AND WOULD READ A DICTIONARY SLOT THIS FRAME NEVER DEFINED, AND THE SCRATCH IS
                // RECYCLED, SO THAT SLOT STILL HOLDS AN EARLIER FRAME'S DATA. REJECT INSTEAD OF LEAKING IT
                if (code >= clearCode) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIFREADER_LZW_FIRST_CODE) + "Failed to decode LZW data due to first code referencing an undefined entry: " + code);
                oldCode = code;
                oldAt = pi;
                output[pi++] = (byte) code;
                continue;
            }

            final int at = pi;
            final int oldLength = length[oldCode];
            if (code < clearCode) {
                output[pi++] = (byte) code;
            } else {
                // A DEFINED CODE COPIES ITS RUN, AND code == available IS THE PREVIOUS STRING PLUS ITS OWN FIRST INDEX
                final int from = code < available ? offset[code] : oldAt;
                final int count = Math.min(code < available ? length[code] : oldLength, capacity - pi);
                if (count < SHORT_RUN) {
                    for (int i = 0; i < count; i++) output[pi + i] = output[from + i];
                } else {
                    System.arraycopy(output, from, output, pi, count);
                }
                pi += count;
                if (code == available && pi < capacity) output[pi++] = output[oldAt];
            }
            if (available < MAX_CODES) {
                offset[available] = oldAt;
                length[available] = oldLength + 1;
                available++;
                if ((available & codeMask) == 0 && available < MAX_CODES) {
                    codeSize++;
                    codeMask = (1 << codeSize) - 1;
                }
            }
            oldCode = code;
            oldAt = at;
        }
        return pi;
    }

    // STREAM SCAN
    // WALKS THE BLOCK STREAM ONCE WITHOUT DECODING: FRAME DELAYS, THE LOOP COUNT, COMMENTS AND APPLICATION EXTENSIONS.
    // IT SKIPS EXACTLY WHAT locate() SKIPS, SO BOTH AGREE ON THE FRAME COUNT, AND A MALFORMED BLOCK ENDS THE WALK
    private LegacyImageData.Scan scan(final ByteBuffer buffer) {
        final List<Long> delays = new ArrayList<>();
        final Map<String, List<byte[]>> extensions = new LinkedHashMap<>();
        long delay = Limits.delay(0L); // A FRAME WITHOUT A GCE PLAYS AT THE BROWSER FLOOR
        int loops = -1;
        int records = 0;
        int bytes = 0;
        int dropped = 0;
        try {
            // ONE FRAME PAST THE CAP IS ENOUGH: THE DECODER REFUSES THAT FRAME ANYWAY
            while (buffer.hasRemaining() && delays.size() <= Limits.MAX_FRAMES) {
                final int introducer = buffer.get() & 0xFF;
                if (introducer == TRAILER) break;
                if (introducer == IMAGE_SEPARATOR) {
                    final ImageDescriptor id = ImageDescriptor.read(buffer);
                    // THE LOCAL COLOR TABLE AND THE LZW MINIMUM CODE SIZE PRECEDE THE IMAGE DATA SUB-BLOCKS
                    final int skip = (id.localColorTableFlag() ? id.localColorCount() * 3 : 0) + 1;
                    if (buffer.remaining() < skip) break;
                    buffer.position(buffer.position() + skip);
                    skipBlocks(buffer);
                    delays.add(delay);
                    delay = Limits.delay(0L);
                } else if (introducer == EXTENSION_INTRODUCER && buffer.hasRemaining()) {
                    final int label = buffer.get() & 0xFF;
                    if (label == GraphicExtension.GCE_LABEL) {
                        delay = Limits.delay(GraphicExtension.read(buffer).delayTime() * DELAY_UNIT_MS);
                        continue;
                    }
                    final int start = buffer.position();
                    final int total = skipBlocks(buffer);
                    if (total < 0) break;
                    if (label != COMMENT_EXTENSION_LABEL && label != APPLICATION_EXTENSION_LABEL) continue;
                    // AN APPLICATION EXTENSION OPENS WITH ITS 11-BYTE HEADER BLOCK (8-BYTE IDENTIFIER + 3-BYTE
                    // AUTHENTICATION CODE); ONE WITHOUT IT NAMES NOTHING AND IS SKIPPED LIKE AN UNKNOWN EXTENSION
                    final int header = label == APPLICATION_EXTENSION_LABEL ? buffer.get(start) & 0xFF : 0;
                    if (label == APPLICATION_EXTENSION_LABEL && header != APPLICATION_HEADER_BYTES) continue;
                    final int payloadStart = start + (header == 0 ? 0 : 1 + header);
                    final String identifier = new String(blocks(buffer, start, header), StandardCharsets.ISO_8859_1);
                    if (loops < 0 && (identifier.equals(NETSCAPE_LOOP) || identifier.equals(ANIMEXTS_LOOP))
                            && total - header >= 3 && (buffer.get(payloadStart) & 0xFF) >= 3 && buffer.get(payloadStart + 1) == 1)
                        loops = DataTool.u16(buffer, payloadStart + 2, ByteOrder.LITTLE_ENDIAN);
                    if (records >= MAX_METADATA_RECORDS || total - header > MAX_METADATA_BYTES - bytes) {
                        dropped++;
                        continue;
                    }
                    records++;
                    bytes += total - header;
                    final byte[] payload = blocks(buffer, payloadStart, total - header);
                    if (label == COMMENT_EXTENSION_LABEL) this.metadata.comment(new String(payload, StandardCharsets.ISO_8859_1));
                    else extensions.computeIfAbsent(identifier, key -> new ArrayList<>()).add(payload);
                }
                // ANY OTHER BYTE IS SKIPPED, EXACTLY AS locate() SKIPS IT
            }
        } catch (final CodecException malformed) {
            // THE FRAMES BEFORE THE DAMAGE STILL COUNT; THE DECODER REPORTS THE DAMAGE WHEN IT GETS THERE
        }

        if (dropped > 0)
            LOGGER.warn(IT, "Skipped {} GIF metadata records past the cap of {} records or {} bytes", dropped, MAX_METADATA_RECORDS, MAX_METADATA_BYTES);
        if (loops >= 0) this.metadata.put(CodecsAPI.METAKEY_LOOP_COUNT, loops);
        extensions.replaceAll((identifier, payloads) -> List.copyOf(payloads));
        this.metadata.put(CodecsAPI.GIF_METAKEY_APPLICATION_EXTENSION, Collections.unmodifiableMap(extensions));
        LOGGER.debug(IT, "GIF scanned: {} frames, loop count {}, {} metadata records", delays.size(), loops, records);

        // ONE FRAME IS A STILL IMAGE WHATEVER ITS GCE OR LOOPING EXTENSION DECLARE
        if (delays.size() <= 1) return LegacyImageData.Scan.EMPTY;
        final long[] delayArray = new long[delays.size()];
        for (int i = 0; i < delayArray.length; i++) delayArray[i] = delays.get(i);
        // NETSCAPE COUNTS EXTRA LOOPS AFTER THE FIRST PLAY WHILE THE API COUNTS PLAYS; 0 LOOPS FOREVER IN BOTH
        return LegacyImageData.Scan.of(delayArray, loops < 0 ? 1 : loops == 0 ? LegacyImageData.REPEAT_FOREVER : loops + 1);
    }

    // UTILITY
    // PAINTS THE FIRST count INDICES OF ONE DESCRIPTOR ROW ONTO THE CANVAS AND RETURNS WHERE THE NEXT ROW STARTS. ONLY THE
    // COLUMNS ON THE CANVAS ARE VISITED, AND A TRANSPARENT INDEX LEAVES THE CANVAS PIXEL UNTOUCHED
    private static int blitRow(final byte[] indexes, final int start, final int count, final int idWidth,
                               final int idLeft, final int canvasY,
                               final int[] canvas, final int canvasWidth,
                               final int clipXStart, final int clipXEnd,
                               final int clipYStart, final int clipYEnd,
                               final int[] colors, final int colorLen,
                               final int transparentIndex) {
        if (canvasY < clipYStart || canvasY >= clipYEnd) return start + idWidth;
        final int rowOff = canvasY * canvasWidth + idLeft;
        for (int x = Math.max(0, clipXStart - idLeft), end = Math.min(count, clipXEnd - idLeft); x < end; x++) {
            final int ci = indexes[start + x] & 0xFF;
            if (ci != transparentIndex && ci < colorLen) canvas[rowOff + x] = colors[ci];
        }
        return start + idWidth;
    }

    // WALKS THE SUB-BLOCK CHAIN AT THE BUFFER POSITION PAST ITS TERMINATOR AND RETURNS ITS PAYLOAD SIZE, OR -1
    // WHEN THE CHAIN RUNS PAST THE BUFFER, LEAVING THE POSITION AT THE LIMIT
    private static int skipBlocks(final ByteBuffer buffer) {
        int total = 0;
        while (buffer.hasRemaining()) {
            final int size = buffer.get() & 0xFF;
            if (size == 0) return total;
            if (buffer.remaining() < size) break;
            buffer.position(buffer.position() + size);
            total += size;
        }
        buffer.position(buffer.limit());
        return -1;
    }

    // COPIES total PAYLOAD BYTES OF AN ALREADY WALKED SUB-BLOCK CHAIN STARTING AT from, DROPPING THE SIZE BYTES
    private static byte[] blocks(final ByteBuffer buffer, final int from, final int total) {
        final byte[] payload = new byte[total];
        for (int p = from, o = 0; o < total; ) {
            final int size = Math.min(buffer.get(p) & 0xFF, total - o);
            buffer.get(p + 1, payload, o, size);
            o += size;
            p += size + 1;
        }
        return payload;
    }

    // NESTED TYPES
    // ONE LOCATED FRAME: ITS CONTROL BLOCKS AND ITS LZW JOB (A READ-ONLY VIEW OF THE SUB-BLOCK CHAIN, THE MOST INDICES IT MAY
    // DECODE AND THE SCRATCH IT DECODES INTO), OR ONLY THE ERROR decode() THROWS FOR A FRAME THAT FAILED TO LOCATE
    private record Frame(GraphicExtension gce, ImageDescriptor id, ColorTable colors, int minCode, ByteBuffer chain, int capacity,
                         Scratch scratch, CodecException error) {}

    // LZW SCRATCH OF ONE FRAME: ITS INDICES AND WHERE EACH CODE'S STRING SITS IN THEM. THE READER RECYCLES IT ONCE THE FRAME
    // IS PAINTED, NEVER WHILE A SHARED THREAD MAY STILL DECODE INTO IT
    private static final class Scratch {
        private byte[] indices = new byte[0];
        private final int[] offset = new int[MAX_CODES];
        private final int[] length = new int[MAX_CODES];
    }
}
