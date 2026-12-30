package org.watermedia.api.codecs.readers;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.common.Tiff;
import org.watermedia.api.codecs.common.Xmp;
import org.watermedia.api.codecs.readers.webp.AlphaDecoder;
import org.watermedia.api.codecs.readers.webp.lossless.VP8LosslessDecoder;
import org.watermedia.api.codecs.readers.webp.lossy.VP8LossyDecoder;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Streaming WebP reader over the bytes past the 12-byte {@code RIFF????WEBP} preamble (the last chunk may omit its pad
 * byte): simple lossy {@code VP8 } and lossless {@code VP8L} stills, extended {@code VP8X} stills, and {@code ANMF}
 * animations composited one frame per {@link #next()} while the frames after it decode ahead on the shared codec
 * threads. Frames are BGRA, already rotated into their EXIF orientation.
 */
public final class WebPReader extends ImageReader {
    private static final Marker IT = MarkerManager.getMarker(WebPReader.class.getSimpleName());
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    // SECURITY CAPS
    // METADATA LIVES AS LONG AS THE READER: A LARGER ICCP, EXIF OR XMP CHUNK IS SKIPPED, NOT REJECTED
    private static final int MAX_METADATA_BYTES = 8 << 20;
    // ZERO-BIT FILL PIXELS OF ONE PASS: A 40-BYTE FRAME BUYS A WHOLE FILL, WHICH 4096 FRAMES WOULD REPEAT ON EVERY LOOP
    private static final long MAX_PASS_FILL_PIXELS = 4L * VP8LosslessDecoder.MAX_FILL_PIXELS;

    // FRAMES AHEAD
    // SCRATCH A FRAME IN FLIGHT HOLDS PER CANVAS PIXEL: ITS ARGB PIXELS AND VP8 PLANES (6), PLUS THE ALPH PLANE AND ITS VP8L PIXELS (5)
    private static final int FRAME_SCRATCH_BYTES = 11;

    // CONTAINER LAYOUT
    private static final int CHUNK_HEADER_BYTES = 8;
    private static final int VP8X_BYTES = 10;
    private static final int ANIM_BYTES = 6;
    private static final int ANMF_HEADER_BYTES = 16;
    private static final int VP8L_HEADER_BYTES = 5;
    private static final int VP8L_SIGNATURE = 0x2F;
    private static final int ANIMATION_FLAG = 0x02;
    private static final int ALPHA_FLAG = 0x10;
    private static final byte[] EXIF_PREFIX = { 'E', 'x', 'i', 'f', 0, 0 };

    private final int canvasWidth;
    private final int canvasHeight;
    private final boolean animated;
    private final int orientation;
    private final int bodyStart;           // FIRST CHUNK AFTER THE HEADER CHUNK; reset() REPLAYS ANIMATIONS FROM HERE
    private final LegacyImageData.Scan scan;
    private final boolean[] repairWarned = new boolean[1]; // VP8 PARTITION REPAIRS ARE LOGGED ONCE PER READER

    // STILLS: THE BITSTREAM AND OPTIONAL ALPH CHUNKS, SLICED FROM THE SOURCE
    private ByteBuffer bitstream;
    private int bitstreamFourCC;
    private ByteBuffer alpha;
    private boolean delivered;

    // ANIMATIONS: FRAMES LOCATED IN ORDER ON THIS THREAD AND DECODED AHEAD, EACH WITH A SCRATCH FROM THE FREE LIST
    private final Lookahead<Frame, Frame> lookahead;
    private ArrayDeque<Frame> free;
    private CodecException walkFailure;    // CHUNK WALK ERROR BEHIND THE FRAMES AHEAD, THROWN BY THE hasMore() THAT REACHES IT
    private int frames;                    // FRAMES LOCATED IN THE CURRENT PASS
    private long filled;                   // ZERO-BIT FILL PIXELS OF THE FRAMES CONSUMED IN THE CURRENT PASS

    // DELIVERY: ALLOCATED ON THE FIRST DECODED FRAME, SO A VP8X DECLARING A CANVAS BUT NO FRAME COSTS NOTHING
    private int[] canvas;                  // ANIMATIONS ONLY: THE COMPOSITED CANVAS
    private ByteBuffer directOut;          // THE DELIVERED BGRA FRAME, ALREADY IN ITS EXIF ORIENTATION
    private IntBuffer directOutInts;
    // RECTANGLE CHANGED AFTER THE LAST HAND-OFF, HANDED OFF WITH THE NEXT FRAME
    private int disposedX;
    private int disposedY;
    private int disposedW;
    private int disposedH;

    public WebPReader(final ByteBuffer data) throws IOException { this(data, null); }

    public WebPReader(final ByteBuffer data, final PixelFormat requestedFormat) throws IOException {
        super(data, requestedFormat);
        this.data.order(LE);
        final Chunk header = chunk(this.data);
        final int width, height, flags;
        switch (header.fourCC()) {
            case FourCC.VP8 -> {
                this.bitstreamFourCC = FourCC.VP8;
                this.bitstream = this.data.slice(header.at(), header.size());
                // A WEBP STILL IS ONE VP8 KEY FRAME: TAG BIT 0 CLEAR, THE 9D 01 2A START CODE, THEN TWO 14-BIT SIZES
                if (header.size() < 10) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8_SMALL) + "Failed to read the VP8 chunk due to small size: " + header.size());
                if ((this.bitstream.get(0) & 1) != 0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8_INTERFRAME) + "Failed to read the VP8 chunk due to unsupported interframes, only key frames are supported");
                if ((this.bitstream.get(3) & 0xFF) != 0x9D || (this.bitstream.get(4) & 0xFF) != 0x01 || (this.bitstream.get(5) & 0xFF) != 0x2A)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8_START_CODE) + "Failed to read the VP8 chunk due to invalid start code");
                width = DataTool.u16(this.bitstream, 6, LE) & 0x3FFF;
                height = DataTool.u16(this.bitstream, 8, LE) & 0x3FFF;
                flags = 0;
            }
            case FourCC.VP8L -> {
                this.bitstreamFourCC = FourCC.VP8L;
                this.bitstream = this.data.slice(header.at(), header.size());
                final int bits = vp8lHeader(this.bitstream);
                width = (bits & 0x3FFF) + 1;
                height = ((bits >> 14) & 0x3FFF) + 1;
                flags = ((bits >>> 28) & 1) != 0 ? ALPHA_FLAG : 0;
            }
            case FourCC.VP8X -> {
                if (header.size() < VP8X_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8X_SMALL) + "Failed to read the VP8X chunk due to small size: " + header.size());
                flags = this.data.get(header.at()) & 0xFF;
                width = DataTool.u24(this.data, header.at() + 4, LE) + 1;
                height = DataTool.u24(this.data, header.at() + 7, LE) + 1;
            }
            default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_FIRST_CHUNK) + "Failed to read the WebP header due to unknown first chunk: " + FourCC.fourCCString(header.fourCC()));
        }

        // CENTRAL SIZE CHECK BEFORE ANY ALLOCATION: SIMPLE VP8 CAN DECLARE 0, AND THE 24-BIT VP8X AXES
        // MULTIPLY INTO GB-SCALE BUFFERS FROM A FEW-BYTE FILE
        if (!Limits.fits(width, height))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_DIMENSIONS) + "Failed to read the WEBP header due to invalid dimensions: " + width + "x" + height
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.canvasWidth = width;
        this.canvasHeight = height;
        this.animated = header.fourCC() == FourCC.VP8X && (flags & ANIMATION_FLAG) != 0;
        this.bodyStart = this.data.position();
        // HOW MANY FRAMES DECODE AHEAD DEPENDS ON THE SCRATCH EACH ONE HOLDS. AN ANMF DECODES ITS ALPH PLANE WHATEVER THE VP8X
        // ALPHA FLAG SAYS, SO THE PLANE IS ALWAYS COUNTED. ONLY THE QUEUE EXISTS UNTIL THE FIRST FRAME IS LOCATED
        this.lookahead = this.animated ? new Lookahead<>(Lookahead.depth((long) width * height * FRAME_SCRATCH_BYTES), Frame::decode) : null;
        this.free = this.animated ? new ArrayDeque<>() : null;
        this.scan = header.fourCC() == FourCC.VP8X ? this.scan(this.data.duplicate().order(LE)) : LegacyImageData.Scan.EMPTY;

        if (header.fourCC() == FourCC.VP8X && !this.animated) {
            // AN EXTENDED STILL: KEEP THE BITSTREAM AND ITS OPTIONAL ALPH; scan() ALREADY READ THE METADATA
            while (this.data.hasRemaining()) {
                final Chunk c = chunk(this.data);
                if (c.fourCC() == FourCC.VP8 || c.fourCC() == FourCC.VP8L) {
                    this.bitstreamFourCC = c.fourCC();
                    this.bitstream = this.data.slice(c.at(), c.size());
                } else if (c.fourCC() == FourCC.ALPH) {
                    this.alpha = this.data.slice(c.at(), c.size());
                }
            }
            if (this.bitstream == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_NO_BITSTREAM) + "Failed to read the extended WEBP due to truncated data, no bitstream chunk");
        }
        // ONLY VP8X CARRIES EXIF; THE ORIENTATION DECIDES width()/height() BEFORE ANY FRAME IS DELIVERED
        this.orientation = this.metadata.value(CodecsAPI.METAKEY_ORIENTATION) instanceof final Integer tag ? tag : 1;

        LOGGER.debug(IT, "WEBP opened: {}x{} codec={} animated={} alpha={} frames={} orientation={}",
                width, height, FourCC.fourCCString(this.bitstreamFourCC), this.animated, (flags & ALPHA_FLAG) != 0,
                this.scan.frameCount(), this.orientation);
    }

    @Override public int width() { return this.orientation >= 5 ? this.canvasHeight : this.canvasWidth; }
    @Override public int height() { return this.orientation >= 5 ? this.canvasWidth : this.canvasHeight; }
    @Override public LegacyImageData.Scan scan() { return this.scan; }

    // INTERNAL API
    @Override protected PixelFormat decodedFormat() { return PixelFormat.BGRA; }

    @Override
    protected boolean hasMore() throws IOException {
        if (!this.animated) return !this.delivered;
        if (this.lookahead.pending()) return true;
        // EVERY FRAME LOCATED AHEAD WAS CONSUMED, SO A WALK ERROR FOUND BEHIND THEM THROWS NOW, AS WITH NOTHING AHEAD
        final CodecException failure = this.walkFailure;
        if (failure != null) {
            this.walkFailure = null;
            throw failure;
        }
        return this.locate();
    }

    @Override
    protected ByteBuffer decode() throws IOException {
        if (this.animated) {
            // THE FRAMES AHEAD ARE QUEUED BEFORE THIS ONE IS TAKEN, SO THE SHARED THREADS DECODE THEM WHILE THIS THREAD DECODES IT
            try {
                while (this.walkFailure == null && this.lookahead.wants() && this.data.hasRemaining()) this.locate();
            } catch (final CodecException e) {
                this.walkFailure = e;
            }
            this.compose(this.lookahead.take());
            return this.directOut;
        }
        this.delivered = true;
        // A STILL DECODES ONCE ON THIS THREAD: A REPLAY AFTER reset() HANDS BACK THE SAME BYTES, AND THE DECODE STATE IS DROPPED
        if (this.directOut == null) {
            LOGGER.debug(IT, "Decoding static {} frame {}x{} (alpha chunk={})",
                    FourCC.fourCCString(this.bitstreamFourCC), this.canvasWidth, this.canvasHeight, this.alpha != null);
            final Frame still = new Frame(this.repairWarned);
            still.fourCC = this.bitstreamFourCC;
            still.bits = this.bitstream;
            still.alph = this.alpha;
            still.width = this.canvasWidth;
            still.height = this.canvasHeight;
            still.decode();
            this.directOut = ByteBuffer.allocateDirect(this.canvasWidth * this.canvasHeight * 4).order(LE);
            this.directOutInts = this.directOut.asIntBuffer();
            this.handOff(still.pixels, 0, 0, this.canvasWidth, this.canvasHeight);
        }
        return this.directOut.clear();
    }

    @Override
    protected boolean rewind() {
        // STILLS KEEP THEIR BITSTREAM SLICED, SO ONLY THE DELIVERY FLAG MATTERS; THE ANIMATED CANVAS RESTARTS
        // FULLY TRANSPARENT (THE ANIM BACKGROUND COLOR IS ONLY A HINT AND IS NEVER APPLIED), SO THE WHOLE CANVAS IS HANDED OFF AGAIN
        this.data.position(this.bodyStart);
        this.delivered = false;
        // THE FRAMES AHEAD ARE DROPPED ONCE NO JOB RUNS, SO THEIR SCRATCH JOINS THE FREE LIST FOR THE NEXT PASS (A LOCAL: A RACING
        // close() DROPS THE LIST)
        final ArrayDeque<Frame> free = this.free;
        if (this.animated && free != null) for (final Frame frame: this.lookahead.clear()) free.push(frame);
        this.walkFailure = null;
        this.frames = 0; // THE FRAME CAP AND THE FILL BUDGET BOUND ONE PASS, NOT THE LIFETIME OF A FOREVER-LOOPING READER
        this.filled = 0L;
        this.disposedX = 0;
        this.disposedY = 0;
        this.disposedW = this.canvasWidth;
        this.disposedH = this.canvasHeight;
        // ONE READ OF THE CANVAS, WHICH A RACING close() MAY DROP
        final int[] canvas = this.canvas;
        if (canvas != null) Arrays.fill(canvas, 0);
        return true;
    }

    @Override
    protected void dispose() {
        // A CLOSED READER THE HOST KEEPS AROUND MUST NOT PIN ITS CANVAS, SCRATCH OR DIRECT BUFFERS. close() MAY COME FROM ANOTHER
        // THREAD WHILE THIS ONE DECODES: THE LOOKAHEAD WAITS OUT ITS RUNNING JOBS, AND THE REST IS DROPPED BY REFERENCE, NEVER WALKED
        if (this.animated) this.lookahead.close();
        this.free = null;
        this.walkFailure = null;
        this.canvas = null;
        this.directOut = null;
        this.directOutInts = null;
    }

    // DECODE
    // LOCATES THE NEXT ANMF, CHECKS ITS HEADER AND QUEUES ITS DECODE, OR ANSWERS FALSE PAST THE LAST ONE. A HEADER ERROR
    // TRAVELS WITH ITS FRAME, SO THE next() OF THAT FRAME THROWS IT AS BEFORE
    private boolean locate() throws CodecException {
        // ANIM, METADATA AND UNKNOWN CHUNKS WERE ALREADY READ BY scan()
        while (this.data.hasRemaining()) {
            final Chunk c = chunk(this.data);
            if (c.fourCC() != FourCC.ANMF) continue;
            if (++this.frames > Limits.MAX_FRAMES)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_FRAME_LIMIT) + "Failed to read the WEBP animation due to frame count over the limit: " + this.frames + " (max " + Limits.MAX_FRAMES + ")");

            // A LOCAL: A close() FROM ANOTHER THREAD DROPS THE FREE LIST, AND THE CLOSED LOOKAHEAD THEN DROPS THE OFFER
            final ArrayDeque<Frame> free = this.free;
            final Frame frame = free == null || free.isEmpty() ? new Frame(this.repairWarned) : free.pop();
            try {
                frame.parse(this.data.slice(c.at(), c.size()), this.canvasWidth, this.canvasHeight);
            } catch (final CodecException e) {
                frame.refused = e;
            }
            this.lookahead.offer(frame);
            return true;
        }
        return false;
    }

    // COMPOSES A DECODED FRAME ONTO THE CANVAS AND HANDS OFF WHAT CHANGED, IN FRAME ORDER, THEN RECYCLES ITS SCRATCH
    private void compose(final Frame frame) throws CodecException {
        // ZERO-BIT FILLS ARE CHARGED AS EACH FRAME IS CONSUMED, SO THE FRAMES DECODED AHEAD NEVER CHANGE WHICH ONE FAILS
        this.filled += frame.fill;
        if (this.filled > MAX_PASS_FILL_PIXELS) {
            this.free.push(frame);
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_FILL_BUDGET) + "Failed to decode the WEBP animation due to solid frames over the per-pass budget: "
                    + this.filled + " pixels (max " + MAX_PASS_FILL_PIXELS + "), lower the resolution of the animation");
        }

        // THE FRAME DECODED BEFORE THE CANVAS EXISTS, SO A REFUSED FIRST FRAME NEVER PAYS FOR IT
        if (this.canvas == null) {
            this.canvas = new int[this.canvasWidth * this.canvasHeight];
            this.directOut = ByteBuffer.allocateDirect(this.canvas.length * 4).order(LE);
            this.directOutInts = this.directOut.asIntBuffer();
            this.disposedX = 0;
            this.disposedY = 0;
            this.disposedW = this.canvasWidth;
            this.disposedH = this.canvasHeight;
        }

        // COMPOSITE: THE RECTANGLE WAS PROVEN INSIDE THE CANVAS, SO NO ROW NEEDS CLIPPING
        final int[] pixels = frame.pixels;
        final int frameX = frame.x;
        final int frameY = frame.y;
        final int frameW = frame.width;
        final int frameH = frame.height;
        final boolean blend = frame.blend;
        for (int y = 0; y < frameH; y++) {
            final int src = y * frameW;
            final int dst = (frameY + y) * this.canvasWidth + frameX;
            if (!blend) {
                System.arraycopy(pixels, src, this.canvas, dst, frameW);
                continue;
            }
            for (int x = 0; x < frameW; x++) this.canvas[dst + x] = DataTool.blendOver(pixels[src + x], this.canvas[dst + x]);
        }
        // HAND OFF THE RECTANGLE THE PREVIOUS DISPOSAL CLEARED AND THIS FRAME'S, EACH ON ITS OWN, SO TWO DISTANT
        // RECTANGLES NEVER COST THE CANVAS BETWEEN THEM
        this.handOff(this.canvas, this.disposedX, this.disposedY, this.disposedW, this.disposedH);
        this.handOff(this.canvas, frameX, frameY, frameW, frameH);
        // AN ANIMATION OF ONE FRAME IS A STILL IMAGE: ITS ANMF DURATION TIMES NOTHING
        this.delayMs = this.scan.frameCount() > 1 ? Limits.delay(frame.duration) : 0L;
        // DISPOSAL CLEARS THE RECTANGLE TO TRANSPARENT FOR THE NEXT FRAME, WHICH HANDS IT OFF
        this.disposedX = frameX;
        this.disposedY = frameY;
        this.disposedW = frame.dispose ? frameW : 0;
        this.disposedH = frame.dispose ? frameH : 0;
        if (frame.dispose) Canvas.fill(this.canvas, this.canvasWidth, this.canvasHeight, frameX, frameY, frameW, frameH, 0);
        this.free.push(frame);
    }

    // HANDS A CHANGED RECTANGLE OF A CANVAS-SIZED PICTURE OFF AS BGRA, ROTATED INTO ITS EXIF ORIENTATION (THE MAPPING OF
    // DataTool.orient): SOURCE PIXEL (sx, sy) LANDS AT base + sx * dx + sy * dy, SO A SMALL FRAME NEVER RE-ORIENTS THE CANVAS
    private void handOff(final int[] src, final int x, final int y, final int w, final int h) {
        final int cw = this.canvasWidth;
        final int ch = this.canvasHeight;
        if (this.orientation == 1) {
            Canvas.write(src, cw, ch, x, y, w, h, this.directOutInts, this.directOut);
            this.changed(x, y, w, h);
            return;
        }
        final int ow = this.orientation >= 5 ? ch : cw;
        final int base, dx, dy;
        switch (this.orientation) {
            case 2 -> { base = cw - 1; dx = -1; dy = ow; }
            case 3 -> { base = (ch - 1) * ow + cw - 1; dx = -1; dy = -ow; }
            case 4 -> { base = (ch - 1) * ow; dx = 1; dy = -ow; }
            case 5 -> { base = 0; dx = ow; dy = 1; }
            case 6 -> { base = ch - 1; dx = ow; dy = -1; }
            case 7 -> { base = (cw - 1) * ow + ch - 1; dx = -ow; dy = -1; }
            default -> { base = (cw - 1) * ow; dx = -ow; dy = 1; } // 8, Tiff.orientation CLAMPS THE TAG TO 1..8
        }
        final int x0 = Math.max(0, x);
        final int y0 = Math.max(0, y);
        final int x1 = Math.min(cw, x + w);
        final int y1 = Math.min(ch, y + h);
        this.directOut.position(0).limit(cw * ch * 4);
        if (x1 <= x0 || y1 <= y0) return;
        for (int sy = y0; sy < y1; sy++) {
            for (int sx = x0; sx < x1; sx++) this.directOutInts.put(base + sx * dx + sy * dy, src[sy * cw + sx]);
        }
        // THE MAPPING ONLY ROTATES AND MIRRORS, SO THE TWO OPPOSITE CORNERS LAND ON OPPOSITE CORNERS OF THE CHANGED TARGET
        final int a = base + x0 * dx + y0 * dy;
        final int b = base + (x1 - 1) * dx + (y1 - 1) * dy;
        this.changed(Math.min(a % ow, b % ow), Math.min(a / ow, b / ow), Math.abs(a % ow - b % ow) + 1, Math.abs(a / ow - b / ow) + 1);
    }

    // CHUNK SCAN
    // WALKS THE CHUNKS AFTER VP8X ONCE: ANMF DURATIONS, THE ANIM LOOP COUNT AND THE ICCP, EXIF AND XMP METADATA, EACH
    // KEPT ONCE (THE FIRST CHUNK WINS). A MALFORMED CHUNK ENDS THE WALK AND IS LEFT FOR THE STRICT WALKS TO REPORT
    private LegacyImageData.Scan scan(final ByteBuffer buffer) {
        final List<Long> delays = new ArrayList<>();
        int loops = -1;
        int dropped = 0;
        try {
            // ONE FRAME PAST THE CAP IS ENOUGH: THE DECODER REFUSES THAT FRAME ANYWAY
            while (buffer.hasRemaining() && delays.size() <= Limits.MAX_FRAMES) {
                final Chunk c = chunk(buffer);
                final String key = switch (c.fourCC()) {
                    case FourCC.ICCP -> CodecsAPI.METAKEY_ICC_PROFILE;
                    case FourCC.EXIF -> CodecsAPI.METAKEY_EXIF;
                    case FourCC.XMP -> CodecsAPI.METAKEY_XMP;
                    default -> null;
                };
                if (c.fourCC() == FourCC.ANMF) {
                    // EVERY ANMF COUNTS, EVEN A SHORT ONE THE DECODER WILL REFUSE, SO BOTH WALKS AGREE ON THE FRAME COUNT
                    delays.add(Limits.delay(c.size() >= ANMF_HEADER_BYTES ? DataTool.u24(buffer, c.at() + 12, LE) : 0L));
                } else if (c.fourCC() == FourCC.ANIM && this.animated && loops < 0 && c.size() >= ANIM_BYTES) {
                    // THE SPEC IGNORES AN ANIM CHUNK WHEN THE VP8X ANIMATION FLAG IS CLEAR
                    loops = DataTool.u16(buffer, c.at() + 4, LE);
                } else if (key != null && this.metadata.value(key) == null) {
                    if (c.size() > MAX_METADATA_BYTES) {
                        dropped++;
                        continue;
                    }
                    // SOME WRITERS KEEP JPEG'S "Exif\0\0" PREFIX, WHILE THE PUBLISHED EXIF STARTS AT ITS TIFF HEADER. THE PREFIX MUST LIE
                    // INSIDE THE CHUNK: A SHORTER CHUNK WOULD MATCH ACROSS ITS PAD BYTE AND LEAVE A NEGATIVE PAYLOAD
                    final int skip = key.equals(CodecsAPI.METAKEY_EXIF) && c.size() >= EXIF_PREFIX.length
                            && DataTool.startsWith(buffer, c.at(), EXIF_PREFIX) ? EXIF_PREFIX.length : 0;
                    final byte[] payload = new byte[c.size() - skip];
                    buffer.get(c.at() + skip, payload);
                    this.metadata.put(key, payload);
                    if (key.equals(CodecsAPI.METAKEY_EXIF)) this.metadata.put(CodecsAPI.METAKEY_ORIENTATION, Tiff.orientation(payload));
                    else if (key.equals(CodecsAPI.METAKEY_XMP)) Xmp.read(this.metadata, payload);
                }
            }
        } catch (final CodecException malformed) {
            // THE CHUNKS BEFORE THE DAMAGE STILL COUNT; THE STRICT WALKS REPORT THE DAMAGE WHEN THEY GET THERE
        }

        if (dropped > 0) LOGGER.warn(IT, "Skipped {} WEBP metadata chunks larger than {} bytes", dropped, MAX_METADATA_BYTES);
        if (loops >= 0) this.metadata.put(CodecsAPI.METAKEY_LOOP_COUNT, loops);
        // ONE FRAME IS A STILL IMAGE WHATEVER ITS ANMF DURATION OR ANIM LOOP COUNT DECLARE
        if (!this.animated || delays.size() <= 1) return LegacyImageData.Scan.EMPTY;
        final long[] delayArray = new long[delays.size()];
        for (int i = 0; i < delayArray.length; i++) delayArray[i] = delays.get(i);
        // THE ANIM LOOP COUNT ALREADY COUNTS PLAYS (0 LOOPS FOREVER); WITHOUT AN ANIM CHUNK THE ANIMATION PLAYS ONCE
        return LegacyImageData.Scan.of(delayArray, loops < 0 ? 1 : loops);
    }

    // UTILITY
    // READS THE CHUNK HEADER AT THE POSITION AND MOVES PAST THE BODY AND ITS PAD BYTE, WHICH THE LAST CHUNK MAY
    // OMIT; A BODY RUNNING PAST THE BUFFER (THE RIFF SIZE BOUNDS IT) IS TRUNCATION
    private static Chunk chunk(final ByteBuffer in) throws CodecException {
        if (in.remaining() < CHUNK_HEADER_BYTES)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_CHUNK_HEADER) + "Failed to read the WEBP chunk header due to truncated data: " + in.remaining() + " of " + CHUNK_HEADER_BYTES + " bytes");
        final int fourCC = in.getInt();
        final int size = in.getInt();
        if (size < 0 || size > in.remaining())
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_CHUNK_BODY) + "Failed to read the WEBP chunk due to truncated data: " + FourCC.fourCCString(fourCC) + " declared "
                    + Integer.toUnsignedString(size) + " bytes, " + in.remaining() + " available");
        final int at = in.position();
        in.position(Math.min(at + size + (size & 1), in.limit()));
        return new Chunk(fourCC, at, size);
    }

    // VALIDATES THE 5-BYTE VP8L HEADER (SIGNATURE, VERSION 0) AND RETURNS ITS PACKED 14-BIT SIZES AND ALPHA HINT
    private static int vp8lHeader(final ByteBuffer bitstream) throws CodecException {
        if (bitstream.limit() < VP8L_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8L_SMALL) + "Failed to read the VP8L header due to small bitstream: " + bitstream.limit());
        if ((bitstream.get(0) & 0xFF) != VP8L_SIGNATURE) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8L_SIGNATURE) + "Failed to read the VP8L header due to invalid signature");
        final int bits = (int) DataTool.u32(bitstream, 1, LE);
        if (bits >>> 29 != 0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8L_VERSION) + "Failed to read the VP8L header due to unsupported version: " + (bits >>> 29));
        return bits;
    }

    // HANDS BACK THE BITSTREAM PAST THE VP8L HEADER. OUTPUT BUFFERS ARE SIZED FROM THE CONTAINER WHILE THE HEADER
    // CARRIES ITS OWN SIZE, SO THE SPEC REQUIRES BOTH TO AGREE: A MISMATCH WOULD OVER/UNDERRUN THEM
    private static ByteBuffer vp8lBody(final ByteBuffer bitstream, final int w, final int h) throws CodecException {
        final int bits = vp8lHeader(bitstream);
        final int bw = (bits & 0x3FFF) + 1;
        final int bh = ((bits >> 14) & 0x3FFF) + 1;
        if (bw != w || bh != h) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_VP8L_MISMATCH) + "Failed to read the VP8L bitstream due to size mismatch with the container: bitstream is " + bw + "x" + bh + ", container declares " + w + "x" + h);
        return bitstream.slice(VP8L_HEADER_BYTES, bitstream.limit() - VP8L_HEADER_BYTES);
    }

    // NESTED TYPES
    // A RIFF CHUNK: ITS IDENTIFIER AND WHERE ITS BODY LIES IN THE SOURCE
    private record Chunk(int fourCC, int at, int size) {}

    // ONE FRAME AND THE SCRATCH IT DECODES WITH: PARSED ON THE READER THREAD, DECODED ON ANY THREAD (TOUCHING ONLY ITSELF),
    // COMPOSED AND RECYCLED BY THE READER THREAD. A STILL IS ONE FRAME AT THE ORIGIN
    private static final class Frame {
        private final boolean[] warned;    // THE READER'S VP8 REPAIR LATCH: FRAMES DECODING AT ONCE MAY EACH LOG IT ONCE
        // WHERE THE FRAME LIES AND HOW IT COMPOSES
        private int fourCC;
        private ByteBuffer bits;
        private ByteBuffer alph;
        private int x;
        private int y;
        private int width;
        private int height;
        private int duration;
        private boolean blend;
        private boolean dispose;
        private CodecException refused;    // THE HEADER CHECK IT FAILED, THROWN BY ITS DECODE
        // THE PIXELS AT STRIDE width (THE REUSED ARRAY MAY BE LONGER) AND THE ZERO-BIT FILL THEY COST
        private int[] pixels;
        private long fill;
        // DECODERS KEPT FOR THE NEXT FRAME THIS SCRATCH SERVES
        private VP8LosslessDecoder lossless;
        private VP8LossyDecoder lossy;
        private AlphaDecoder alpha;

        Frame(final boolean[] warned) {
            this.warned = warned;
        }

        // CHECKS THE 16-BYTE ANMF HEADER AND FINDS THE BITSTREAM AND OPTIONAL ALPH SUB-CHUNKS
        void parse(final ByteBuffer anmf, final int canvasWidth, final int canvasHeight) throws CodecException {
            this.refused = null;
            final int length = anmf.limit();
            if (length < ANMF_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_ANMF_TRUNCATED) + "Failed to read ANMF due to truncated data");

            // HALVED X/Y OFFSETS, MINUS-ONE SIZES AND THE DURATION AS 24-BIT FIELDS, THEN THE FLAGS
            this.x = DataTool.u24(anmf, 0, LE) * 2;
            this.y = DataTool.u24(anmf, 3, LE) * 2;
            this.width = DataTool.u24(anmf, 6, LE) + 1;
            this.height = DataTool.u24(anmf, 9, LE) + 1;
            // SPEC: THE FRAME RECTANGLE MUST LIE FULLY INSIDE THE CANVAS. THIS ALSO BOUNDS THE
            // PER-FRAME PIXEL ALLOCATION BY THE ALREADY-VALIDATED CANVAS SIZE
            if (this.x + this.width > canvasWidth || this.y + this.height > canvasHeight)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_ANMF_OUTSIDE) + "Failed to read ANMF due to frame outside canvas: " + this.width + "x" + this.height + " at (" + this.x + "," + this.y
                        + ") on " + canvasWidth + "x" + canvasHeight);
            this.duration = DataTool.u24(anmf, 12, LE);
            final int flags = anmf.get(15) & 0xFF;
            this.blend = (flags & 0x02) == 0;
            this.dispose = (flags & 0x01) != 0;

            // SUB-CHUNKS: OPTIONAL ALPH, THEN VP8 OR VP8L. SIZES ARE UNSIGNED AND ATTACKER-CONTROLLED: ONE PAST THE BODY ENDS THE WALK
            this.bits = null;
            this.alph = null;
            this.fourCC = 0;
            int off = ANMF_HEADER_BYTES;
            while (off + CHUNK_HEADER_BYTES <= length) {
                final int fourCC = (int) DataTool.u32(anmf, off, LE);
                final long size = DataTool.u32(anmf, off + 4, LE);
                final int body = off + CHUNK_HEADER_BYTES;
                if (size > length - body) break;
                if (fourCC == FourCC.VP8 || fourCC == FourCC.VP8L) {
                    this.fourCC = fourCC;
                    this.bits = anmf.slice(body, (int) size);
                } else if (fourCC == FourCC.ALPH) {
                    this.alph = anmf.slice(body, (int) size);
                }
                off = body + (int) size + (int) (size & 1);
            }
            if (this.bits == null || !this.bits.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBPREADER_ANMF_NO_SUBCHUNK) + "Failed to read ANMF due to missing VP8/VP8L sub-chunk");

            LOGGER.debug(IT, "Located ANMF: codec={} pos=({},{}) size={}x{} duration={}ms blend={} dispose={} alpha={}",
                    FourCC.fourCCString(this.fourCC), this.x, this.y, this.width, this.height, this.duration, this.blend, this.dispose, this.alph != null);
        }

        // DECODES THE VP8 OR VP8L BITSTREAM, WITH ITS OPTIONAL ALPH PLANE, INTO THE REUSED PIXEL ARRAY
        Frame decode() throws CodecException {
            if (this.refused != null) throw this.refused;
            final int w = this.width;
            final int h = this.height;
            if (this.fourCC == FourCC.VP8L) {
                if (this.lossless == null) this.lossless = new VP8LosslessDecoder();
                this.pixels = this.lossless.decode(vp8lBody(this.bits, w, h), w, h, this.pixels);
                this.fill = this.lossless.fill();
                return this;
            }
            if (this.lossy == null) this.lossy = new VP8LossyDecoder();
            this.pixels = this.lossy.decode(this.bits, w, h, this.warned, this.pixels);
            this.fill = 0L;
            if (this.alph != null && this.alph.hasRemaining()) {
                if (this.alpha == null) this.alpha = new AlphaDecoder();
                AlphaDecoder.applyAlpha(this.pixels, this.alpha.decode(this.alph, w, h), w * h);
                this.fill = this.alpha.fill();
            }
            return this;
        }
    }

    // RIFF CHUNK IDENTIFIERS AS LITTLE-ENDIAN INTS, PLUS THEIR ASCII SPELLING
    static final class FourCC {
        static final int VP8 = 0x20385056; // 'VP8 '
        static final int VP8L = 0x4C385056; // 'VP8L'
        static final int VP8X = 0x58385056; // 'VP8X'
        static final int ANIM = 0x4D494E41; // 'ANIM'
        static final int ANMF = 0x464D4E41; // 'ANMF'
        static final int ALPH = 0x48504C41; // 'ALPH'
        static final int ICCP = 0x50434349; // 'ICCP'
        static final int EXIF = 0x46495845; // 'EXIF'
        static final int XMP = 0x20504D58; // 'XMP '

        private FourCC() {}

        // DECODES THE FOUR LITTLE-ENDIAN ASCII BYTES OF A CHUNK IDENTIFIER. A BYTE OUTSIDE PRINTABLE ASCII BECOMES '?' SO A
        // CRAFTED IDENTIFIER CANNOT BREAK A LOG LINE OR AN EXCEPTION MESSAGE
        static String fourCCString(final int fourCC) {
            final char[] name = new char[4];
            for (int i = 0; i < 4; i++) {
                final int b = (fourCC >> (i * 8)) & 0xFF;
                name[i] = b >= 0x20 && b <= 0x7E ? (char) b : '?';
            }
            return new String(name);
        }
    }
}
