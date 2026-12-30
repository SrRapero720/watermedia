package org.watermedia.api.codecs.png;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.common.png.FCTL;
import org.watermedia.api.codecs.common.png.FDAT;
import org.watermedia.api.codecs.common.png.IDAT;
import org.watermedia.api.codecs.png.PngDemuxer.FramePacket;
import org.watermedia.api.codecs.png.PngDemuxer.Header;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static org.watermedia.api.codecs.common.png.BKGD.scaleTo8Bit;
import static org.watermedia.api.codecs.png.PngDemuxer.ADAM7_X_START;
import static org.watermedia.api.codecs.png.PngDemuxer.ADAM7_X_STEP;
import static org.watermedia.api.codecs.png.PngDemuxer.ADAM7_Y_START;
import static org.watermedia.api.codecs.png.PngDemuxer.ADAM7_Y_STEP;
import static org.watermedia.api.codecs.png.PngDemuxer.checkCrc;
import static org.watermedia.api.codecs.png.PngDemuxer.passSize;

/**
 * Decodes the packets of {@link PngDemuxer} into BGRA, or any packet that holds a whole PNG file, of which it shows the
 * first picture. A still image decodes on the calling thread and upcoming APNG frames may decode ahead on the shared
 * codec threads.
 */
public final class PngDecoder extends CanvasDecoder {
    // FILTER TYPES (FILTER METHOD 0)
    private static final int FILTER_NONE = 0;
    private static final int FILTER_SUB = 1;
    private static final int FILTER_UP = 2;
    private static final int FILTER_AVERAGE = 3;
    private static final int FILTER_PAETH = 4;

    // FRAMES IN ORDER: THE ONES THE LOOKAHEAD HOLDS, THEN THE ONES IT HAS NO ROOM FOR YET, AND THE SCRATCH NO FRAME HOLDS
    private final Lookahead<Job, Job> lookahead;
    private final ArrayDeque<Job> ahead = new ArrayDeque<>();
    private final ArrayDeque<Job> waiting = new ArrayDeque<>();
    private final ArrayDeque<Scratch> free = new ArrayDeque<>();
    private boolean failed; // A FRAME WAS REFUSED: NOTHING AFTER IT DECODES UNTIL flush()
    private boolean closed;

    // CANVAS / OUTPUT (1-D ARGB INT BUFFERS), RESERVED BY THE FIRST FRAME
    private final int width;
    private final int height;
    private int[] canvas;    // COMPOSITED CANVAS (ARGB), STRIDE = width
    private int[] saved;     // PACKED SNAPSHOT OF THE FRAME RECTANGLE FOR DISPOSE_OP_PREVIOUS
    private ByteBuffer out;  // BGRA RESULT, REUSED
    private IntBuffer outInts;
    private boolean blank = true; // NOTHING WAS DRAWN SINCE THE CANVAS WAS CLEARED, SO THE NEXT HAND-OFF WRITES ALL OF IT
    // THE RECTANGLE THE LAST DISPOSAL CHANGED, HANDED OFF AGAIN WITH THE NEXT FRAME (EMPTY WHEN NOTHING WAS DISPOSED)
    private int disposedX, disposedY, disposedW, disposedH;

    /** Creates a decoder that needs nothing but the packets of the track. */
    public PngDecoder(final MediaInfo.Track track) {
        super(track);
        this.width = track.width();
        this.height = track.height();
        // THE JOB DECODES ITS FRAME INTO ITS SCRATCH ON ANY THREAD, TOUCHING NOTHING ELSE OF THE DECODER
        this.lookahead = new Lookahead<>(Lookahead.depth(4L * this.width * this.height), job -> {
            inflateFrame(job.frame(), job.scratch(), job.scratch().pixels);
            return job;
        });
    }

    // PUBLIC API
    @Override
    public synchronized void packet(final Packet packet) throws IOException {
        if (packet == null) {
            this.checkOpen();
            return;
        }
        try {
            this.checkOpen();
            if (this.failed) {
                packet.close();
                return;
            }
            final FramePacket frame = packet instanceof final FramePacket own ? own : (FramePacket) new PngDemuxer(packet.data()).read();
            if (frame.header.ihdr().width() != this.width || frame.header.ihdr().height() != this.height)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_SIZE) + "Failed to decode the PNG frame, it belongs to a picture of " + frame.header.ihdr().width() + "x"
                        + frame.header.ihdr().height() + " and the track is " + this.width + "x" + this.height);
            this.waiting.addLast(new Job(frame, packet, null));
        } catch (final IOException | RuntimeException e) {
            packet.close();
            throw e;
        }
        this.lend();
    }

    @Override
    public synchronized void flush() {
        this.drop();
        this.failed = false;
        this.disposedW = 0;
        this.disposedH = 0;
        this.blank = true; // THE FIRST FRAME CLEARS THE CANVAS WITH THE BACKGROUND OF ITS OWN HEADER
    }

    @Override
    public synchronized void close() {
        super.close();
        if (this.closed) return;
        this.closed = true;
        // ONCE THE LOOKAHEAD IS CLOSED NO JOB RUNS ANY MORE, SO EVERY INFLATER ENDS HERE
        this.lookahead.close();
        this.drop();
        for (final Scratch scratch: this.free) scratch.inflater.end();
        this.free.clear();
        // A CALLER STILL HOLDING THE CLOSED DECODER KEEPS NO CANVAS, SNAPSHOT OR SCRATCH ALIVE
        this.canvas = null;
        this.saved = null;
        this.out = null;
        this.outInts = null;
    }

    // INTERNAL API
    @Override
    public synchronized boolean wants() { return this.waiting.isEmpty() && this.lookahead.wants(); }

    // PROTECTED HOOKS
    @Override
    protected synchronized ByteBuffer compose() throws IOException {
        this.checkOpen();
        this.lend();
        Job job = this.ahead.pollFirst();
        final boolean animated = job != null;
        if (!animated) {
            // A STILL IMAGE OR A REFUSED FRAME NEVER REACHES THE LOOKAHEAD
            job = this.waiting.pollFirst();
            if (job == null) return null;
        }
        final FramePacket frame = job.frame();
        final FCTL fctl = frame.fctl;
        try {
            if (animated) {
                try {
                    this.lookahead.take();
                } finally {
                    this.free.addFirst(job.scratch());
                }
            } else if (frame.failure != null) {
                throw frame.failure;
            }

            // THE CANVAS WAITS FOR THE FIRST FRAME THAT NEEDS IT, SO A DECODER THAT ONLY SEES REFUSED ONES COSTS NOTHING. A FIRST
            // FRAME STARTS FROM THE bKGD COLOR, OR TRANSPARENT
            final boolean created = this.canvas == null;
            if (created) {
                this.canvas = new int[this.width * this.height];
                this.out = ByteBuffer.allocateDirect(this.canvas.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                this.outInts = this.out.asIntBuffer();
            }
            if (animated && (this.blank || frame.key())) {
                this.blank = true;
                this.disposedW = 0;
                this.disposedH = 0;
                if (!created || frame.header.background() != 0) Arrays.fill(this.canvas, frame.header.background());
            }

            if (animated) {
                // SNAPSHOT FOR DISPOSE_OP_PREVIOUS AND BLEND ONTO THE CANVAS
                if ((fctl.dispose() & 0xFF) == FCTL.DISPOSE_OP_PREVIOUS)
                    this.saved = Canvas.save(this.canvas, this.saved, this.width, this.height, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
                this.blend(job.scratch().pixels, fctl);
            } else {
                // A STILL IMAGE DECODES STRAIGHT INTO THE CANVAS, ON THIS THREAD
                final Scratch scratch = this.free.isEmpty() ? new Scratch() : this.free.removeFirst();
                try {
                    inflateFrame(frame, scratch, this.canvas);
                } finally {
                    this.free.addFirst(scratch);
                }
            }
        } catch (final IOException e) {
            // A FRAME THAT FAILS ENDS THE PASS: THE ONES BEHIND IT ARE DROPPED
            this.drop();
            this.failed = true;
            throw e;
        } finally {
            job.owner().close();
        }

        // THE HAND-OFF REFRESHES ONLY THE RECTANGLES THE PREVIOUS DISPOSAL AND THIS FRAME CHANGED, EACH ON ITS OWN, SO TWO
        // DISTANT RECTANGLES NEVER COST THE CANVAS BETWEEN THEM
        if (!animated || this.blank) {
            Canvas.write(this.canvas, this.width, this.height, 0, 0, this.width, this.height, this.outInts, this.out);
            this.changed(0, 0, this.width, this.height);
        } else {
            Canvas.write(this.canvas, this.width, this.height, this.disposedX, this.disposedY, this.disposedW, this.disposedH, this.outInts, this.out);
            Canvas.write(this.canvas, this.width, this.height, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height(), this.outInts, this.out);
            this.changed(this.disposedX, this.disposedY, this.disposedW, this.disposedH);
            this.changed(fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
        }
        this.blank = false;
        this.shown(job.owner().timeMs(), job.owner().durationMs());

        // DISPOSE THE FRAME RECTANGLE FOR THE NEXT ONE: LEFT ALONE, FILLED WITH THE BACKGROUND OR RESTORED FROM THE SNAPSHOT
        if (!animated) return this.out;
        final int dispose = fctl.dispose() & 0xFF;
        this.disposedX = fctl.xOffset();
        this.disposedY = fctl.yOffset();
        this.disposedW = dispose == FCTL.DISPOSE_OP_NONE ? 0 : fctl.width();
        this.disposedH = dispose == FCTL.DISPOSE_OP_NONE ? 0 : fctl.height();
        if (dispose == FCTL.DISPOSE_OP_BACKGROUND)
            Canvas.fill(this.canvas, this.width, this.height, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height(), frame.header.background());
        else if (dispose == FCTL.DISPOSE_OP_PREVIOUS)
            Canvas.restore(this.canvas, this.saved, this.width, this.height, fctl.xOffset(), fctl.yOffset(), fctl.width(), fctl.height());
        return this.out;
    }

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_CLOSED) + "Failed to use the PNG decoder, it is closed");
    }

    // HANDS THE WAITING APNG FRAMES TO THE LOOKAHEAD WHILE IT HAS ROOM, SO PACKETS FED IN BULK NEVER HOLD MORE SCRATCH THAN ITS DEPTH
    private void lend() {
        while (!this.waiting.isEmpty() && this.waiting.peekFirst().frame().fctl != null && this.lookahead.wants()) {
            final Job next = this.waiting.removeFirst();
            final int pixels = next.frame().width * next.frame().height;
            final Scratch scratch = this.free.isEmpty() ? new Scratch() : this.free.removeFirst();
            if (scratch.pixels.length < pixels) scratch.pixels = new int[pixels];
            final Job job = new Job(next.frame(), next.owner(), scratch);
            this.ahead.addLast(job);
            this.lookahead.offer(job);
        }
    }

    // FORGETS EVERY FRAME NOT SHOWN YET. CLEARING THE LOOKAHEAD WAITS FOR THE JOBS STILL RUNNING (ONE BOUNDED FRAME DECODE AT
    // MOST), SO NO JOB READS A PACKET AFTERWARDS AND EVERY SCRATCH IS FREE AGAIN
    private void drop() {
        this.lookahead.clear();
        for (final Job job: this.ahead) {
            this.free.addFirst(job.scratch());
            job.owner().close();
        }
        this.ahead.clear();
        for (final Job job: this.waiting) job.owner().close();
        this.waiting.clear();
    }

    // THE FRAME PIXELS ARE PACKED AT THE FRAME WIDTH, THE CANVAS AT ITS OWN. FCTL.validate ALREADY REFUSED ANY OTHER OP: OVER
    // COMPOSITES, SOURCE REPLACES ALPHA INCLUDED
    private void blend(final int[] pixels, final FCTL fctl) {
        final int[] canvas = this.canvas;
        final int w = fctl.width();
        final boolean over = (fctl.blend() & 0xFF) == FCTL.BLEND_OP_OVER;
        for (int y = 0; y < fctl.height(); y++) {
            final int src = y * w;
            final int dst = (fctl.yOffset() + y) * this.width + fctl.xOffset();
            if (!over) System.arraycopy(pixels, src, canvas, dst, w);
            else for (int x = 0; x < w; x++) canvas[dst + x] = DataTool.blendOver(pixels[src + x], canvas[dst + x]);
        }
    }

    // UTILITY
    // INFLATES, UNFILTERS AND CONVERTS A FRAME INTO pixels (PACKED AT THE FRAME WIDTH), THEN APPLIES GAMMA AND THE bKGD FLATTEN.
    // IT TOUCHES ONLY THE FRAME AND ITS SCRATCH, SO ANY THREAD MAY RUN IT
    private static void inflateFrame(final FramePacket frame, final Scratch scratch, final int[] pixels) throws CodecException {
        // THE IDAT/fdAT PAYLOADS FEED THE INFLATER STRAIGHT FROM THE SOURCE AS THE ROWS NEED THEM, THROUGH THE STAGE
        if (scratch.stage.length < frame.batch) scratch.stage = new byte[frame.batch];
        scratch.chunks = frame.source.duplicate();
        scratch.input = frame.source.duplicate();
        scratch.inflater.reset();
        scratch.stagePos = 0;
        scratch.stageEnd = 0;
        scratch.cursor = frame.start;

        final Header header = frame.header;
        final int width = frame.width;
        final int height = frame.height;
        if (header.ihdr().interlace() == 0) {
            decodePass(frame, scratch, pixels, 0, 0, 1, 1, width, height);
        } else {
            // THE ADAM7 PASSES FOLLOW EACH OTHER IN THE STREAM AND AN EMPTY PASS CARRIES NO ROWS
            for (int pass = 0; pass < 7; pass++) {
                final int pw = passSize(width, ADAM7_X_START[pass], ADAM7_X_STEP[pass]);
                final int ph = passSize(height, ADAM7_Y_START[pass], ADAM7_Y_STEP[pass]);
                if (pw > 0 && ph > 0)
                    decodePass(frame, scratch, pixels, ADAM7_X_START[pass], ADAM7_Y_START[pass], ADAM7_X_STEP[pass], ADAM7_Y_STEP[pass], pw, ph);
            }
        }
        // THE STREAM ENDS WITH THE LAST ROW: ONE BYTE MORE IS A DECOMPRESSION BOMB OR A BROKEN FILE
        if (inflate(frame, scratch, scratch.row, 1) > 0)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_INFLATE_OVERSIZE) + "Failed to inflate the PNG image data due to size over the expected (" + frame.filtered + " bytes)");
        // DATA PAST THE END OF THE STREAM IS IGNORED, WHILE ITS CHUNKS ARE STILL CHECKED
        while (scratch.cursor < frame.end) feed(frame, scratch);
        // THE SCRATCH OUTLIVES THE FRAME, THE SOURCE MUST NOT
        scratch.chunks = null;
        scratch.input = null;

        final int[] lut = header.gamma();
        if (lut != null) {
            for (int i = 0, count = width * height; i < count; i++) {
                final int argb = pixels[i];
                pixels[i] = (argb & 0xFF000000) | (lut[(argb >>> 16) & 0xFF] << 16) | (lut[(argb >>> 8) & 0xFF] << 8) | lut[argb & 0xFF];
            }
        }

        // PRESENTING AGAINST bKGD: A FRAME BLENDED OVER THE ALREADY OPAQUE CANVAS NEEDS NO FLATTENING, WHILE A
        // STATIC PICTURE OR A SOURCE-BLENDED FRAME REPLACES THE CANVAS AND IS FLATTENED ONTO THE BACKGROUND FIRST
        if (!header.flatten() || frame.fctl != null && (frame.fctl.blend() & 0xFF) == FCTL.BLEND_OP_OVER) return;
        final int background = header.background();
        final int bgR = (background >> 16) & 0xFF;
        final int bgG = (background >> 8) & 0xFF;
        final int bgB = background & 0xFF;
        for (int i = 0, count = width * height; i < count; i++) {
            final int argb = pixels[i];
            final int alpha = argb >>> 24;
            if (alpha == 255) continue;
            final int outR = (((argb >>> 16) & 0xFF) * alpha + bgR * (255 - alpha)) / 255;
            final int outG = (((argb >>> 8) & 0xFF) * alpha + bgG * (255 - alpha)) / 255;
            final int outB = ((argb & 0xFF) * alpha + bgB * (255 - alpha)) / 255;
            pixels[i] = 0xFF000000 | (outR << 16) | (outG << 8) | outB;
        }
    }

    // INFLATES AND UNFILTERS THE ROWS OF ONE PASS INTO pixels, PACKED AT THE FRAME WIDTH
    private static void decodePass(final FramePacket frame, final Scratch scratch, final int[] pixels, final int xStart, final int yStart,
                                   final int xStep, final int yStep, final int passWidth, final int passHeight) throws CodecException {
        final Header header = frame.header;
        final int bytesPerPixel = header.bytesPerPixel();
        final int stride = frame.width;
        final int rowBytes = header.rowBytes(passWidth) + 1;
        if (scratch.row.length < rowBytes) {
            scratch.row = new byte[rowBytes];
            scratch.prior = new byte[rowBytes];
        }
        byte[] current = scratch.row;
        byte[] previous = scratch.prior;
        // THE ROW ABOVE THE FIRST ONE OF A PASS READS AS ZEROS
        Arrays.fill(previous, 0, rowBytes, (byte) 0);

        // tRNS KEYS SCALED TO 8 BITS FOR THE DEPTH-8 ROW WRITERS, -1 WITHOUT ONE
        final boolean keyed = header.trns() != null && header.ihdr().depth() == 8;
        final int keyGray = keyed ? header.trns().gray() : -1;
        final int keyR = keyed ? header.trns().red() : -1;
        final int keyG = keyed ? header.trns().green() : -1;
        final int keyB = keyed ? header.trns().blue() : -1;
        for (int passY = 0; passY < passHeight; passY++) {
            final int got = inflate(frame, scratch, current, rowBytes);
            if (got == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_UNFILTER_EOF_FILTER) + "Failed to unfilter the PNG image due to unexpected end of image data");
            if (got < rowBytes) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_UNFILTER_EOF_ROW) + "Failed to unfilter the PNG image due to unexpected end of image data");
            unfilterRow(current, previous, rowBytes, bytesPerPixel);

            // A ROW WRITER PER COLOR TYPE AND DEPTH
            final int rowBase = (yStart + passY * yStep) * stride;
            switch (header.ihdr().depth()) {
                case 8 -> {
                    switch (header.color()) {
                        case TRUECOLOR_ALPHA -> writeRow8TruecolorAlpha(current, pixels, rowBase, xStart, xStep, passWidth, stride);
                        case TRUECOLOR -> writeRow8Truecolor(current, pixels, rowBase, xStart, xStep, passWidth, stride, keyR, keyG, keyB);
                        case INDEXED -> writeRow8Indexed(current, pixels, rowBase, xStart, xStep, passWidth, stride, header.palette());
                        case GREYSCALE -> writeRow8Greyscale(current, pixels, rowBase, xStart, xStep, passWidth, stride, keyGray);
                        case GREYSCALE_ALPHA -> writeRow8GreyscaleAlpha(current, pixels, rowBase, xStart, xStep, passWidth, stride);
                        default -> { } // THE DEMUXER REFUSED THE FORBIDDEN TYPES
                    }
                }
                case 16 -> writeRow16(header, current, pixels, rowBase, xStart, xStep, passWidth);
                default -> writeRowPacked(header, current, pixels, rowBase, xStart, xStep, passWidth, stride);
            }

            final byte[] tmp = previous;
            previous = current;
            current = tmp;
        }
        scratch.row = current;
        scratch.prior = previous;
    }

    // COPIES THE NEXT n INFLATED BYTES INTO out FROM THE STAGE, AND FEWER COME BACK ONLY WHEN THE DEFLATE STREAM ENDED
    private static int inflate(final FramePacket frame, final Scratch scratch, final byte[] out, final int n) throws CodecException {
        int got = 0;
        while (got < n && (scratch.stagePos < scratch.stageEnd || refill(frame, scratch))) {
            final int take = Math.min(n - got, scratch.stageEnd - scratch.stagePos);
            System.arraycopy(scratch.stage, scratch.stagePos, out, got, take);
            scratch.stagePos += take;
            got += take;
        }
        return got;
    }

    // INFLATES THE NEXT BATCH INTO THE STAGE, FEEDING THE FRAME'S NEXT IDAT OR fdAT WHENEVER THE INFLATER RUNS DRY,
    // OR RETURNS FALSE ONCE THE DEFLATE STREAM ENDED
    private static boolean refill(final FramePacket frame, final Scratch scratch) throws CodecException {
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
                if (scratch.inflater.needsDictionary()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_INFLATE_DICT) + "Failed to inflate the PNG image data due to unsupported compression dictionary");
                if (scratch.inflater.needsInput()) {
                    if (feed(frame, scratch)) continue;
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_INFLATE_INCOMPLETE) + "Failed to inflate the PNG image data due to incomplete compressed data");
                }
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_INFLATE_STREAM) + "Failed to inflate the PNG image data due to invalid compressed data stream");
            }
        } catch (final DataFormatException e) {
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_INFLATE_FORMAT) + "Failed to inflate the PNG image data due to invalid compressed data: " + e.getMessage(), e);
        }
    }

    // HANDS THE FRAME'S NEXT NON-EMPTY IDAT OR fdAT TO THE INFLATER AFTER ITS CRC CHECK, OR RETURNS FALSE AT THE FRAME'S END.
    // THE DEMUXER ALREADY CHECKED EVERY ENVELOPE AND HANDLED THE OTHER CHUNKS, WHICH ARE STEPPED OVER
    private static boolean feed(final FramePacket frame, final Scratch scratch) throws CodecException {
        while (scratch.cursor < frame.end) {
            final int at = scratch.cursor;
            final int length = scratch.chunks.getInt(at);
            final int type = scratch.chunks.getInt(at + 4);
            scratch.cursor = at + 12 + length;
            if (type != IDAT.SIGNATURE && type != FDAT.SIGNATURE) continue;
            if (frame.crc) checkCrc(scratch.crc, scratch.input, at, length, type);
            // AN fdAT CARRIES ITS SEQUENCE NUMBER AHEAD OF THE DEFLATE DATA
            final int skip = type == FDAT.SIGNATURE ? 4 : 0;
            if (length == skip) continue;
            scratch.inflater.setInput(scratch.input.limit(at + 8 + length).position(at + 8 + skip));
            return true;
        }
        return false;
    }

    // 16-BIT SAMPLES KEEP THEIR HIGH BYTE, WHILE THE tRNS KEY IS MATCHED AT THE FULL 16 BITS. THE SAMPLES START PAST THE
    // FILTER BYTE AND THE PASS GEOMETRY KEEPS EVERY x INSIDE THE ROW
    private static void writeRow16(final Header header, final byte[] row, final int[] pixels, final int rowBase, final int xStart, final int xStep, final int passWidth) {
        final int end = rowBase + xStart + passWidth * xStep;
        int src = 1;
        switch (header.color()) {
            case TRUECOLOR_ALPHA -> {
                for (int x = rowBase + xStart; x < end; x += xStep, src += 8)
                    pixels[x] = ((row[src + 6] & 0xFF) << 24) | ((row[src] & 0xFF) << 16) | ((row[src + 2] & 0xFF) << 8) | (row[src + 4] & 0xFF);
            }
            case TRUECOLOR -> {
                final int keyR = header.trns() != null ? header.trns().red() : -1;
                final int keyG = header.trns() != null ? header.trns().green() : -1;
                final int keyB = header.trns() != null ? header.trns().blue() : -1;
                for (int x = rowBase + xStart; x < end; x += xStep, src += 6) {
                    final int r = ((row[src] & 0xFF) << 8) | (row[src + 1] & 0xFF);
                    final int g = ((row[src + 2] & 0xFF) << 8) | (row[src + 3] & 0xFF);
                    final int b = ((row[src + 4] & 0xFF) << 8) | (row[src + 5] & 0xFF);
                    final int alpha = r == keyR && g == keyG && b == keyB ? 0 : 255;
                    pixels[x] = (alpha << 24) | ((r >> 8) << 16) | ((g >> 8) << 8) | (b >> 8);
                }
            }
            case GREYSCALE -> {
                final int key = header.trns() != null ? header.trns().gray() : -1;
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
            default -> { } // INDEXED STOPS AT 8 BITS (PngDemuxer.validate)
        }
    }

    // DEPTHS 1, 2 AND 4, WHICH ONLY GREYSCALE AND INDEXED IMAGES USE (PngDemuxer.validate), WITH THE SAMPLES PAST THE FILTER BYTE
    private static void writeRowPacked(final Header header, final byte[] row, final int[] pixels, final int rowBase,
                                final int xStart, final int xStep, final int passWidth, final int imageWidth) throws CodecException {
        final int d = header.ihdr().depth();
        final int mask = (1 << d) - 1;
        int bitOffset = 8;

        for (int passX = 0; passX < passWidth; passX++) {
            final int x = xStart + passX * xStep;
            if (x >= imageWidth) break;
            final int sample = (row[bitOffset >> 3] >> (8 - (bitOffset & 7) - d)) & mask;
            bitOffset += d;

            pixels[rowBase + x] = switch (header.color()) {
                // tRNS HOLDS RAW SAMPLES AT THE IMAGE DEPTH, SO THE KEY IS MATCHED BEFORE SCALING TO 8 BITS
                case GREYSCALE -> {
                    final int gray = scaleTo8Bit(sample, d);
                    final int alpha = header.trns() != null && sample == header.trns().gray() ? 0 : 255;
                    yield (alpha << 24) | (gray << 16) | (gray << 8) | gray;
                }
                case INDEXED -> {
                    if (header.palette() == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_ROW_NO_PLTE) + "Failed to write the PNG row due to indexed color without PLTE");
                    yield header.palette()[sample];
                }
                default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_ROW_FORBIDDEN) + "Failed to write the PNG row due to forbidden color type: " + header.ihdr().colorType());
            };
        }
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
            default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_FILTER_UNKNOWN) + "Failed to unfilter the PNG row due to unknown filter type: " + filterType);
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
        if (lut == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDECODER_LUT_NO_PLTE) + "Failed to write the PNG row due to indexed color without PLTE");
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
    // ONE FRAME TO DECODE, THE LOOKAHEAD'S JOB: THE PACKET TO CLOSE ONCE NOBODY READS IT (THE FRAME ITSELF UNLESS A WHOLE FILE CAME
    // AS ONE) AND THE SCRATCH IT DECODES WITH (NULL UNTIL IT IS LENT ONE)
    private record Job(FramePacket frame, Packet owner, Scratch scratch) {}

    // THE MUTABLE STATE OF ONE FRAME DECODE, HELD BY ONE JOB AT A TIME: OWN VIEWS OF THE SOURCE (chunks WALKS THE HEADERS, input
    // FEEDS THE CRC AND THE INFLATER ONE PAYLOAD AT A TIME, NEVER COPIED), THE INFLATER, THE STAGE, THE ROWS AND THE APNG PIXELS
    private static final class Scratch {
        private final Inflater inflater = new Inflater();
        private final CRC32 crc = new CRC32();
        private ByteBuffer chunks;
        private ByteBuffer input;
        private byte[] stage = new byte[0]; // THE ROWS TAKE THEIR BYTES FROM [stagePos, stageEnd)
        private int stagePos;
        private int stageEnd;
        private byte[] row = new byte[0]; // BYTE 0 HOLDS THE FILTER TYPE, THE SCANLINE FOLLOWS
        private byte[] prior = new byte[0];
        private int[] pixels = new int[0]; // PACKED AT THE FRAME WIDTH, GROWN TO THE LARGEST FRAME
        private int cursor; // THE NEXT CHUNK feed() READS
    }
}
