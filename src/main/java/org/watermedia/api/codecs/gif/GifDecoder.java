package org.watermedia.api.codecs.gif;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.common.gif.GraphicExtension;
import org.watermedia.api.codecs.common.gif.ImageDescriptor;
import org.watermedia.api.codecs.gif.GifDemuxer.GifPacket;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Decodes the frames of a {@link GifDemuxer}, or a whole GIF file handed over as one packet, into BGRA. The LZW data of
 * the frames fed ahead decodes on shared codec threads while each picture is composed.
 */
public final class GifDecoder extends CanvasDecoder {
    static final int MAX_CODES = 4_096; // 12-BIT LZW CODES
    // INTERLACED RENDERING
    static final int[] PASS_STARTS = { 0, 4, 2, 1 };
    static final int[] PASS_INCREMENTS = { 8, 8, 4, 2 };
    private static final int SHORT_RUN = 16; // SHORTER STRINGS ARE COPIED BY HAND, LONGER ONES BY System.arraycopy

    // PACKETS NOT DECODING YET, IN ORDER. A WHOLE FILE STAYS AT THE HEAD, OPEN IN file, UNTIL ITS LAST FRAME IS COMPOSED
    private final ArrayDeque<Packet> waiting = new ArrayDeque<>();
    private GifDemuxer file;
    private GifPacket held;                // TAKEN FROM waiting BUT NOT ALLOWED TO DECODE AHEAD

    // THE FRAMES THE LOOKAHEAD HOLDS, IN THE SAME ORDER, AND THE SCRATCH THEY DECODE INTO
    private Lookahead<Job, Integer> lookahead;
    private long aheadPixels;              // CANVAS THE DEPTH OF THE LOOKAHEAD WAS SIZED BY
    private final ArrayDeque<Job> ahead = new ArrayDeque<>();
    private final ArrayDeque<Scratch> free = new ArrayDeque<>();
    private Scratch wide;                  // THE ONE SCRATCH OF FRAMES THAT NEED MORE INDICES THAN THE CANVAS HOLDS

    // CANVAS STATE: ALLOCATED ON THE FIRST FRAME, SO A STREAM WITHOUT FRAMES NEVER PAYS FOR IT
    private int[] canvas;
    private int[] restoreFrame;            // PACKED SNAPSHOT OF THE FRAME RECTANGLE FOR DISPOSAL METHOD 3
    private ByteBuffer directOut;
    private IntBuffer directOutInts;
    private GifPacket previous;            // THE FRAME ON THE CANVAS, NULL WHEN THE NEXT ONE STARTS IT
    private int frames;                    // FRAMES TAKEN IN THE CURRENT PASS
    private long decodedIndices;           // LZW INDICES DECODED IN THE CURRENT PASS
    private boolean closed;

    /** Creates a decoder for one GIF track. The size of a whole file wins over the track's. */
    public GifDecoder(final MediaInfo.Track track) { super(track); }

    // PUBLIC API
    @Override
    public synchronized void packet(final Packet packet) throws IOException {
        if (packet != null && this.closed) packet.close();
        this.checkOpen();
        if (packet == null) return;
        this.waiting.addLast(packet);
        this.locate();
    }

    @Override
    public synchronized void flush() {
        // THE FRAMES AHEAD ARE DROPPED ONCE NO JOB RUNS, SO THEIR SCRATCH IS FREE AGAIN AND NOBODY READS THE PACKETS
        if (this.lookahead != null) for (final Job job: this.lookahead.clear()) if (job.scratch() != null && job.scratch() != this.wide) this.free.push(job.scratch());
        this.drop();
    }

    @Override
    public synchronized void close() {
        super.close();
        this.closed = true;
        if (this.lookahead != null) this.lookahead.close();
        this.drop();
        this.lookahead = null;
        this.free.clear();
        this.wide = null;
        this.canvas = null;
        this.restoreFrame = null;
        this.directOut = null;
        this.directOutInts = null;
    }

    // INTERNAL API
    @Override
    public synchronized boolean wants() {
        return !this.closed && this.waiting.isEmpty() && this.held == null && (this.lookahead == null || this.lookahead.wants());
    }

    // PROTECTED HOOKS
    @Override
    protected synchronized ByteBuffer compose() throws IOException {
        this.checkOpen();
        this.locate();
        if (this.ahead.isEmpty()) return null;

        final Job job = this.ahead.removeFirst();
        final GifPacket packet = job.packet();
        final ImageDescriptor id = packet.id;
        final GraphicExtension gce = packet.gce;
        final MediaInfo.Track source = packet.track();
        final int width = source.width();
        final int height = source.height();
        this.frames++;
        try {
            final int decoded = this.lookahead.take();
            // A BUDGET OVER PICTURES CHARGES CANVAS BYTES, SO A FRAME FAR LARGER THAN A TINY CANVAS WOULD HIDE ITS LZW WORK FROM IT.
            // A PASS MAY DECODE TWO CANVASES PER FRAME PLUS ONE FRAME AT THE PIXEL CAP, WHICH NO REAL OVERHANG COMES NEAR
            this.decodedIndices += decoded;
            if (this.decodedIndices > Limits.MAX_PIXELS + 2L * this.frames * width * height)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DECODER_BUDGET) + "Failed to read the GIF frame due to frames far larger than the canvas: " + this.decodedIndices
                        + " indices over " + this.frames + " frames on a " + width + "x" + height + " canvas");

            // THE TRACK OF A COVER MAY NOT STATE THE SIZE OF ITS FILE
            final MediaInfo.Track own = this.track;
            if (own.width() != width || own.height() != height || own.format() != source.format())
                this.track = new MediaInfo.Track(own.index(), own.codec(), own.kind(), width, height, source.format(), source.bits(), source.color(), source.alpha(), own.cover(),
                        source.fps(), source.frameCount(), source.repeat(), 0, 0, own.bitrate(), own.language(), own.config());
            if (this.canvas == null || this.canvas.length != width * height) {
                this.canvas = new int[width * height];
                this.directOut = ByteBuffer.allocateDirect(this.canvas.length * 4).order(ByteOrder.LITTLE_ENDIAN);
                this.directOutInts = this.directOut.asIntBuffer();
            }
            final boolean first = this.previous == null;
            final ImageDescriptor p = first ? null : this.previous.id;
            boolean disposed = false;
            if (first) {
                Arrays.fill(this.canvas, gce != null && gce.transparentColorFlag() ? 0 : packet.background);
            } else {
                // DISPOSE THE PREVIOUS FRAME'S RECTANGLE: 2 RESTORES THE BACKGROUND (TRANSPARENT WHEN THAT FRAME WAS),
                // 3 THE SNAPSHOT TAKEN BEFORE IT WAS DRAWN
                final int disposal = this.previous.gce != null ? this.previous.gce.disposalMethod() : 0;
                if (disposal == 2)
                    Canvas.fill(this.canvas, width, height, p.left(), p.top(), p.width(), p.height(),
                            this.previous.gce.transparentColorFlag() ? 0 : packet.background);
                else if (disposal == 3 && this.restoreFrame != null)
                    Canvas.restore(this.canvas, this.restoreFrame, width, height, p.left(), p.top(), p.width(), p.height());
                disposed = disposal == 2 || disposal == 3;
            }
            if (gce != null && gce.disposalMethod() == 3)
                this.restoreFrame = Canvas.save(this.canvas, this.restoreFrame, width, height, id.left(), id.top(), id.width(), id.height());

            this.render(packet, job.scratch().indices, decoded);
            this.previous = packet;
            this.shown(job.timeMs(), job.durationMs());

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
        } finally {
            // THE INDICES ARE PAINTED, SO THE SCRATCH SERVES THE NEXT FRAME (THE WIDE ONE STAYS IN ITS OWN FIELD)
            if (job.scratch() != null && job.scratch() != this.wide) this.free.push(job.scratch());
            packet.close();
        }
    }

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_GIF_DECODER_CLOSED) + "Failed to use the GIF decoder, it is closed");
    }

    // CLOSES EVERY PACKET AND FORGETS THE CANVAS. NO JOB MAY RUN
    private void drop() {
        for (final Job job: this.ahead) job.packet().close();
        this.ahead.clear();
        if (this.held != null) this.held.close();
        this.held = null;
        for (final Packet packet: this.waiting) packet.close();
        this.waiting.clear();
        this.file = null;
        this.previous = null;
        this.frames = 0;
        this.decodedIndices = 0L;
    }

    // QUEUES THE FRAME DUE NOW AND AS MANY AHEAD AS THE LOOKAHEAD WANTS
    private void locate() throws IOException {
        while (true) {
            while (this.held == null) {
                final Packet head = this.waiting.peek();
                if (head == null) return;
                if (head instanceof final GifPacket frame) {
                    this.held = frame;
                    this.waiting.poll();
                    break;
                }
                // A WHOLE FILE. ITS DATA MUST OUTLIVE ITS FRAMES AHEAD, SO IT OPENS AND CLOSES WITH NONE LEFT
                if (this.file == null) {
                    if (!this.ahead.isEmpty()) return;
                    try {
                        this.file = new GifDemuxer(head.data());
                    } catch (final IOException | RuntimeException e) {
                        this.waiting.poll();
                        head.close();
                        throw e;
                    }
                }
                this.held = (GifPacket) this.file.packet();
                if (this.held != null) break;
                if (!this.ahead.isEmpty()) return;
                this.file = null;
                this.waiting.poll();
                head.close();
            }

            // A FRAME AHEAD THAT STARTS A CANVAS, MIGHT BREAK THE DECODE BUDGET OR NEEDS MORE SCRATCH THAN THE CANVAS THE DEPTH WAS
            // SIZED BY WAITS UNTIL IT IS DUE: NO WORK THE BUDGET WOULD REFUSE RUNS AHEAD AND A WIDE FRAME NEVER MULTIPLIES ITS SCRATCH
            final GifPacket next = this.held;
            final long pixels = (long) next.track().width() * next.track().height();
            if (!this.ahead.isEmpty()) {
                if (next.key() || next.capacity > pixels || !this.lookahead.wants()) return;
                long committed = this.decodedIndices + next.capacity;
                for (final Job queued: this.ahead) committed += queued.packet().capacity;
                if (committed > Limits.MAX_PIXELS + 2L * (this.frames + this.ahead.size() + 1) * pixels) return;
            } else if (next.key() || this.lookahead == null) {
                // THE FRAME CAP AND THE DECODE BUDGET BOUND ONE PASS, NOT THE LIFETIME OF THE DECODER
                this.previous = null;
                this.frames = 0;
                this.decodedIndices = 0L;
                // A FRAME DECODED AHEAD HOLDS ONE INDEX PER CANVAS PIXEL AND THE TWO LZW TABLES
                if (this.aheadPixels != pixels)
                    this.lookahead = new Lookahead<>(Lookahead.depth(pixels + 2L * MAX_CODES * Integer.BYTES), GifDecoder::decompress);
                this.aheadPixels = pixels;
            }

            // A FRAME WIDER THAN THE CANVAS ONLY DECODES WHEN DUE, SO ONE SCRATCH SERVES THEM ALL AS IN A SERIAL DECODE
            final Scratch scratch;
            if (next.error != null) scratch = null;
            else if (next.capacity <= pixels) scratch = this.free.isEmpty() ? new Scratch() : this.free.pop();
            else scratch = this.wide == null ? this.wide = new Scratch() : this.wide;
            // A WHOLE FILE SHOWS WHEN ITS PACKET SAYS, AND A STILL AS LONG AS IT SAYS
            final Packet whole = this.file == null ? null : this.waiting.peek();
            final Job job = new Job(next, scratch, whole == null || whole.timeMs() == Frame.NO_TIME ? next.timeMs() : whole.timeMs() + next.timeMs(),
                    whole != null && next.durationMs() == 0L ? whole.durationMs() : next.durationMs());
            this.held = null;
            this.ahead.addLast(job);
            this.lookahead.offer(job);
        }
    }

    private void render(final GifPacket packet, final byte[] indexes, final int pixelCount) {
        final GraphicExtension gce = packet.gce;
        final ImageDescriptor id = packet.id;
        final int transparentIndex = gce != null && gce.transparentColorFlag() ? gce.transparentColorIndex() : -1;
        final int[] canvas = this.canvas;
        final int[] colors = packet.colors.colors();
        final int colorLen = colors.length;
        final int canvasWidth = packet.track().width();
        final int canvasHeight = packet.track().height();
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

    // UTILITY
    // THE LZW JOB OF ONE FRAME, ON ANY THREAD: DECODES INTO ITS SCRATCH AND RETURNS HOW MANY INDICES IT WROTE. THE CODES ARE READ
    // IN PLACE FROM THE CHECKED SUB-BLOCK CHAIN, SKIPPING ITS SIZE BYTES. A STREAM THAT ENDS EARLY LEAVES THE REST OF THE FRAME
    // UNPAINTED, LIKE BROWSERS DO, SO MISSING DATA COSTS NO WORK
    private static int decompress(final Job job) throws CodecException {
        final GifPacket packet = job.packet();
        if (packet.error != null) throw packet.error;
        final int minCode = packet.minCode;
        final ByteBuffer chain = packet.chain;
        final int capacity = packet.capacity;
        final Scratch scratch = job.scratch();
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
                // THE FIRST CODE AFTER A CLEAR MUST BE A LITERAL. code == available PASSES THE BOUNDS CHECK ABOVE AND WOULD READ A
                // SLOT THIS FRAME NEVER DEFINED, WHERE THE RECYCLED SCRATCH STILL HOLDS AN EARLIER FRAME'S DATA. NEVER LEAK IT
                if (code >= clearCode) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DECODER_LZW_FIRST_CODE) + "Failed to decode LZW data due to first code referencing an undefined entry: " + code);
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

    // NESTED TYPES
    // ONE FRAME HANDED TO THE LOOKAHEAD, WITH THE SCRATCH IT DECODES INTO (NONE FOR A BROKEN ONE) AND WHEN IT SHOWS
    private record Job(GifPacket packet, Scratch scratch, long timeMs, long durationMs) {}

    // LZW SCRATCH OF ONE FRAME: ITS INDICES AND WHERE EACH CODE'S STRING SITS IN THEM. RECYCLED ONCE THE FRAME IS PAINTED,
    // NEVER WHILE A SHARED THREAD MAY STILL DECODE INTO IT
    private static final class Scratch {
        private byte[] indices = new byte[0];
        private final int[] offset = new int[MAX_CODES];
        private final int[] length = new int[MAX_CODES];
    }
}
