package org.watermedia.api.codecs.webp;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Canvas;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.codecs.webp.WebpDemuxer.WebpPacket;
import org.watermedia.api.codecs.webp.lossless.VP8LosslessDecoder;
import org.watermedia.api.codecs.webp.lossy.VP8LossyDecoder;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Decodes the frames of a {@link WebpDemuxer}, VP8 and VP8L alike, or a whole WebP file handed over as one packet, into
 * BGRA already turned into its EXIF orientation. The frames fed ahead decode on shared codec threads while each picture
 * is composed.
 */
public final class WebpDecoder extends CanvasDecoder {
    // ZERO-BIT FILL PIXELS OF ONE PASS: A 40-BYTE FRAME BUYS A WHOLE FILL, WHICH 4096 FRAMES WOULD REPEAT ON EVERY LOOP
    private static final long MAX_PASS_FILL_PIXELS = 4L * VP8LosslessDecoder.MAX_FILL_PIXELS;
    // SCRATCH A FRAME IN FLIGHT HOLDS PER CANVAS PIXEL: ITS ARGB PIXELS AND VP8 PLANES (6), PLUS THE ALPH PLANE AND ITS VP8L PIXELS (5)
    private static final int FRAME_SCRATCH_BYTES = 11;

    // PACKETS NOT DECODING YET, IN ORDER. A WHOLE FILE STAYS AT THE HEAD, OPEN IN file, UNTIL ITS LAST FRAME IS COMPOSED
    private final ArrayDeque<Packet> waiting = new ArrayDeque<>();
    private WebpDemuxer file;
    private WebpPacket held;               // TAKEN FROM waiting BUT NOT ALLOWED TO DECODE AHEAD

    // THE FRAMES THE LOOKAHEAD HOLDS, IN THE SAME ORDER, AND THE SCRATCH THEY DECODE INTO
    private Lookahead<Job, Scratch> lookahead;
    private long aheadPixels;              // CANVAS THE DEPTH OF THE LOOKAHEAD WAS SIZED BY
    private final ArrayDeque<Job> ahead = new ArrayDeque<>();
    private final ArrayDeque<Scratch> free = new ArrayDeque<>();
    private final boolean[] repairWarned = new boolean[1]; // VP8 PARTITION REPAIRS ARE LOGGED ONCE PER DECODER, OR ONCE PER THREAD AT ONCE

    // DELIVERY: ALLOCATED ON THE FIRST DECODED FRAME, SO A VP8X DECLARING A CANVAS BUT NO FRAME COSTS NOTHING
    private int[] canvas;                  // ANIMATIONS ONLY: THE COMPOSITED CANVAS, UPRIGHT
    private ByteBuffer directOut;          // THE DELIVERED BGRA PICTURE, ALREADY IN ITS EXIF ORIENTATION
    private IntBuffer directOutInts;
    private boolean fresh = true;          // THE NEXT FRAME STARTS OVER A TRANSPARENT CANVAS
    private long filled;                   // ZERO-BIT FILL PIXELS OF THE FRAMES CONSUMED IN THE CURRENT PASS
    // RECTANGLE CHANGED AFTER THE LAST HAND-OFF, HANDED OFF WITH THE NEXT FRAME
    private int disposedX;
    private int disposedY;
    private int disposedW;
    private int disposedH;
    private boolean closed;

    /** Creates a decoder for one WebP track. The size of a whole file wins over the track's. */
    public WebpDecoder(final MediaInfo.Track track) { super(track); }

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
        if (this.lookahead != null) for (final Job job: this.lookahead.clear()) this.free.push(job.scratch());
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
        this.canvas = null;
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
        // THE FRAMES AHEAD ARE QUEUED BEFORE THIS ONE IS TAKEN, SO THE SHARED THREADS DECODE THEM WHILE THIS THREAD DECODES IT
        this.locate();
        if (this.ahead.isEmpty()) return null;

        final Job job = this.ahead.removeFirst();
        final WebpPacket packet = job.packet();
        try {
            final Scratch scratch = this.lookahead.take();
            // THE STATE OF A STILL IS DROPPED, THE ONE OF AN ANIMATION SERVES ITS NEXT FRAMES. NOTHING TAKES IT BEFORE THIS FRAME IS COMPOSED
            if (!packet.still) this.free.push(scratch);
            // ZERO-BIT FILLS ARE CHARGED AS EACH FRAME IS CONSUMED, SO THE FRAMES DECODED AHEAD NEVER CHANGE WHICH ONE FAILS
            this.filled += scratch.fill;
            if (this.filled > MAX_PASS_FILL_PIXELS)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DECODER_FILL_BUDGET) + "Failed to decode the WEBP animation due to solid frames over the per-pass budget: "
                        + this.filled + " pixels (max " + MAX_PASS_FILL_PIXELS + "), lower the resolution of the animation");

            // THE TRACK OF A COVER MAY NOT STATE THE SIZE OF ITS FILE
            final MediaInfo.Track source = packet.track();
            final MediaInfo.Track own = this.track;
            if (own.width() != source.width() || own.height() != source.height() || own.format() != source.format())
                this.track = new MediaInfo.Track(own.index(), own.codec(), own.kind(), source.width(), source.height(), source.format(), source.bits(), source.color(), source.alpha(), own.cover(),
                        source.fps(), source.frameCount(), source.repeat(), 0, 0, own.bitrate(), own.language(), own.config());
            final int width = packet.orientation >= 5 ? source.height() : source.width();
            final int height = packet.orientation >= 5 ? source.width() : source.height();
            if (this.directOut == null || this.directOut.capacity() != width * height * 4) {
                this.directOut = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
                this.directOutInts = this.directOut.asIntBuffer();
            }
            this.shown(job.timeMs(), job.durationMs());
            if (packet.still) {
                this.handOff(packet, scratch.pixels, width, height, 0, 0, width, height);
                return this.directOut;
            }

            // A PASS STARTS FULLY TRANSPARENT (THE ANIM BACKGROUND COLOR IS ONLY A HINT AND IS NEVER APPLIED) AND HANDS ALL OF IT OFF
            if (this.fresh) {
                if (this.canvas == null || this.canvas.length != width * height) this.canvas = new int[width * height];
                else Arrays.fill(this.canvas, 0);
                this.fresh = false;
                this.disposedX = 0;
                this.disposedY = 0;
                this.disposedW = width;
                this.disposedH = height;
            }

            // COMPOSITE: THE RECTANGLE WAS PROVEN INSIDE THE CANVAS, SO NO ROW NEEDS CLIPPING
            final int[] canvas = this.canvas;
            final int[] pixels = scratch.pixels;
            final int frameX = packet.x;
            final int frameY = packet.y;
            final int frameW = packet.width;
            final int frameH = packet.height;
            final boolean blend = packet.blend;
            for (int y = 0; y < frameH; y++) {
                final int src = y * frameW;
                final int dst = (frameY + y) * width + frameX;
                if (!blend) {
                    System.arraycopy(pixels, src, canvas, dst, frameW);
                    continue;
                }
                for (int x = 0; x < frameW; x++) canvas[dst + x] = DataTool.blendOver(pixels[src + x], canvas[dst + x]);
            }
            // HAND OFF THE RECTANGLE THE PREVIOUS DISPOSAL CLEARED AND THIS FRAME'S, EACH ON ITS OWN, SO TWO DISTANT
            // RECTANGLES NEVER COST THE CANVAS BETWEEN THEM
            this.handOff(packet, canvas, width, height, this.disposedX, this.disposedY, this.disposedW, this.disposedH);
            this.handOff(packet, canvas, width, height, frameX, frameY, frameW, frameH);
            // DISPOSAL CLEARS THE RECTANGLE TO TRANSPARENT FOR THE NEXT FRAME, WHICH HANDS IT OFF
            this.disposedX = frameX;
            this.disposedY = frameY;
            this.disposedW = packet.dispose ? frameW : 0;
            this.disposedH = packet.dispose ? frameH : 0;
            if (packet.dispose) Canvas.fill(canvas, width, height, frameX, frameY, frameW, frameH, 0);
            return this.directOut;
        } finally {
            packet.close();
        }
    }

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_WEBP_DECODER_CLOSED) + "Failed to use the WebP decoder, it is closed");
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
        this.fresh = true;
        this.filled = 0L;
    }

    // QUEUES THE FRAME DUE NOW AND AS MANY AHEAD AS THE LOOKAHEAD WANTS
    private void locate() throws IOException {
        while (true) {
            while (this.held == null) {
                final Packet head = this.waiting.peek();
                if (head == null) return;
                if (head instanceof final WebpPacket frame) {
                    this.held = frame;
                    this.waiting.poll();
                    break;
                }
                // A WHOLE FILE. ITS DATA MUST OUTLIVE ITS FRAMES AHEAD, SO IT OPENS AND CLOSES WITH NONE LEFT
                if (this.file == null) {
                    if (!this.ahead.isEmpty()) return;
                    try {
                        this.file = new WebpDemuxer(head.data());
                    } catch (final IOException | RuntimeException e) {
                        this.waiting.poll();
                        head.close();
                        throw e;
                    }
                }
                this.held = (WebpPacket) this.file.packet();
                if (this.held != null) break;
                if (!this.ahead.isEmpty()) return;
                this.file = null;
                this.waiting.poll();
                head.close();
            }

            // A FRAME THAT STARTS A CANVAS WAITS UNTIL IT IS DUE
            final WebpPacket next = this.held;
            if (!this.ahead.isEmpty()) {
                if (next.key() || !this.lookahead.wants()) return;
            } else if (next.key() || this.lookahead == null) {
                // THE FILL BUDGET BOUNDS ONE PASS, NOT THE LIFETIME OF THE DECODER. AN ANMF DECODES ITS ALPH PLANE WHATEVER THE VP8X
                // ALPHA FLAG SAYS, SO THE DEPTH ALWAYS COUNTS IT
                this.fresh = true;
                this.filled = 0L;
                final long pixels = (long) next.track().width() * next.track().height();
                if (this.aheadPixels != pixels) this.lookahead = new Lookahead<>(Lookahead.depth(pixels * FRAME_SCRATCH_BYTES), job -> job.scratch().decode(job.packet()));
                this.aheadPixels = pixels;
            }

            // A WHOLE FILE SHOWS WHEN ITS PACKET SAYS, AND A STILL AS LONG AS IT SAYS
            final Packet whole = this.file == null ? null : this.waiting.peek();
            final Job job = new Job(next, this.free.isEmpty() ? new Scratch(this.repairWarned) : this.free.pop(),
                    whole == null || whole.timeMs() == Frame.NO_TIME ? next.timeMs() : whole.timeMs() + next.timeMs(),
                    whole != null && next.durationMs() == 0L ? whole.durationMs() : next.durationMs());
            this.held = null;
            this.ahead.addLast(job);
            this.lookahead.offer(job);
        }
    }

    // HANDS A CHANGED RECTANGLE OF A CANVAS-SIZED PICTURE OFF AS BGRA, ROTATED INTO ITS EXIF ORIENTATION (THE MAPPING OF
    // DataTool.orient): SOURCE PIXEL (sx, sy) LANDS AT base + sx * dx + sy * dy, SO A SMALL FRAME NEVER RE-ORIENTS THE CANVAS
    private void handOff(final WebpPacket packet, final int[] src, final int cw, final int ch, final int x, final int y, final int w, final int h) {
        if (packet.orientation == 1) {
            Canvas.write(src, cw, ch, x, y, w, h, this.directOutInts, this.directOut);
            this.changed(x, y, w, h);
            return;
        }
        final int ow = packet.orientation >= 5 ? ch : cw;
        final int base, dx, dy;
        switch (packet.orientation) {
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
        final IntBuffer out = this.directOutInts;
        for (int sy = y0; sy < y1; sy++) {
            for (int sx = x0; sx < x1; sx++) out.put(base + sx * dx + sy * dy, src[sy * cw + sx]);
        }
        // THE MAPPING ONLY ROTATES AND MIRRORS, SO THE TWO OPPOSITE CORNERS LAND ON OPPOSITE CORNERS OF THE CHANGED TARGET
        final int a = base + x0 * dx + y0 * dy;
        final int b = base + (x1 - 1) * dx + (y1 - 1) * dy;
        this.changed(Math.min(a % ow, b % ow), Math.min(a / ow, b / ow), Math.abs(a % ow - b % ow) + 1, Math.abs(a / ow - b / ow) + 1);
    }

    // NESTED TYPES
    // ONE FRAME HANDED TO THE LOOKAHEAD, WITH THE SCRATCH IT DECODES INTO AND WHEN IT SHOWS
    private record Job(WebpPacket packet, Scratch scratch, long timeMs, long durationMs) {}

    // WHAT ONE FRAME DECODES WITH, ON ANY THREAD AND TOUCHING ONLY ITSELF, KEPT FOR THE NEXT FRAME IT SERVES
    private static final class Scratch {
        private final boolean[] warned;    // THE DECODER'S VP8 REPAIR LATCH: FRAMES DECODING AT ONCE MAY EACH LOG IT ONCE
        private int[] pixels;              // AT THE STRIDE OF THE FRAME (THE REUSED ARRAY MAY BE LONGER)
        private long fill;                 // THE ZERO-BIT FILL THEY COST
        private VP8LosslessDecoder lossless;
        private VP8LossyDecoder lossy;
        private AlphaDecoder alpha;

        private Scratch(final boolean[] warned) { this.warned = warned; }

        // DECODES THE VP8 OR VP8L BITSTREAM, WITH ITS OPTIONAL ALPH PLANE, INTO THE REUSED PIXEL ARRAY
        private Scratch decode(final WebpPacket packet) throws CodecException {
            if (packet.error != null) throw packet.error;
            final int w = packet.width;
            final int h = packet.height;
            if (packet.fourCC == WebpDemuxer.VP8L) {
                if (this.lossless == null) this.lossless = new VP8LosslessDecoder();
                this.pixels = this.lossless.decode(WebpDemuxer.vp8lBody(packet.bits, w, h), w, h, this.pixels);
                this.fill = this.lossless.fill();
                return this;
            }
            if (this.lossy == null) this.lossy = new VP8LossyDecoder();
            this.pixels = this.lossy.decode(packet.bits, w, h, this.warned, this.pixels);
            this.fill = 0L;
            if (packet.alpha != null && packet.alpha.hasRemaining()) {
                if (this.alpha == null) this.alpha = new AlphaDecoder();
                AlphaDecoder.applyAlpha(this.pixels, this.alpha.decode(packet.alpha, w, h), w * h);
                this.fill = this.alpha.fill();
            }
            return this;
        }
    }
}
