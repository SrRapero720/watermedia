package org.watermedia.api.codecs.readers;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.common.Xmp;
import org.watermedia.api.codecs.common.png.ACTL;
import org.watermedia.api.codecs.common.png.BKGD;
import org.watermedia.api.codecs.common.png.CHRM;
import org.watermedia.api.codecs.common.png.CICP;
import org.watermedia.api.codecs.common.png.CLLI;
import org.watermedia.api.codecs.common.png.ColorType;
import org.watermedia.api.codecs.common.png.EXIF;
import org.watermedia.api.codecs.common.png.FCTL;
import org.watermedia.api.codecs.common.png.FDAT;
import org.watermedia.api.codecs.common.png.GAMA;
import org.watermedia.api.codecs.common.png.HIST;
import org.watermedia.api.codecs.common.png.ICCP;
import org.watermedia.api.codecs.common.png.IDAT;
import org.watermedia.api.codecs.common.png.IEND;
import org.watermedia.api.codecs.common.png.IHDR;
import org.watermedia.api.codecs.common.png.ITXT;
import org.watermedia.api.codecs.common.png.MDCV;
import org.watermedia.api.codecs.common.png.PHYS;
import org.watermedia.api.codecs.common.png.PLTE;
import org.watermedia.api.codecs.common.png.PngChunk;
import org.watermedia.api.codecs.common.png.SBIT;
import org.watermedia.api.codecs.common.png.SPLT;
import org.watermedia.api.codecs.common.png.SRGB;
import org.watermedia.api.codecs.common.png.TEXT;
import org.watermedia.api.codecs.common.png.TIME;
import org.watermedia.api.codecs.common.png.TRNS;
import org.watermedia.api.codecs.common.png.ZTXT;
import org.watermedia.api.util.MathUtil;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.api.codecs.common.Limits.MAX_DIM;
import static org.watermedia.api.codecs.common.Limits.MAX_PIXELS;
import static org.watermedia.api.codecs.common.png.BKGD.scaleTo8Bit;

/**
 * Streaming PNG / APNG reader following PNG Specification Third Edition (W3C Recommendation 24 June 2025).
 *
 * <p>Receives a {@link ByteBuffer} positioned immediately after the 8-byte PNG signature
 * (the signature is consumed by {@code CodecsAPI} before construction). The constructor reads
 * chunks until the first {@code IDAT} or {@code fcTL}, decoding header / palette / animation
 * control / metadata. Frames are located in stream order and their data inflates straight from
 * the source buffer, while a still image decodes on the calling thread and upcoming APNG frames
 * may decode ahead on the shared codec threads of {@link Lookahead}.
 *
 * @see <a href="https://www.w3.org/TR/png-3/">PNG Specification Third Edition</a>
 */
public final class PngReader extends ImageReader {
    private static final Marker IT = MarkerManager.getMarker(PngReader.class.getSimpleName());

    // SECURITY CAPS
    private static final int MAX_ANCILLARY_CHUNKS = 64;
    private static final long MAX_ANCILLARY_BYTES = 4L << 20;
    private static final int MAX_TEXT_ENTRIES = 256;
    private static final long MAX_TEXT_BYTES = 4L << 20;
    // INFLATE BATCH: ROW-SIZED CALLS KEEP ZLIB OFF ITS FAST PATH, AND EVERY CALL COPIES UP TO 32 KiB INTO ITS WINDOW
    private static final int STAGE_BYTES = 256 * 1_024;
    // DEFLATE'S BEST RATIO: A 258-BYTE MATCH COSTS 2 BITS AT LEAST (1-BIT LENGTH AND DISTANCE CODES), SO A BYTE INFLATES TO
    // 1032 AT MOST, AND BLOCK HEADERS, THE FIRST LITERAL AND THE CHECKSUM ONLY SPEND BITS: THE BOUND NEEDS NO SLACK
    private static final long MAX_INFLATE_RATIO = 1_032L;

    // THE iTXt KEYWORD THAT CARRIES AN XMP PACKET
    private static final String XMP_KEYWORD = "XML:com.adobe.xmp";

    // FILTER TYPES (FILTER METHOD 0)
    private static final int FILTER_NONE = 0;
    private static final int FILTER_SUB = 1;
    private static final int FILTER_UP = 2;
    private static final int FILTER_AVERAGE = 3;
    private static final int FILTER_PAETH = 4;

    // ADAM7 INTERLACING PASS PARAMETERS
    private static final int[] ADAM7_X_START = {0, 4, 0, 2, 0, 1, 0};
    private static final int[] ADAM7_Y_START = {0, 0, 4, 0, 2, 0, 1};
    private static final int[] ADAM7_X_STEP = {8, 8, 4, 4, 2, 2, 1};
    private static final int[] ADAM7_Y_STEP = {8, 8, 8, 4, 4, 2, 2};

    // GAMMA
    private static final float SRGB_GAMMA = 2.2f;
    private static final float DEFAULT_GAMMA = 2.2f;
    private static final float DISPLAY_GAMMA = 2.2f;

    // PARSED STATE
    private IHDR ihdr;
    private PLTE plte;
    private TRNS trns;
    private BKGD bkgd;
    private GAMA gamma;
    private SRGB srgb;
    private CICP cicp;
    private final Map<String, List<String>> texts = new HashMap<>();
    private final Map<String, List<String>> compressedTexts = new HashMap<>();
    private final Map<String, List<String>> internationalTexts = new HashMap<>();
    private final Map<String, List<byte[]>> ancillaryChunks = new HashMap<>();
    private final Map<String, int[]> suggestedPalettes = new HashMap<>();
    private final int[] gammaLUT;
    // METADATA BUDGETS, THE ONE-TIME SKIP WARNING AND metaMark, THE FURTHEST POSITION WHOSE ANCILLARY CHUNKS WERE HANDLED
    private int metaMark;
    private int ancillaryRetained;
    private long ancillaryBytes;
    private int textEntries;
    private long textBytes;
    private boolean iccRead;
    private boolean ancillaryWarned;
    private boolean fctlSeen;
    private final boolean started; // SET ONCE THE CONSTRUCTOR BUILT THE CANVAS: A LATER tRNS OR bKGD IS MISPLACED

    // STREAMING STATE
    private PngChunk pendingChunk; // THE fcTL THAT OPENS THE NEXT FRAME TO LOCATE
    private boolean atData; // THE NEXT FRAME OPENS WITH THE IDAT AT THE CURSOR (A STILL IMAGE)
    private boolean done; // TRUE ONCE IEND SEEN OR EOF REACHED
    private int animFrames; // fcTL-DRIVEN FRAMES LOCATED IN THIS PASS
    private int batch; // INFLATE BATCH OF THE LARGEST FRAME LOCATED SO FAR, AT MOST STAGE_BYTES
    private final LegacyImageData.Scan scan;

    // APNG LOOKAHEAD: THE FRAMES LOCATED AND OFFERED BUT NOT TAKEN YET (IN STREAM ORDER), THE SCRATCH NO FRAME HOLDS AND THE
    // LOCATE ERROR WAITING FOR THE CALL THAT REACHES ITS FRAME. close() MAY DISPOSE ON ANOTHER THREAD, SO THEY CHANGE ONLY
    // UNDER THE MONITOR OF located
    private final Lookahead<Frame, Frame> lookahead;
    private final ArrayDeque<Frame> located = new ArrayDeque<>();
    private final ArrayDeque<Scratch> free = new ArrayDeque<>();
    private IOException failure;
    private Scratch still; // CREATED AT THE FIRST STILL DECODE, SO A REJECTED STREAM NEVER ALLOCATES NATIVE STATE

    // RESET SNAPSHOT: STREAM STATE RIGHT AFTER CONSTRUCTION (FRAME 0 BOUNDARY)
    private final int resetPos;
    private final PngChunk resetChunk;
    private final boolean resetAtData;

    // CANVAS / OUTPUT (1-D ARGB INT BUFFERS), DROPPED BY dispose()
    private final int canvasWidth;
    private final int canvasHeight;
    private int[] outputBuffer; // COMPOSITED CANVAS (ARGB), STRIDE = canvasWidth
    private int[] previousBuffer; // PACKED SNAPSHOT OF THE FRAME RECTANGLE FOR DISPOSE_OP_PREVIOUS
    private ByteBuffer directOut; // BGRA RESULT, REUSED
    private IntBuffer directOutInts;
    // WHAT THE NEXT HAND-OFF REFRESHES BESIDE ITS FRAME: THE WHOLE CANVAS AFTER CONSTRUCTION AND rewind(), ELSE THE
    // RECTANGLE THE LAST DISPOSAL CHANGED (EMPTY WHEN NOTHING WAS DISPOSED)
    private boolean fullWrite = true;
    private int disposedX;
    private int disposedY;
    private int disposedW;
    private int disposedH;

    // CRC OF THE CHUNKS THE LOCATOR READS, OVER ITS OWN VIEW OF THE SOURCE
    private final ByteBuffer crcView;
    private final CRC32 crc = new CRC32();

    // PRECOMPUTED HOT-PATH INVARIANTS (COMPUTED IN THE CONSTRUCTOR)
    private final ColorType colorType;
    private final int depth;
    private final int bytesPerPixel;
    private int[] indexedARGB; // 256-ENTRY PALETTE LUT (ARGB WITH tRNS ALPHA BAKED IN)
    private int trnsR8 = -1, trnsG8 = -1, trnsB8 = -1, trnsGray8 = -1;

    public PngReader(final ByteBuffer data) throws IOException { this(data, null); }

    public PngReader(final ByteBuffer data, final PixelFormat requestedFormat) throws IOException {
        super(data, requestedFormat);
        this.data.order(ByteOrder.BIG_ENDIAN);
        this.crcView = this.data.duplicate();
        this.scan = this.scan(this.data.duplicate().order(ByteOrder.BIG_ENDIAN));

        this.parseUntilFirstFrame();
        if (this.ihdr == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_MISSING) + "Failed to read the PNG stream due to missing IHDR chunk");
        // AN IDAT AHEAD OF THE FIRST fcTL IS THE DEFAULT IMAGE OF AN ANIMATION, NOT ONE OF ITS FRAMES
        if (this.fctlSeen && this.atData) this.skipDefaultImage();
        // FAIL BEFORE THE CANVAS IS ALLOCATED: A STREAM THAT REACHES IEND OR EOF WITHOUT IDAT/fcTL HAS
        // NO FRAME TO DECODE, SO PAYING FOR THE BUFFERS FIRST WOULD ONLY BE A FREE ALLOCATION FOR AN ATTACKER
        if (this.pendingChunk == null && !this.atData) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IDAT_MISSING) + "Failed to read the PNG stream due to missing IDAT");

        // SNAPSHOT THE FRAME-0 BOUNDARY SO reset() CAN REPLAY WITHOUT RE-PARSING THE HEADER
        this.resetPos = this.data.position();
        this.resetChunk = this.pendingChunk;
        this.resetAtData = this.atData;
        this.metaMark = this.resetPos;

        this.gammaLUT = buildGammaLUT(this.gamma, this.srgb, this.cicp);
        this.canvasWidth = this.ihdr.width();
        this.canvasHeight = this.ihdr.height();
        this.colorType = ColorType.of(this.ihdr.colorType());
        this.depth = this.ihdr.depth();
        this.bytesPerPixel = this.ihdr.bytesPerPixel();

        // VALIDATE INDEXED bKGD AGAINST THE PALETTE BEFORE THE CANVAS EXISTS AND BEFORE ANY background() LOOKUP (PLTE.color IS UNCHECKED)
        if (this.bkgd != null && this.bkgd.isIndexed()) {
            if (this.plte == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_BKGD_NO_PLTE) + "Failed to read bKGD due to indexed color without PLTE");
            if (this.bkgd.paletteIndex() >= this.plte.size())
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_BKGD_INDEX_RANGE) + "Failed to read bKGD due to palette index out of range: " + this.bkgd.paletteIndex() + " (palette size " + this.plte.size() + ")");
        }

        // tRNS KEYS SCALED TO 8 BITS FOR THE DEPTH-8 ROW WRITERS, WHILE INDEXED IMAGES BAKE tRNS INTO THE PALETTE LUT
        // AND THE ALPHA COLOUR TYPES IGNORE IT
        if (this.trns != null && this.colorType == ColorType.GREYSCALE) this.trnsGray8 = scaleTo8Bit(this.trns.gray(), this.depth);
        if (this.trns != null && this.colorType == ColorType.TRUECOLOR) {
            this.trnsR8 = scaleTo8Bit(this.trns.red(), this.depth);
            this.trnsG8 = scaleTo8Bit(this.trns.green(), this.depth);
            this.trnsB8 = scaleTo8Bit(this.trns.blue(), this.depth);
        }
        if (this.colorType == ColorType.INDEXED && this.plte != null) {
            final int[] palette = this.plte.colors();
            this.indexedARGB = new int[256];
            for (int i = 0; i < 256; i++) {
                final int rgb = (i < palette.length) ? palette[i] : 0;
                final int alpha = (this.trns != null) ? this.trns.alpha(i) : 255;
                this.indexedARGB[i] = (alpha << 24) | (rgb & 0x00FFFFFF);
            }
        }
        // THE JOB DECODES ITS FRAME INTO ITS SCRATCH ON ANY THREAD, TOUCHING NOTHING ELSE OF THE READER THAT CAN CHANGE
        this.lookahead = new Lookahead<>(Lookahead.depth(4L * this.canvasWidth * this.canvasHeight), frame -> {
            this.inflateFrame(frame, frame.scratch().pixels);
            return frame;
        });
        this.started = true;
    }

    @Override public int width() { return this.ihdr.width(); }
    @Override public int height() { return this.ihdr.height(); }
    @Override public LegacyImageData.Scan scan() { return this.scan; }

    // INTERNAL API
    @Override protected PixelFormat decodedFormat() { return PixelFormat.BGRA; }

    @Override
    protected boolean hasMore() {
        return !this.located.isEmpty() || this.failure != null || (!this.done && (this.pendingChunk != null || this.atData));
    }

    @Override
    protected ByteBuffer decode() throws IOException {
        final FCTL fctl;
        if (this.atData) {
            // A STILL IMAGE DECODES STRAIGHT INTO THE CANVAS ITS LOCATE ALLOCATED, ON THIS THREAD
            final Frame frame = this.locate();
            this.inflateFrame(frame, this.outputBuffer);
            fctl = null;
        } else {
            // close() MAY DISPOSE ON ANOTHER THREAD: THE LOOKAHEAD, ITS FRAMES AND THE FREE SCRATCH CHANGE ONLY UNDER THIS MONITOR
            synchronized (this.located) {
                // LOCATE THE FRAME DUE NOW AND THE ONES AHEAD IN STREAM ORDER: A LOCATE ERROR WAITS FOR THE CALL THAT REACHES ITS FRAME
                while (this.failure == null && this.pendingChunk != null && this.lookahead.wants()) {
                    try {
                        final Frame frame = this.locate();
                        this.located.addLast(frame);
                        this.lookahead.offer(frame);
                    } catch (final IOException e) {
                        this.failure = e;
                    }
                }
                if (this.located.isEmpty() && this.failure != null) {
                    final IOException refusal = this.failure;
                    this.failure = null;
                    throw refusal;
                }

                // THE LOOKAHEAD HANDS BACK ITS OLDEST FRAME, THE HEAD OF located. AFTER A close() FROM ANOTHER THREAD BOTH ARE EMPTY
                // AND take() FAILS AS A STATE ERROR
                final Frame frame = this.located.pollFirst();
                try {
                    this.lookahead.take();
                } catch (final CodecException e) {
                    // A FRAME THAT FAILS ENDS THE PASS AS A SERIAL DECODE DOES: THE FRAMES LOCATED BEHIND IT ARE DROPPED
                    this.free.addFirst(frame.scratch());
                    this.drop();
                    this.pendingChunk = null;
                    this.failure = null;
                    throw e;
                }

                // SNAPSHOT FOR DISPOSE_OP_PREVIOUS AND BLEND ONTO THE CANVAS, WHICH LEAVES THE FRAME'S SCRATCH FREE AGAIN
                fctl = frame.fctl();
                if ((fctl.dispose() & 0xFF) == FCTL.DISPOSE_OP_PREVIOUS)
                    this.previousBuffer = Canvas.save(this.outputBuffer, this.previousBuffer, this.canvasWidth, this.canvasHeight,
                            fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
                this.applyBlendOp(this.outputBuffer, frame.scratch().pixels, fctl);
                this.free.addFirst(frame.scratch());
            }
        }

        // AN ANIMATION OF ONE FRAME IS A STILL IMAGE: ITS fcTL DELAY TIMES NOTHING
        this.delayMs = fctl != null && this.scan.frameCount() > 1 ? Limits.delay(fctl.delayMs()) : 0L;
        // THE HAND-OFF REFRESHES ONLY THE RECTANGLES THE PREVIOUS DISPOSAL AND THIS FRAME CHANGED, EACH ON ITS OWN, SO TWO
        // DISTANT RECTANGLES NEVER COST THE CANVAS BETWEEN THEM
        if (fctl == null || this.fullWrite) {
            Canvas.write(this.outputBuffer, this.canvasWidth, this.canvasHeight, 0, 0, this.canvasWidth, this.canvasHeight, this.directOutInts, this.directOut);
            this.changed(0, 0, this.canvasWidth, this.canvasHeight);
        } else {
            Canvas.write(this.outputBuffer, this.canvasWidth, this.canvasHeight, this.disposedX, this.disposedY, this.disposedW, this.disposedH,
                    this.directOutInts, this.directOut);
            Canvas.write(this.outputBuffer, this.canvasWidth, this.canvasHeight, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height(),
                    this.directOutInts, this.directOut);
            this.changed(this.disposedX, this.disposedY, this.disposedW, this.disposedH);
            this.changed(fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
        }
        this.fullWrite = false;
        if (fctl != null) this.applyDispose(fctl);
        return this.directOut;
    }

    @Override
    protected boolean rewind() {
        synchronized (this.located) {
            this.drop();
            this.failure = null;
        }
        this.data.position(this.resetPos);
        this.pendingChunk = this.resetChunk;
        this.atData = this.resetAtData;
        this.done = false;
        this.animFrames = 0;
        // RE-INIT THE CANVAS EXACTLY AS ITS ALLOCATION LEAVES IT (BKGD COLOR OR TRANSPARENT) AND HAND OFF ALL OF IT. THE
        // FRAME PIXELS AND previousBuffer NEED NO CLEARING BECAUSE EACH FRAME FULLY WRITES THE REGIONS IT LATER READS. ONE
        // READ OF THE CANVAS, WHICH A RACING close() MAY DROP
        this.fullWrite = true;
        final int[] canvas = this.outputBuffer;
        if (canvas != null) Arrays.fill(canvas, this.bkgd != null ? this.background() : 0);
        return true;
    }

    @Override
    protected void dispose() {
        // ONCE THE LOOKAHEAD IS CLOSED NO JOB RUNS ANY MORE, SO EVERY INFLATER ENDS HERE
        synchronized (this.located) {
            this.lookahead.close();
            this.drop();
            for (final Scratch scratch: this.free) scratch.inflater.end();
            this.free.clear();
            if (this.still != null) this.still.inflater.end();
            this.still = null;
        }
        // A CALLER STILL HOLDING THE CLOSED READER KEEPS NO CANVAS, SNAPSHOT OR SCRATCH ALIVE
        this.outputBuffer = null;
        this.previousBuffer = null;
        this.directOut = null;
        this.directOutInts = null;
    }

    // LOOKAHEAD
    // FORGETS THE FRAMES LOCATED AHEAD, UNDER THE MONITOR OF located. CLEARING THE LOOKAHEAD WAITS FOR THE JOBS STILL RUNNING
    // (ONE BOUNDED FRAME DECODE AT MOST), SO NO JOB READS THE SOURCE AFTERWARDS AND EVERY SCRATCH IS FREE AGAIN
    private void drop() {
        this.lookahead.clear();
        for (final Frame frame: this.located) this.free.addFirst(frame.scratch());
        this.located.clear();
    }

    // CHUNKS
    // NEXT CHUNK, OR NULL AT EOF. A CRC MISMATCH FAILS THE DECODE WHEN codecs.png.failOnCorruptedData IS SET
    private PngChunk nextChunk() throws IOException {
        final int start = this.data.position();
        final PngChunk c;
        try { c = PngChunk.read(this.data); }
        catch (final EOFException eof) { return null; }
        if (WaterMediaConfig.codecs.png.failOnCorruptedData) checkCrc(this.crc, this.crcView, start, c.length(), c.type());
        return c;
    }

    // TYPE OF THE WHOLE IDAT OR fdAT AT THE CURSOR, ELSE 0: ANY OTHER CHUNK, OR A BROKEN ENVELOPE THAT PngChunk.read REPORTS
    private int dataAhead() {
        final int at = this.data.position();
        if (this.data.limit() - at < 12) return 0;
        final int length = this.data.getInt(at);
        final int type = this.data.getInt(at + 4);
        if ((type != IDAT.SIGNATURE && type != FDAT.SIGNATURE) || length < 0 || this.data.limit() - at - 12 < length) return 0;
        return type;
    }

    // THE LOCATOR, ON THE READER THREAD IN STREAM ORDER: OPENS THE NEXT FRAME WITH THE PENDING fcTL OR THE IDAT OF A STILL IMAGE,
    // CHECKS ITS fcTL, WALKS ITS CHUNKS UP TO THE NEXT fcTL, IEND OR EOF HANDLING THE METADATA ON THE WAY, AND REFUSES IT WHEN ITS
    // DATA IS MISSING OR TOO SHORT FOR ITS ROWS. ITS JOB CHECKS AND INFLATES THE DATA LATER
    private Frame locate() throws IOException {
        final PngChunk opening = this.pendingChunk;
        this.pendingChunk = null;
        this.atData = false;
        final FCTL fctl = opening != null ? FCTL.convert(opening) : null;

        // CHECK THE FRAME BEFORE ANY OF ITS DATA IS READ: UNCHECKED fcTL FIELDS OTHERWISE DRIVE
        // OUT-OF-BOUNDS WRITES IN THE ROW WRITERS, THE BLEND AND THE DISPOSAL
        if (fctl != null) {
            try {
                fctl.validate(this.canvasWidth, this.canvasHeight);
            } catch (final CodecException e) {
                this.done = true;
                throw e;
            }
            // THE FRAME COUNT WAS RECONCILED AGAINST THE fcTL RECORDS IN scan(): acTL num_frames ALONE IS
            // ATTACKER-CONTROLLED, AND A STREAM CARRYING MORE FRAMES THAN IT DECLARES IS AN ANIMATION BOMB.
            // ONLY fcTL-DRIVEN FRAMES COUNT: A LEADING IDAT DEFAULT IMAGE IS NOT PART OF THE ANIMATION.
            if (++this.animFrames > this.scan.frameCount()) {
                this.done = true;
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_APNG_FRAME_COUNT) + "Failed to decode the APNG frame, it declares " + this.scan.frameCount()
                        + " frames but the stream carries more");
            }
            if (this.animFrames > Limits.MAX_FRAMES) {
                this.done = true;
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_FRAME_LIMIT) + "Failed to decode the APNG frame due to frame count over the limit: " + this.animFrames
                        + " (max " + Limits.MAX_FRAMES + ")");
            }
        }

        // WALK THE FRAME'S CHUNKS, SUMMING ITS IDAT/fdAT PAYLOADS. THE FRAME ENDS WHERE ITS BOUNDARY CHUNK STARTS
        final int start = this.data.position();
        int end;
        long compressed = 0L;
        while (true) {
            end = this.data.position();
            final int type = this.dataAhead();
            if (type != 0) {
                final int length = this.data.getInt(end);
                // AN fdAT CARRIES ITS SEQUENCE NUMBER AHEAD OF THE DEFLATE DATA
                final int skip = type == FDAT.SIGNATURE ? 4 : 0;
                if (length < skip) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_FDAT_TRUNCATED) + "Failed to read fdAT due to truncated data");
                compressed += length - skip;
                this.data.position(end + 12 + length);
                continue;
            }
            final PngChunk c = this.nextChunk();
            if (c == null || c.type() == IEND.SIGNATURE) {
                this.done = true;
                break;
            }
            if (c.type() == FCTL.SIGNATURE) {
                this.pendingChunk = c;
                break;
            }
            // MID-STREAM METADATA OR UNKNOWN ANCILLARY, WHILE A REPLAY AFTER rewind() ALREADY HANDLED EVERYTHING BEHIND THE MARK
            if (this.data.position() > this.metaMark) {
                this.metaMark = this.data.position();
                this.handleAncillary(c);
            }
        }
        // A FRAME WITHOUT IDAT/fdAT DATA IS MALFORMED: TERMINATE AND FAIL FAST INSTEAD OF SKIPPING IT
        if (compressed == 0L) {
            this.done = true;
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_FRAME_NO_DATA) + "Failed to decode the PNG frame due to missing compressed data");
        }

        // THE FILTERED ROWS OF EVERY PASS MUST FIT WHAT THE DATA CAN INFLATE TO: A FEW BYTES DECLARING A HUGE FRAME ARE REFUSED
        // BEFORE THE CANVAS OR ANY SCRATCH EXISTS
        final int width = fctl != null ? fctl.width() : this.canvasWidth;
        final int height = fctl != null ? fctl.height() : this.canvasHeight;
        long filtered = 0L;
        if (this.ihdr.interlace() == 0) {
            filtered = (long) (this.scanlineBytes(width) + 1) * height;
        } else {
            for (int pass = 0; pass < 7; pass++) {
                final int pw = passDimension(width, ADAM7_X_START[pass], ADAM7_X_STEP[pass]);
                final int ph = passDimension(height, ADAM7_Y_START[pass], ADAM7_Y_STEP[pass]);
                if (pw > 0 && ph > 0) filtered += (long) (this.scanlineBytes(pw) + 1) * ph;
            }
        }
        if (filtered > MAX_INFLATE_RATIO * compressed) {
            this.done = true;
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_FRAME_CORRUPTED) + "Failed to decode the PNG frame due to corrupted data: " + compressed
                    + " compressed bytes cannot inflate to " + filtered + " bytes");
        }

        // THE INFLATE BATCH GROWS WITH THE LARGEST FRAME SO FAR AS ONE SHARED STAGE DID, SO A BROKEN STREAM FAILS ON THE SAME
        // BYTE, WHILE A SMALL ICON NEVER PAYS FOR THE WHOLE BATCH
        this.batch = (int) Math.max(this.batch, Math.min(STAGE_BYTES, (long) (this.scanlineBytes(width) + 1) * height + 1));
        // THE CANVAS WAITS FOR THE FIRST FRAME THAT PASSED THESE CHECKS, SO A READER OPENED FOR ITS HEADER OR METADATA COSTS
        // NOTHING. IT STARTS AS THE bKGD COLOUR, OR TRANSPARENT FROM ITS ZERO INIT
        if (this.outputBuffer == null) {
            this.outputBuffer = new int[this.canvasWidth * this.canvasHeight];
            this.directOut = ByteBuffer.allocateDirect(this.outputBuffer.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            this.directOutInts = this.directOut.asIntBuffer();
            if (this.bkgd != null) Arrays.fill(this.outputBuffer, this.background());
        }

        // A STILL IMAGE KEEPS ITS OWN SCRATCH AND DECODES INTO THE CANVAS, AN APNG FRAME TAKES ONE FROM THE FREE LIST AND
        // DECODES INTO ITS PIXELS
        final Scratch scratch;
        if (fctl == null) {
            if (this.still == null) this.still = new Scratch(this.data);
            scratch = this.still;
        } else {
            scratch = this.free.isEmpty() ? new Scratch(this.data) : this.free.removeFirst();
            if (scratch.pixels.length < width * height) scratch.pixels = new int[width * height];
        }
        return new Frame(fctl, width, height, start, end, filtered, this.batch, WaterMediaConfig.codecs.png.failOnCorruptedData, scratch);
    }

    // STEPS OVER THE DEFAULT IMAGE'S IDAT CHUNKS (CRC ONLY, NEVER COPIED OR INFLATED) UP TO THE FIRST fcTL, HANDLING THE METADATA IN BETWEEN
    private void skipDefaultImage() throws IOException {
        this.atData = false;
        while (true) {
            if (this.dataAhead() == IDAT.SIGNATURE) {
                final int start = this.data.position();
                final int length = this.data.getInt(start);
                if (WaterMediaConfig.codecs.png.failOnCorruptedData) checkCrc(this.crc, this.crcView, start, length, IDAT.SIGNATURE);
                this.data.position(start + 12 + length);
                continue;
            }
            final PngChunk c = this.nextChunk();
            if (c == null || c.type() == IEND.SIGNATURE) {
                this.done = true;
                return;
            }
            if (c.type() == FCTL.SIGNATURE) {
                this.pendingChunk = c;
                return;
            }
            this.handleAncillary(c);
        }
    }

    // PARSE CHUNKS UNTIL THE FIRST IDAT (LEFT AT THE CURSOR) OR fcTL (KEPT PENDING), OR SETS done
    private void parseUntilFirstFrame() throws IOException {
        while (true) {
            if (this.dataAhead() == IDAT.SIGNATURE) {
                this.atData = true;
                return;
            }
            final PngChunk c = this.nextChunk();
            if (c == null) {
                this.done = true;
                return;
            }

            final int t = c.type();
            if (t == IHDR.SIGNATURE) {
                this.ihdr = IHDR.convert(c);
                this.validateIHDR(this.ihdr);
            } else if (t == PLTE.SIGNATURE) {
                this.plte = PLTE.convert(c);
            } else if (t == FCTL.SIGNATURE) {
                this.pendingChunk = c;
                return;
            } else if (t == IEND.SIGNATURE) {
                this.done = true;
                return;
            } else {
                this.handleAncillary(c);
            }
        }
    }

    private void validateIHDR(final IHDR ihdr) throws CodecException {
        if (ihdr.width() <= 0 || ihdr.height() <= 0)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_DIMENSIONS) + "Failed to validate IHDR due to invalid image dimensions: " + ihdr.width() + "x" + ihdr.height());
        // CAP DIMENSIONS: 24-BIT-ISH RAW IHDR FIELDS OTHERWISE OVERFLOW width*height*4 INT MATH AND
        // ALLOW MULTI-GB ALLOCATIONS FROM A TINY HEADER
        if (ihdr.width() > MAX_DIM || ihdr.height() > MAX_DIM)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_DIM_BIG) + "Failed to validate IHDR due to dimensions too big: " + ihdr.width() + "x" + ihdr.height() + " (max " + MAX_DIM + ")");
        // THE PER-AXIS CAP IS ONLY A CHEAP PRE-FILTER: 16384x16384 STILL MULTIPLIES OUT TO A 2 GB CANVAS
        // (int[] + DIRECT BUFFER + APNG FRAME/PREVIOUS BUFFERS), SO THE PRODUCT IS THE REAL BOUND. long
        // MATH BECAUSE THE int PRODUCT WRAPS NEGATIVE WELL BEFORE THE LIMIT IS REACHED.
        if ((long) ihdr.width() * ihdr.height() > MAX_PIXELS)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_CANVAS_BIG) + "Failed to validate IHDR due to canvas too big: " + ihdr.width() + "x" + ihdr.height()
                    + " (max " + MAX_PIXELS + " pixels)");
        // ColorType.of THROWS IllegalArgumentException ON AN UNKNOWN TYPE, BUT A BAD HEADER IS A CodecException
        final int colorTypeByte = ihdr.colorType();
        if (colorTypeByte < 0 || colorTypeByte > 6) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_COLOR_TYPE) + "Failed to validate IHDR due to unknown color type: " + colorTypeByte);
        final ColorType colorType = ColorType.of(colorTypeByte);
        final int depth = ihdr.depth();
        switch (colorType) {
            case GREYSCALE -> {
                if (depth != 1 && depth != 2 && depth != 4 && depth != 8 && depth != 16)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_DEPTH_GREY) + "Failed to validate IHDR due to invalid bit depth " + depth + " for greyscale");
            }
            case TRUECOLOR, GREYSCALE_ALPHA, TRUECOLOR_ALPHA -> {
                if (depth != 8 && depth != 16)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_DEPTH_COLOR) + "Failed to validate IHDR due to invalid bit depth " + depth + " for color type " + colorType);
            }
            case INDEXED -> {
                if (depth != 1 && depth != 2 && depth != 4 && depth != 8)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_DEPTH_INDEXED) + "Failed to validate IHDR due to invalid bit depth " + depth + " for indexed-color");
            }
            case FORBIDDEN_1, FORBIDDEN_5 -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_FORBIDDEN) + "Failed to validate IHDR due to forbidden color type: " + ihdr.colorType());
        }
        if (ihdr.compression() != 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_COMPRESSION) + "Failed to validate IHDR due to unknown compression method: " + ihdr.compression());
        if (ihdr.filter() != 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_FILTER) + "Failed to validate IHDR due to unknown filter method: " + ihdr.filter());
        if (ihdr.interlace() != 0 && ihdr.interlace() != 1) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_IHDR_INTERLACE) + "Failed to validate IHDR due to unknown interlace method: " + ihdr.interlace());
    }

    // ANCILLARY CHUNKS NEVER FAIL A DECODE: A MALFORMED OR OVER-BUDGET ONE IS SKIPPED AND THE FIRST SKIP IS LOGGED ONCE PER READER.
    // AN UNKNOWN CRITICAL CHUNK IS A FEATURE THIS DECODER LACKS, NOT A BROKEN FILE
    private void handleAncillary(final PngChunk c) throws IOException {
        final int t = c.type();
        if (t == IHDR.SIGNATURE || t == PLTE.SIGNATURE || t == IDAT.SIGNATURE || t == IEND.SIGNATURE)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_CHUNK_MISPLACED) + "Failed to read the chunk due to misplaced critical chunk: " + c.typeName());
        if (c.isCritical()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_PNGREADER_CHUNK_UNKNOWN) + "Failed to read the chunk due to unknown critical chunk: " + c.typeName());
        try { this.storeAncillary(c); }
        catch (final IOException | RuntimeException failure) {
            if (this.ancillaryWarned) return;
            this.ancillaryWarned = true;
            LOGGER.warn(IT, "Skipping malformed {} chunk, later skipped chunks are not logged", c.typeName(), failure);
        }
    }

    // PUBLISHES EVERY ANCILLARY VALUE AS A JDK TYPE, SO A HOST THAT CANNOT SEE THE CHUNK RECORDS STILL READS IT.
    // EVERY PATH THAT RETAINS OR INFLATES IS CHARGED TO A BUDGET BEFORE THE WORK
    private void storeAncillary(final PngChunk c) throws IOException {
        final int t = c.type();
        if (t == TRNS.SIGNATURE) {
            // tRNS AND bKGD PRECEDE THE FIRST IDAT: THE CONSTRUCTOR BUILDS THE PALETTE LUT, THE KEYS AND THE CANVAS FROM THEM ONCE
            if (!this.started) this.trns = TRNS.convert(c, this.ihdr.colorType());
        } else if (t == BKGD.SIGNATURE) {
            if (!this.started && WaterMediaConfig.codecs.png.useBKGDChunk) this.bkgd = BKGD.convert(c, this.ihdr.colorType());
        } else if (t == ACTL.SIGNATURE) {
            ACTL.convert(c); // VALIDATION ONLY: scan() ALREADY READ THE ANIMATION CONTROL
        } else if (t == GAMA.SIGNATURE) {
            this.gamma = GAMA.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_GAMMA, this.gamma.gamma() / 100_000.0);
        } else if (t == CHRM.SIGNATURE) {
            final CHRM chrm = CHRM.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_CHROMATICITIES, new double[] {
                    chrm.whiteX() / 100_000.0, chrm.whiteY() / 100_000.0, chrm.redX() / 100_000.0, chrm.redY() / 100_000.0,
                    chrm.greenX() / 100_000.0, chrm.greenY() / 100_000.0, chrm.blueX() / 100_000.0, chrm.blueY() / 100_000.0 });
        } else if (t == SRGB.SIGNATURE) {
            this.srgb = SRGB.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_SRGB, this.srgb.renderingIntent());
        } else if (t == ICCP.SIGNATURE) {
            // THE SPEC ALLOWS ONE PROFILE: ONLY THE FIRST ONE INFLATES, EVEN WHEN IT FAILS
            if (this.iccRead) {
                this.skip(c);
            } else {
                this.iccRead = true;
                this.metadata.put(CodecsAPI.METAKEY_ICC_PROFILE, ICCP.convert(c).profile());
            }
        } else if (t == SBIT.SIGNATURE) {
            final SBIT sbit = SBIT.convert(c, this.ihdr.colorType());
            this.metadata.put(CodecsAPI.PNG_METAKEY_SIGNIFICANT_BITS, switch (this.ihdr.colorType()) {
                case 0 -> new int[] { sbit.gray() };
                case 4 -> new int[] { sbit.gray(), sbit.alpha() };
                case 6 -> new int[] { sbit.red(), sbit.green(), sbit.blue(), sbit.alpha() };
                default -> new int[] { sbit.red(), sbit.green(), sbit.blue() };
            });
        } else if (t == CICP.SIGNATURE) {
            this.cicp = CICP.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_CICP, new int[] {
                    this.cicp.colorPrimaries(), this.cicp.transferFunction(), this.cicp.matrixCoefficients(), this.cicp.videoFullRangeFlag() });
        } else if (t == MDCV.SIGNATURE) {
            // CHROMATICITIES COME IN UNITS OF 0.00002, LUMINANCE IN UNITS OF 0.0001 cd/m²
            final MDCV mdcv = MDCV.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_MASTERING_DISPLAY_COLOR_VOLUME, new double[] {
                    mdcv.redX() / 50_000.0, mdcv.redY() / 50_000.0, mdcv.greenX() / 50_000.0, mdcv.greenY() / 50_000.0,
                    mdcv.blueX() / 50_000.0, mdcv.blueY() / 50_000.0, mdcv.whiteX() / 50_000.0, mdcv.whiteY() / 50_000.0,
                    mdcv.maxLuminance() / 10_000.0, mdcv.minLuminance() / 10_000.0 });
        } else if (t == CLLI.SIGNATURE) {
            final CLLI clli = CLLI.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_CONTENT_LIGHT_LEVEL, new double[] {
                    clli.maxContentLightLevel() / 10_000.0, clli.maxFrameAverageLightLevel() / 10_000.0 });
        } else if (t == TEXT.SIGNATURE) {
            final TEXT text = TEXT.convert(c);
            if (this.textEntries >= MAX_TEXT_ENTRIES || this.textBytes + text.text().length() > MAX_TEXT_BYTES) {
                this.skip(c);
            } else {
                this.textEntries++;
                this.textBytes += text.text().length();
                this.storePngText(this.texts, CodecsAPI.PNG_METAKEY_TEXT, text.keyword(), text.text());
            }
        } else if (t == ZTXT.SIGNATURE) {
            // COMPRESSED TEXT INFLATES ONLY WITHIN THE REMAINING TEXT BUDGET, AND NOTHING INFLATES ONCE IT IS SPENT
            final int budget = (int) Math.max(0L, Math.min(ZTXT.MAX_DECOMPRESSED_BYTES, MAX_TEXT_BYTES - this.textBytes));
            if (this.textEntries >= MAX_TEXT_ENTRIES || budget == 0) {
                this.skip(c);
            } else {
                final ZTXT text = ZTXT.convert(c);
                final String value;
                try { value = text.text(budget); }
                catch (final CodecException failure) {
                    // A FAILED INFLATE STILL SPENDS WHAT IT WAS ALLOWED, SO A RUN OF BOMBS INFLATES THE BUDGET ONLY ONCE
                    this.textBytes += budget;
                    throw failure;
                }
                // WHAT INFLATED IS SPENT EVEN WHEN NOTHING IS KEPT, SO BLANK TEXT CANNOT INFLATE THE BUDGET OVER AND OVER
                this.textEntries++;
                this.textBytes += value.length();
                this.storePngText(this.compressedTexts, CodecsAPI.PNG_METAKEY_COMPRESSED_TEXT, text.keyword(), value);
            }
        } else if (t == ITXT.SIGNATURE) {
            final long remaining = MAX_TEXT_BYTES - this.textBytes;
            if (this.textEntries >= MAX_TEXT_ENTRIES || remaining <= 0) {
                this.skip(c);
            } else {
                final ITXT text = ITXT.convert(c);
                final int budget = (int) Math.min(ITXT.MAX_DECOMPRESSED_BYTES, remaining);
                final String value;
                try { value = text.text(budget); }
                catch (final CodecException failure) {
                    this.textBytes += budget;
                    throw failure;
                }
                // SPENT AS SOON AS IT IS READ, LIKE zTXt. AN UNCOMPRESSED VALUE IS NOT BOUNDED BY THE INFLATE BUDGET, SO A
                // LONGER ONE IS DROPPED
                this.textEntries++;
                this.textBytes += value.length();
                if (value.length() > remaining) {
                    this.skip(c);
                } else if (!XMP_KEYWORD.equals(text.keyword())) {
                    this.storePngText(this.internationalTexts, CodecsAPI.PNG_METAKEY_INTERNATIONAL_TEXT, text.keyword(), value);
                } else {
                    // THE XMP PACKET TRAVELS AS iTXt AND COUNTS AS TEXT: PUBLISHED RAW AND MINED FOR THE NORMALIZED FIELDS LIKE JPEG AND WEBP DO
                    final byte[] packet = value.getBytes(StandardCharsets.UTF_8);
                    this.metadata.put(CodecsAPI.METAKEY_XMP, packet);
                    Xmp.read(this.metadata, packet);
                }
            }
        } else if (t == PHYS.SIGNATURE) {
            final PHYS phys = PHYS.convert(c);
            this.metadata.put(CodecsAPI.PNG_METAKEY_PHYSICAL_PIXEL_DIMENSIONS, new long[] { phys.pixelsPerUnitX(), phys.pixelsPerUnitY(), phys.unit() });
        } else if (t == HIST.SIGNATURE) {
            if (this.plte == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_HIST_NO_PLTE) + "Failed to read hIST due to missing PLTE before it");
            this.metadata.put(CodecsAPI.PNG_METAKEY_HISTOGRAM, HIST.convert(c, this.plte.size()).frequencies());
        } else if (t == SPLT.SIGNATURE) {
            // CHARGED AT THE SIZE IT EXPANDS TO: FIVE INTS FOR EVERY 6-BYTE ENTRY
            if (this.charge(c, c.data().length * 10L / 3)) {
                final SPLT splt = SPLT.convert(c);
                final int[] flat = new int[splt.entries().length * 5];
                for (int i = 0; i < splt.entries().length; i++) {
                    final SPLT.SPLTEntry entry = splt.entries()[i];
                    flat[i * 5] = entry.red();
                    flat[i * 5 + 1] = entry.green();
                    flat[i * 5 + 2] = entry.blue();
                    flat[i * 5 + 3] = entry.alpha();
                    flat[i * 5 + 4] = entry.frequency();
                }
                this.suggestedPalettes.put(splt.paletteName(), flat);
                this.metadata.put(CodecsAPI.PNG_METAKEY_SUGGESTED_PALETTES, Collections.unmodifiableMap(this.suggestedPalettes));
            }
        } else if (t == EXIF.SIGNATURE) {
            if (this.charge(c, c.data().length)) this.metadata.put(CodecsAPI.METAKEY_EXIF, EXIF.convert(c).data());
        } else if (t == TIME.SIGNATURE) {
            // A LEAP SECOND (60) IS LEGAL IN PNG: THE CLAMPED CONVERSION KEEPS IT AS :59
            this.metadata.put(CodecsAPI.PNG_METAKEY_LAST_MODIFIED_TIME, TIME.convert(c).toLocalDateTime());
        } else if (this.charge(c, c.data().length)) {
            // UNKNOWN ANCILLARY CHUNKS ARE RETAINED FOR THE CONSUMER UP TO A BUDGET, BEHIND AN UNMODIFIABLE VIEW
            this.ancillaryChunks.computeIfAbsent(c.typeName(), ignored -> new ArrayList<>()).add(c.data().clone());
            this.metadata.put(CodecsAPI.PNG_METAKEY_ANCILLARY_CHUNK, Collections.unmodifiableMap(this.ancillaryChunks));
        }
    }

    // KEEPS ONE TEXT ENTRY THE CALLER ALREADY CHARGED, DROPPING A BLANK KEYWORD OR VALUE
    private void storePngText(final Map<String, List<String>> target, final String key, final String keyword, final String value) {
        if (keyword == null || keyword.isBlank() || value == null || value.isBlank()) return;
        target.computeIfAbsent(keyword, ignored -> new ArrayList<>()).add(value);
        // PUBLISH AN UNMODIFIABLE VIEW SO A CONSUMER CANNOT MUTATE THE READER'S INTERNAL TEXT MAP
        this.metadata.put(key, Collections.unmodifiableMap(target));
        switch (keyword) {
            case TEXT.KEYWORD_TITLE -> this.metadata.title(value);
            case TEXT.KEYWORD_AUTHOR -> this.metadata.author(value);
            case TEXT.KEYWORD_DESCRIPTION -> this.metadata.description(value);
            case TEXT.KEYWORD_COPYRIGHT -> this.metadata.copyright(value);
            case TEXT.KEYWORD_COMMENT -> this.metadata.comment(value);
            case TEXT.KEYWORD_CREATION_TIME -> this.metadata.creationTime(value);
            case TEXT.KEYWORD_SOFTWARE -> this.metadata.software(value);
            case TEXT.KEYWORD_SOURCE -> this.metadata.source(value);
        }
    }

    // CHARGES A RETAINED ANCILLARY CHUNK BEFORE IT IS PARSED, OR SKIPS IT AND RETURNS FALSE ONCE THE BUDGET IS SPENT
    private boolean charge(final PngChunk c, final long bytes) {
        if (this.ancillaryRetained >= MAX_ANCILLARY_CHUNKS || this.ancillaryBytes + bytes > MAX_ANCILLARY_BYTES) {
            this.skip(c);
            return false;
        }
        this.ancillaryRetained++;
        this.ancillaryBytes += bytes;
        return true;
    }

    // SHARES THE ONE-TIME WARNING OF handleAncillary: THE FIRST SKIPPED CHUNK OF A READER IS LOGGED, LATER ONES ARE NOT
    private void skip(final PngChunk c) {
        if (this.ancillaryWarned) return;
        this.ancillaryWarned = true;
        LOGGER.warn(IT, "Skipping the {} chunk over the metadata budget, later skipped chunks are not logged", c.typeName());
    }

    // PIXELS
    // INFLATES, UNFILTERS AND CONVERTS A LOCATED FRAME INTO pixels (PACKED AT THE FRAME WIDTH), THEN APPLIES GAMMA AND THE bKGD
    // FLATTEN. IT TOUCHES ONLY THE FRAME, ITS SCRATCH AND TABLES FIXED BY THE CONSTRUCTOR, SO ANY THREAD MAY RUN IT
    private void inflateFrame(final Frame frame, final int[] pixels) throws CodecException {
        // THE IDAT/fdAT PAYLOADS FEED THE INFLATER STRAIGHT FROM THE SOURCE AS THE ROWS NEED THEM, THROUGH THE STAGE
        final Scratch scratch = frame.scratch();
        if (scratch.stage.length < frame.batch()) scratch.stage = new byte[frame.batch()];
        scratch.inflater.reset();
        scratch.stagePos = 0;
        scratch.stageEnd = 0;
        scratch.cursor = frame.start();

        final int width = frame.width();
        final int height = frame.height();
        if (this.ihdr.interlace() == 0) {
            this.decodePass(frame, pixels, 0, 0, 1, 1, width, height);
        } else {
            // THE ADAM7 PASSES FOLLOW EACH OTHER IN THE STREAM AND AN EMPTY PASS CARRIES NO ROWS
            for (int pass = 0; pass < 7; pass++) {
                final int pw = passDimension(width, ADAM7_X_START[pass], ADAM7_X_STEP[pass]);
                final int ph = passDimension(height, ADAM7_Y_START[pass], ADAM7_Y_STEP[pass]);
                if (pw > 0 && ph > 0)
                    this.decodePass(frame, pixels, ADAM7_X_START[pass], ADAM7_Y_START[pass], ADAM7_X_STEP[pass], ADAM7_Y_STEP[pass], pw, ph);
            }
        }
        // THE STREAM ENDS WITH THE LAST ROW: ONE BYTE MORE IS A DECOMPRESSION BOMB OR A BROKEN FILE
        if (inflate(frame, scratch.row, 1) > 0)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_INFLATE_OVERSIZE) + "Failed to inflate the PNG image data due to size over the expected (" + frame.filtered() + " bytes)");
        // DATA PAST THE END OF THE STREAM IS IGNORED, WHILE ITS CHUNKS ARE STILL CHECKED
        while (scratch.cursor < frame.end()) feed(frame);

        if (this.gammaLUT != null) {
            final int[] lut = this.gammaLUT;
            for (int i = 0, count = width * height; i < count; i++) {
                final int argb = pixels[i];
                pixels[i] = (argb & 0xFF000000) | (lut[(argb >>> 16) & 0xFF] << 16) | (lut[(argb >>> 8) & 0xFF] << 8) | lut[argb & 0xFF];
            }
        }
        // PRESENTING AGAINST bKGD: A FRAME BLENDED OVER THE ALREADY OPAQUE CANVAS NEEDS NO FLATTENING, WHILE A
        // STATIC PICTURE OR A SOURCE-BLENDED FRAME REPLACES THE CANVAS AND IS FLATTENED ONTO THE BACKGROUND FIRST
        if (this.bkgd != null && (frame.fctl() == null || (frame.fctl().blend() & 0xFF) != FCTL.BLEND_OP_OVER)) this.flattenAlpha(pixels, width * height);
    }

    // INFLATES AND UNFILTERS THE ROWS OF ONE PASS INTO pixels, PACKED AT THE FRAME WIDTH
    private void decodePass(final Frame frame, final int[] pixels, final int xStart, final int yStart, final int xStep, final int yStep,
                            final int passWidth, final int passHeight) throws CodecException {
        final Scratch scratch = frame.scratch();
        final int stride = frame.width();
        final int rowBytes = this.scanlineBytes(passWidth) + 1;
        if (scratch.row.length < rowBytes) {
            scratch.row = new byte[rowBytes];
            scratch.prior = new byte[rowBytes];
        }
        byte[] current = scratch.row;
        byte[] previous = scratch.prior;
        // THE ROW ABOVE THE FIRST ONE OF A PASS READS AS ZEROS
        Arrays.fill(previous, 0, rowBytes, (byte) 0);

        for (int passY = 0; passY < passHeight; passY++) {
            final int got = inflate(frame, current, rowBytes);
            if (got == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_UNFILTER_EOF_FILTER) + "Failed to unfilter the PNG image due to unexpected end of image data");
            if (got < rowBytes) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_UNFILTER_EOF_ROW) + "Failed to unfilter the PNG image due to unexpected end of image data");
            unfilterRow(current, previous, rowBytes, this.bytesPerPixel);
            this.writeRowPixels(current, pixels, (yStart + passY * yStep) * stride, xStart, xStep, passWidth, stride);

            final byte[] tmp = previous;
            previous = current;
            current = tmp;
        }
        scratch.row = current;
        scratch.prior = previous;
    }

    // COPIES THE NEXT n INFLATED BYTES INTO out FROM THE STAGE, AND FEWER COME BACK ONLY WHEN THE DEFLATE STREAM ENDED
    private static int inflate(final Frame frame, final byte[] out, final int n) throws CodecException {
        final Scratch scratch = frame.scratch();
        int got = 0;
        while (got < n && (scratch.stagePos < scratch.stageEnd || refill(frame))) {
            final int take = Math.min(n - got, scratch.stageEnd - scratch.stagePos);
            System.arraycopy(scratch.stage, scratch.stagePos, out, got, take);
            scratch.stagePos += take;
            got += take;
        }
        return got;
    }

    // INFLATES THE NEXT BATCH INTO THE STAGE, FEEDING THE FRAME'S NEXT IDAT OR fdAT WHENEVER THE INFLATER RUNS DRY,
    // OR RETURNS FALSE ONCE THE DEFLATE STREAM ENDED
    private static boolean refill(final Frame frame) throws CodecException {
        final Scratch scratch = frame.scratch();
        try {
            // EVERY ITERATION PRODUCES BYTES, PULLS INPUT OR LEAVES: A ZLIB HEADER WITH FDICT SET RETURNS Z_NEED_DICT
            // (0 IN, 0 OUT, needsInput() FALSE) AND WOULD OTHERWISE SPIN FOREVER
            while (true) {
                final int len = scratch.inflater.inflate(scratch.stage);
                if (len > 0) {
                    scratch.stagePos = 0;
                    scratch.stageEnd = len;
                    return true;
                }
                if (scratch.inflater.finished()) return false;
                if (scratch.inflater.needsDictionary()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_INFLATE_DICT) + "Failed to inflate the PNG image data due to unsupported compression dictionary");
                if (scratch.inflater.needsInput()) {
                    if (feed(frame)) continue;
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_INFLATE_INCOMPLETE) + "Failed to inflate the PNG image data due to incomplete compressed data");
                }
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_INFLATE_STREAM) + "Failed to inflate the PNG image data due to invalid compressed data stream");
            }
        } catch (final DataFormatException e) {
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_INFLATE_FORMAT) + "Failed to inflate the PNG image data due to invalid compressed data: " + e.getMessage(), e);
        }
    }

    // HANDS THE FRAME'S NEXT NON-EMPTY IDAT OR fdAT TO THE INFLATER AFTER ITS CRC CHECK, OR RETURNS FALSE AT THE FRAME'S END.
    // THE LOCATOR ALREADY CHECKED EVERY ENVELOPE AND HANDLED THE OTHER CHUNKS, WHICH ARE STEPPED OVER
    private static boolean feed(final Frame frame) throws CodecException {
        final Scratch scratch = frame.scratch();
        while (scratch.cursor < frame.end()) {
            final int at = scratch.cursor;
            final int length = scratch.chunks.getInt(at);
            final int type = scratch.chunks.getInt(at + 4);
            scratch.cursor = at + 12 + length;
            if (type != IDAT.SIGNATURE && type != FDAT.SIGNATURE) continue;
            if (frame.crc()) checkCrc(scratch.crc, scratch.input, at, length, type);
            // AN fdAT CARRIES ITS SEQUENCE NUMBER AHEAD OF THE DEFLATE DATA
            final int skip = type == FDAT.SIGNATURE ? 4 : 0;
            if (length == skip) continue;
            scratch.inflater.setInput(scratch.input.limit(at + 8 + length).position(at + 8 + skip));
            return true;
        }
        return false;
    }

    private void flattenAlpha(final int[] pixels, final int count) {
        final int bgColor = this.background();
        final int bgR = (bgColor >> 16) & 0xFF;
        final int bgG = (bgColor >> 8) & 0xFF;
        final int bgB = bgColor & 0xFF;

        for (int i = 0; i < count; i++) {
            final int argb = pixels[i];
            final int alpha = (argb >>> 24) & 0xFF;
            if (alpha == 255) continue;
            if (alpha == 0) {
                pixels[i] = 0xFF000000 | (bgR << 16) | (bgG << 8) | bgB;
                continue;
            }
            final int srcR = (argb >>> 16) & 0xFF;
            final int srcG = (argb >>> 8) & 0xFF;
            final int srcB = argb & 0xFF;
            final int outR = ((srcR * alpha) + (bgR * (255 - alpha))) / 255;
            final int outG = ((srcG * alpha) + (bgG * (255 - alpha))) / 255;
            final int outB = ((srcB * alpha) + (bgB * (255 - alpha))) / 255;
            pixels[i] = 0xFF000000 | (outR << 16) | (outG << 8) | outB;
        }
    }

    // THE PRESENTATION BACKGROUND IS ALWAYS OPAQUE, AND THE CONSTRUCTOR GUARANTEES A PALETTE FOR AN INDEXED bKGD
    private int background() {
        return 0xFF000000 | (this.bkgd.isIndexed() ? this.plte.color(this.bkgd.paletteIndex()) : this.bkgd.toRGB8(this.depth));
    }

    private int scanlineBytes(final int width) {
        final int samples = switch (this.colorType) {
            case GREYSCALE, INDEXED, FORBIDDEN_1, FORBIDDEN_5 -> 1;
            case TRUECOLOR -> 3;
            case GREYSCALE_ALPHA -> 2;
            case TRUECOLOR_ALPHA -> 4;
        };
        final int bitsPerPixel = samples * this.depth;
        return (width * bitsPerPixel + 7) / 8;
    }

    // DISPATCHES TO A SPECIALISED ROW WRITER BASED ON THE PRECOMPUTED COLOUR TYPE AND DEPTH
    private void writeRowPixels(final byte[] row, final int[] pixels, final int rowBase,
                                final int xStart, final int xStep, final int passWidth, final int imageWidth) throws CodecException {
        if (this.depth == 8) {
            switch (this.colorType) {
                case TRUECOLOR_ALPHA -> writeRow8TruecolorAlpha(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth);
                case TRUECOLOR -> writeRow8Truecolor(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth,
                        this.trnsR8, this.trnsG8, this.trnsB8);
                case INDEXED -> writeRow8Indexed(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth, this.indexedARGB);
                case GREYSCALE -> writeRow8Greyscale(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth, this.trnsGray8);
                case GREYSCALE_ALPHA -> writeRow8GreyscaleAlpha(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth);
                case FORBIDDEN_1, FORBIDDEN_5 -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_ROW8_FORBIDDEN) + "Failed to write the PNG row due to forbidden color type: " + this.ihdr.colorType());
            }
            return;
        }
        if (this.depth == 16) {
            this.writeRow16(row, pixels, rowBase, xStart, xStep, passWidth);
            return;
        }
        this.writeRowPacked(row, pixels, rowBase, xStart, xStep, passWidth, imageWidth);
    }

    // 16-BIT SAMPLES KEEP THEIR HIGH BYTE, WHILE THE tRNS KEY IS MATCHED AT THE FULL 16 BITS. THE SAMPLES START PAST THE
    // FILTER BYTE AND THE PASS GEOMETRY KEEPS EVERY x INSIDE THE ROW
    private void writeRow16(final byte[] row, final int[] pixels, final int rowBase, final int xStart, final int xStep, final int passWidth) {
        final int end = rowBase + xStart + passWidth * xStep;
        int src = 1;
        switch (this.colorType) {
            case TRUECOLOR_ALPHA -> {
                for (int x = rowBase + xStart; x < end; x += xStep, src += 8)
                    pixels[x] = ((row[src + 6] & 0xFF) << 24) | ((row[src] & 0xFF) << 16) | ((row[src + 2] & 0xFF) << 8) | (row[src + 4] & 0xFF);
            }
            case TRUECOLOR -> {
                final int keyR = this.trns != null ? this.trns.red() : -1;
                final int keyG = this.trns != null ? this.trns.green() : -1;
                final int keyB = this.trns != null ? this.trns.blue() : -1;
                for (int x = rowBase + xStart; x < end; x += xStep, src += 6) {
                    final int r = ((row[src] & 0xFF) << 8) | (row[src + 1] & 0xFF);
                    final int g = ((row[src + 2] & 0xFF) << 8) | (row[src + 3] & 0xFF);
                    final int b = ((row[src + 4] & 0xFF) << 8) | (row[src + 5] & 0xFF);
                    final int alpha = r == keyR && g == keyG && b == keyB ? 0 : 255;
                    pixels[x] = (alpha << 24) | ((r >> 8) << 16) | ((g >> 8) << 8) | (b >> 8);
                }
            }
            case GREYSCALE -> {
                final int key = this.trns != null ? this.trns.gray() : -1;
                for (int x = rowBase + xStart; x < end; x += xStep, src += 2) {
                    final int raw = ((row[src] & 0xFF) << 8) | (row[src + 1] & 0xFF);
                    final int gray = raw >> 8;
                    pixels[x] = ((raw == key ? 0 : 255) << 24) | (gray << 16) | (gray << 8) | gray;
                }
            }
            case GREYSCALE_ALPHA -> {
                for (int x = rowBase + xStart; x < end; x += xStep, src += 4) {
                    final int gray = row[src] & 0xFF;
                    pixels[x] = ((row[src + 2] & 0xFF) << 24) | (gray << 16) | (gray << 8) | gray;
                }
            }
            default -> { } // INDEXED STOPS AT 8 BITS (validateIHDR)
        }
    }

    // DEPTHS 1, 2 AND 4, WHICH ONLY GREYSCALE AND INDEXED IMAGES USE (validateIHDR), WITH THE SAMPLES PAST THE FILTER BYTE
    private void writeRowPacked(final byte[] row, final int[] pixels, final int rowBase,
                                final int xStart, final int xStep, final int passWidth, final int imageWidth) throws CodecException {
        final int d = this.depth;
        final int mask = (1 << d) - 1;
        int bitOffset = 8;

        for (int passX = 0; passX < passWidth; passX++) {
            final int x = xStart + passX * xStep;
            if (x >= imageWidth) break;
            final int sample = (row[bitOffset >> 3] >> (8 - (bitOffset & 7) - d)) & mask;
            bitOffset += d;

            pixels[rowBase + x] = switch (this.colorType) {
                // tRNS HOLDS RAW SAMPLES AT THE IMAGE DEPTH, SO THE KEY IS MATCHED BEFORE SCALING TO 8 BITS
                case GREYSCALE -> {
                    final int gray = scaleTo8Bit(sample, d);
                    final int alpha = this.trns != null && sample == this.trns.gray() ? 0 : 255;
                    yield (alpha << 24) | (gray << 16) | (gray << 8) | gray;
                }
                case INDEXED -> {
                    if (this.indexedARGB == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_ROW_NO_PLTE) + "Failed to write the PNG row due to indexed color without PLTE");
                    yield this.indexedARGB[sample];
                }
                default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_ROW_FORBIDDEN) + "Failed to write the PNG row due to forbidden color type: " + this.ihdr.colorType());
            };
        }
    }

    // COMPOSITING
    // DISPOSES THE FRAME RECTANGLE FOR THE NEXT ONE: LEFT ALONE, FILLED WITH THE BACKGROUND OR RESTORED FROM THE SNAPSHOT.
    // THE RECTANGLE IT CHANGES IS HANDED OFF AGAIN WITH THE NEXT FRAME
    private void applyDispose(final FCTL fctl) {
        switch (fctl.dispose() & 0xFF) {
            case FCTL.DISPOSE_OP_BACKGROUND -> Canvas.fill(this.outputBuffer, this.canvasWidth, this.canvasHeight, fctl.xOffset(), fctl.yOffset(),
                    fctl.width(), fctl.height(), this.bkgd != null ? this.background() : 0);
            case FCTL.DISPOSE_OP_PREVIOUS -> {
                if (this.previousBuffer != null)
                    Canvas.restore(this.outputBuffer, this.previousBuffer, this.canvasWidth, this.canvasHeight, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
            }
            default -> {
                this.disposedW = 0;
                this.disposedH = 0;
                return;
            }
        }
        this.disposedX = fctl.xOffset();
        this.disposedY = fctl.yOffset();
        this.disposedW = fctl.width();
        this.disposedH = fctl.height();
    }

    // THE FRAME BUFFER IS PACKED AT THE FRAME WIDTH, THE CANVAS AT ITS OWN
    private void applyBlendOp(final int[] outputBuffer, final int[] framePixels, final FCTL fctl) {
        final int xOff = fctl.xOffset();
        final int yOff = fctl.yOffset();
        final int fw = Math.min(fctl.width(), this.canvasWidth - xOff);
        final int fh = Math.min(fctl.height(), this.canvasHeight - yOff);
        if (fw <= 0 || fh <= 0) return;

        // FCTL.validate ALREADY REJECTED ANY OTHER OP: OVER COMPOSITES, SOURCE REPLACES ALPHA INCLUDED
        final boolean over = (fctl.blend() & 0xFF) == FCTL.BLEND_OP_OVER;
        for (int y = 0; y < fh; y++) {
            final int srcBase = y * fctl.width();
            final int dstBase = (yOff + y) * this.canvasWidth + xOff;
            if (!over) {
                System.arraycopy(framePixels, srcBase, outputBuffer, dstBase, fw);
                continue;
            }
            for (int x = 0; x < fw; x++)
                outputBuffer[dstBase + x] = DataTool.blendOver(framePixels[srcBase + x], outputBuffer[dstBase + x]);
        }
    }

    // STREAM SCAN
    // WALKS THE CHUNK LAYOUT WITHOUT CRC OR PIXEL WORK FOR THE acTL PLAYS AND THE fcTL DELAYS, AND SETS fctlSeen
    private LegacyImageData.Scan scan(final ByteBuffer source) {
        final ByteBuffer buffer = source.slice().order(ByteOrder.BIG_ENDIAN);
        final List<Long> delays = new ArrayList<>();
        int declaredFrameCount = 0;
        int declaredRepeat = 1;

        // ONE FRAME PAST THE CAP IS ENOUGH: THE DECODER REFUSES THAT FRAME ANYWAY
        while (buffer.remaining() >= 12 && delays.size() <= Limits.MAX_FRAMES) {
            final int length = buffer.getInt();
            final int type = buffer.getInt();
            // LONG MATH: length+4 OVERFLOWS int FOR length >= 0x7FFFFFFC, BYPASSING THE BOUNDS CHECK
            if (length < 0 || buffer.remaining() < (long) length + 4) break;

            final int dataPos = buffer.position();
            if (type == ACTL.SIGNATURE && length >= ACTL.LENGTH) {
                declaredFrameCount = buffer.getInt(dataPos);
                final int plays = buffer.getInt(dataPos + 4);
                // num_plays IS UNSIGNED IN THE APNG SPEC, SO A HIGH-BIT VALUE READS BACK NEGATIVE AND
                // LegacyImageData'S COMPACT CONSTRUCTOR REJECTS IT. TREAT ANY NON-POSITIVE COUNT AS "LOOP FOREVER"
                declaredRepeat = (plays <= 0) ? LegacyImageData.REPEAT_FOREVER : plays;
            } else if (type == FCTL.SIGNATURE && length == FCTL.LENGTH) {
                final int delayNum = ((buffer.get(dataPos + 20) & 0xFF) << 8) | (buffer.get(dataPos + 21) & 0xFF);
                int delayDen = ((buffer.get(dataPos + 22) & 0xFF) << 8) | (buffer.get(dataPos + 23) & 0xFF);
                if (delayDen == 0) delayDen = 100;
                // THE BROWSER FLOOR, AS decode() REPORTS IT (A STILL IMAGE DROPS THESE DELAYS BELOW)
                delays.add(Limits.delay(((long) delayNum * 1_000L) / delayDen));
            }

            buffer.position(Math.min(buffer.limit(), dataPos + length + 4));
            if (type == IEND.SIGNATURE) break;
        }

        // RECONCILE acTL num_frames WITH THE fcTL RECORDS ACTUALLY WALKED: THE DECLARED COUNT IS
        // ATTACKER-CONTROLLED, AND TRUSTING IT OVER THE STREAM LETS A FILE DECLARE TWO FRAMES WHILE
        // CARRYING FIVE HUNDRED, SO EVERY DOWNSTREAM MEMORY CHECK COMPUTES FROM A LIE
        final int frameCount = (declaredFrameCount > 0 && !delays.isEmpty())
                ? Math.min(declaredFrameCount, delays.size())
                : delays.size();
        this.fctlSeen = !delays.isEmpty();
        if (frameCount <= 1) return LegacyImageData.Scan.EMPTY;

        final long[] delayArray = new long[frameCount];
        long total = 0L;
        for (int i = 0; i < frameCount; i++) {
            delayArray[i] = delays.get(i);
            total += delayArray[i];
        }
        return new LegacyImageData.Scan(frameCount, delayArray, total, declaredRepeat);
    }

    // UTILITY
    // THE CHANNEL MAP IS ROUNDED AND CLAMPED ONCE: AN UNCLAMPED ENTRY (Math.round SATURATES Infinity TO 0x7FFFFFFF)
    // WOULD SHIFT STRAIGHT OVER THE ALPHA BYTE AND TURN A FULLY TRANSPARENT PIXEL OPAQUE
    private static int[] buildGammaLUT(final GAMA gamma, final SRGB srgb, final CICP cicp) {
        final float fileGamma;
        if (srgb != null) {
            fileGamma = SRGB_GAMMA;
        } else if (cicp != null) {
            if (cicp.isSRGB()) fileGamma = SRGB_GAMMA;
            else if (cicp.isHDR()) return null;
            else fileGamma = DEFAULT_GAMMA;
        } else if (gamma != null) {
            fileGamma = gamma.decodingExponent();
        } else {
            return null;
        }
        if (Math.abs(fileGamma - DISPLAY_GAMMA) < 0.01f) return null;

        final int[] lut = new int[256];
        final float exponent = fileGamma / DISPLAY_GAMMA;
        for (int i = 0; i < 256; i++) lut[i] = MathUtil.clip255(Math.round((float) Math.pow(i / 255.0, exponent) * 255));
        return lut;
    }

    private static int passDimension(final int dim, final int start, final int step) {
        if (start >= dim) return 0;
        return (dim - start + step - 1) / step;
    }

    // THE CRC COVERS THE TYPE AND THE DATA, WHICH SIT TOGETHER IN THE SOURCE RIGHT AHEAD OF THE STORED VALUE. view IS THE
    // CALLER'S OWN VIEW OF THE SOURCE, LEFT LIMITED PAST THE STORED VALUE
    private static void checkCrc(final CRC32 crc, final ByteBuffer view, final int start, final int length, final int type) throws CodecException {
        final int end = start + 8 + length;
        crc.reset();
        crc.update(view.limit(end).position(start + 4));
        if ((int) crc.getValue() != view.limit(end + 4).getInt(end))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_CHUNK_CRC) + "Failed to read the chunk due to CRC mismatch, data corrupted: " + PngChunk.typeName(type));
    }

    // UNFILTERS row[1, length) AGAINST THE ROW ABOVE, row[0] BEING THE FILTER TYPE, AND A MISSING LEFT NEIGHBOUR READS AS 0
    private static void unfilterRow(final byte[] row, final byte[] prior, final int length, final int bpp) throws CodecException {
        final int filterType = row[0] & 0xFF;
        switch (filterType) {
            case FILTER_NONE -> { }
            case FILTER_SUB -> {
                for (int i = 1 + bpp; i < length; i++) {
                    row[i] = (byte) (row[i] + row[i - bpp]);
                }
            }
            case FILTER_UP -> {
                for (int i = 1; i < length; i++) {
                    row[i] = (byte) (row[i] + prior[i]);
                }
            }
            case FILTER_AVERAGE -> {
                for (int i = 1; i <= bpp; i++) {
                    final int b = prior[i] & 0xFF;
                    row[i] = (byte) ((row[i] & 0xFF) + (b >> 1));
                }
                for (int i = 1 + bpp; i < length; i++) {
                    final int a = row[i - bpp] & 0xFF;
                    final int b = prior[i] & 0xFF;
                    row[i] = (byte) ((row[i] & 0xFF) + ((a + b) >> 1));
                }
            }
            case FILTER_PAETH -> {
                // THE FIRST PIXEL HAS NO 'a' OR 'c' NEIGHBOUR, SO IT REDUCES TO UP
                for (int i = 1; i <= bpp; i++) {
                    row[i] = (byte) (row[i] + prior[i]);
                }
                // THE PREDICTOR DISTANCES REDUCE TO |b - c|, |a - c| AND |a + b - 2c|, AND SIGN MASKS PICK a, b OR c
                // WITHOUT THE BRANCHES THAT NOISY PHOTO ROWS MISPREDICT (3x FASTER, SAME TIE ORDER a, b, c)
                for (int i = 1 + bpp; i < length; i++) {
                    final int a = row[i - bpp] & 0xFF;
                    final int b = prior[i] & 0xFF;
                    final int c = prior[i - bpp] & 0xFF;
                    final int pa = Math.abs(b - c);
                    final int pb = Math.abs(a - c);
                    final int pc = Math.abs(a + b - 2 * c);
                    final int bc = c ^ ((b ^ c) & ((pb - pc - 1) >> 31)); // pb <= pc ? b : c
                    final int pr = bc ^ ((a ^ bc) & ((pa - Math.min(pb, pc) - 1) >> 31)); // pa <= min(pb, pc) ? a : bc
                    row[i] = (byte) (row[i] + pr);
                }
            }
            default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_FILTER_UNKNOWN) + "Failed to unfilter the PNG row due to unknown filter type: " + filterType);
        }
    }

    // THE 8-BIT ROW WRITERS READ THE SAMPLES PAST THE FILTER BYTE (row[0])
    private static void writeRow8TruecolorAlpha(final byte[] row, final int[] pixels, final int rowBase,
                                                final int xStart, final int xStep, final int passWidth, final int imageWidth) {
        int src = 1;
        if (xStep == 1) {
            final int dstStart = rowBase + xStart;
            final int limit = Math.min(passWidth, imageWidth - xStart);
            for (int i = 0; i < limit; i++) {
                final int r = row[src] & 0xFF;
                final int g = row[src + 1] & 0xFF;
                final int b = row[src + 2] & 0xFF;
                final int a = row[src + 3] & 0xFF;
                src += 4;
                pixels[dstStart + i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        } else {
            int x = xStart;
            for (int i = 0; i < passWidth; i++) {
                if (x >= imageWidth) break;
                final int r = row[src] & 0xFF;
                final int g = row[src + 1] & 0xFF;
                final int b = row[src + 2] & 0xFF;
                final int a = row[src + 3] & 0xFF;
                src += 4;
                pixels[rowBase + x] = (a << 24) | (r << 16) | (g << 8) | b;
                x += xStep;
            }
        }
    }

    private static void writeRow8Truecolor(final byte[] row, final int[] pixels, final int rowBase,
                                           final int xStart, final int xStep, final int passWidth, final int imageWidth,
                                           final int trnsR, final int trnsG, final int trnsB) {
        final boolean hasTrns = trnsR >= 0;
        int src = 1;
        if (xStep == 1) {
            final int dstStart = rowBase + xStart;
            final int limit = Math.min(passWidth, imageWidth - xStart);
            for (int i = 0; i < limit; i++) {
                final int r = row[src] & 0xFF;
                final int g = row[src + 1] & 0xFF;
                final int b = row[src + 2] & 0xFF;
                src += 3;
                final int alpha = (hasTrns && r == trnsR && g == trnsG && b == trnsB) ? 0 : 255;
                pixels[dstStart + i] = (alpha << 24) | (r << 16) | (g << 8) | b;
            }
        } else {
            int x = xStart;
            for (int i = 0; i < passWidth; i++) {
                if (x >= imageWidth) break;
                final int r = row[src] & 0xFF;
                final int g = row[src + 1] & 0xFF;
                final int b = row[src + 2] & 0xFF;
                src += 3;
                final int alpha = (hasTrns && r == trnsR && g == trnsG && b == trnsB) ? 0 : 255;
                pixels[rowBase + x] = (alpha << 24) | (r << 16) | (g << 8) | b;
                x += xStep;
            }
        }
    }

    private static void writeRow8Indexed(final byte[] row, final int[] pixels, final int rowBase,
                                         final int xStart, final int xStep, final int passWidth, final int imageWidth,
                                         final int[] lut) throws CodecException {
        if (lut == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGREADER_LUT_NO_PLTE) + "Failed to write the PNG row due to indexed color without PLTE");
        if (xStep == 1) {
            final int dstStart = rowBase + xStart;
            final int limit = Math.min(passWidth, imageWidth - xStart);
            for (int i = 0; i < limit; i++) {
                pixels[dstStart + i] = lut[row[i + 1] & 0xFF];
            }
        } else {
            int x = xStart;
            for (int i = 0; i < passWidth; i++) {
                if (x >= imageWidth) break;
                pixels[rowBase + x] = lut[row[i + 1] & 0xFF];
                x += xStep;
            }
        }
    }

    private static void writeRow8Greyscale(final byte[] row, final int[] pixels, final int rowBase,
                                           final int xStart, final int xStep, final int passWidth, final int imageWidth,
                                           final int trnsGray) {
        final boolean hasTrns = trnsGray >= 0;
        if (xStep == 1) {
            final int dstStart = rowBase + xStart;
            final int limit = Math.min(passWidth, imageWidth - xStart);
            for (int i = 0; i < limit; i++) {
                final int gray = row[i + 1] & 0xFF;
                final int alpha = (hasTrns && gray == trnsGray) ? 0 : 255;
                pixels[dstStart + i] = (alpha << 24) | (gray << 16) | (gray << 8) | gray;
            }
        } else {
            int x = xStart;
            for (int i = 0; i < passWidth; i++) {
                if (x >= imageWidth) break;
                final int gray = row[i + 1] & 0xFF;
                final int alpha = (hasTrns && gray == trnsGray) ? 0 : 255;
                pixels[rowBase + x] = (alpha << 24) | (gray << 16) | (gray << 8) | gray;
                x += xStep;
            }
        }
    }

    private static void writeRow8GreyscaleAlpha(final byte[] row, final int[] pixels, final int rowBase,
                                                final int xStart, final int xStep, final int passWidth, final int imageWidth) {
        int src = 1;
        if (xStep == 1) {
            final int dstStart = rowBase + xStart;
            final int limit = Math.min(passWidth, imageWidth - xStart);
            for (int i = 0; i < limit; i++) {
                final int gray = row[src] & 0xFF;
                final int alpha = row[src + 1] & 0xFF;
                src += 2;
                pixels[dstStart + i] = (alpha << 24) | (gray << 16) | (gray << 8) | gray;
            }
        } else {
            int x = xStart;
            for (int i = 0; i < passWidth; i++) {
                if (x >= imageWidth) break;
                final int gray = row[src] & 0xFF;
                final int alpha = row[src + 1] & 0xFF;
                src += 2;
                pixels[rowBase + x] = (alpha << 24) | (gray << 16) | (gray << 8) | gray;
                x += xStep;
            }
        }
    }

    // NESTED TYPES
    // ONE LOCATED FRAME, THE LOOKAHEAD'S JOB: ITS fcTL (NULL FOR A STILL IMAGE) AND SIZE, THE SOURCE SPAN OF ITS CHUNKS, THE
    // BYTES ITS ROWS TAKE, ITS INFLATE BATCH AND CRC POLICY, AND THE SCRATCH IT DECODES WITH
    private record Frame(FCTL fctl, int width, int height, int start, int end, long filtered, int batch, boolean crc, Scratch scratch) {}

    // THE MUTABLE STATE OF ONE FRAME DECODE, HELD BY ONE JOB AT A TIME: OWN VIEWS OF THE SOURCE (chunks WALKS THE HEADERS, input
    // FEEDS THE CRC AND THE INFLATER ONE PAYLOAD AT A TIME, NEVER COPIED), THE INFLATER, THE STAGE, THE ROWS AND THE APNG PIXELS
    private static final class Scratch {
        private final ByteBuffer chunks;
        private final ByteBuffer input;
        private final Inflater inflater = new Inflater();
        private final CRC32 crc = new CRC32();
        private byte[] stage = new byte[0]; // THE ROWS TAKE THEIR BYTES FROM [stagePos, stageEnd)
        private int stagePos;
        private int stageEnd;
        private byte[] row = new byte[0]; // BYTE 0 HOLDS THE FILTER TYPE, THE SCANLINE FOLLOWS
        private byte[] prior = new byte[0];
        private int[] pixels = new int[0]; // PACKED AT THE FRAME WIDTH, GROWN TO THE LARGEST FRAME
        private int cursor; // THE NEXT CHUNK feed() READS

        // THE VIEWS ARE TAKEN ON THE READER THREAD, WHICH MOVES THE POSITION OF THE SOURCE
        private Scratch(final ByteBuffer source) {
            this.chunks = source.duplicate();
            this.input = source.duplicate();
        }
    }
}
