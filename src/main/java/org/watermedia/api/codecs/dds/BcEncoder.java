package org.watermedia.api.codecs.dds;

import org.bytedeco.javacpp.BytePointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Lookahead;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ispc.ISPC;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.ThreadTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;

/**
 * Compresses pictures into the BC1, BC3 or BC7 blocks a GPU samples, one packet per picture. The effort picks the BC7
 * profile, and an opaque picture takes the ones without alpha, which are faster and look better.
 */
public final class BcEncoder extends Encoder {
    // ONE FOR EACH SHARED CODEC THREAD AND ONE FOR THE CALLER, WHICH ALSO RUNS THE ONES NO IDLE THREAD TOOK
    private static final int SLICES = ThreadTool.baseThreads() + 1;
    private static final int SLICED_MIN_PIXELS = 256 * 256; // A SMALLER BC7 PICTURE TAKES LESS THAN THE HANDOFF IS WORTH

    private final PixelFormat format;
    private final int width, height;    // PADDED TO WHOLE BLOCKS
    private final ByteBuffer pixels;    // RGBA OF THE PICTURE WITH ITS PADDING
    private final ByteBuffer blocks;
    private final Resampler resampler;
    private final ArrayDeque<Packet> ready = new ArrayDeque<>(2);
    private final Lookahead<Slice, Slice> slices; // null WHEN ONE THREAD IS ENOUGH
    private final ISPC.bc7_enc_settings opaque, translucent; // null UNLESS BC7

    private byte[] held;                // BLOCKS WAITING FOR THE NEXT TIME TO KNOW HOW LONG THEY LAST
    private long heldUs, heldDurationMs;
    private boolean ended;

    /** Creates an encoder of pictures in the size of the track; it refuses a lossless encode, and BC1 one with transparency. */
    public BcEncoder(final MediaInfo.Track track, final Encoding encoding) throws UnsupportedFormatException {
        super(track, encoding);
        this.format = switch (track.codec()) {
            case Codec.BC1 -> PixelFormat.BC1;
            case Codec.BC3 -> PixelFormat.BC3;
            case Codec.BC7 -> PixelFormat.BC7;
            default -> throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_BCENCODER_CODEC) + "Failed to encode BCn due to unsupported codec, only BC1, BC3 or BC7 are allowed: " + track.codec());
        };
        if (!Limits.fits(track.width(), track.height()))
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_BCENCODER_SIZE) + "Failed to encode " + this.format + " due to invalid dimensions: " + track.width() + "x" + track.height()
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        if (this.encoding.lossless()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_BCENCODER_LOSSLESS) + "Failed to encode " + this.format + " without loss, use PNG");
        if (this.encoding.alpha() && this.format == PixelFormat.BC1) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_BCENCODER_ALPHA) + "Failed to encode BC1 with transparency, use BC3 or BC7");
        if (!Ispc.available()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_BCENCODER_NATIVES) + "Failed to encode " + this.format + ", it needs the ISPC natives of WaterMedia Binaries");
        this.track = new MediaInfo.Track(track.index(), track.codec(), track.kind(), track.width(), track.height(), null, 8, Colorimetry.SRGB,
                this.format != PixelFormat.BC1, false, track.fps(), 0, this.encoding.repeat(), 0, 0, 0L, track.language(), null);

        this.width = track.width() + 3 & ~3;
        this.height = track.height() + 3 & ~3;
        this.pixels = ByteBuffer.allocateDirect(this.width * this.height * 4).order(ByteOrder.LITTLE_ENDIAN);
        this.blocks = ByteBuffer.allocateDirect((int) this.format.frameBytes(this.width, this.height, 8));
        this.resampler = Resampler.frames(PixelFormat.RGBA, track.width(), track.height());
        final boolean bc7 = this.format == PixelFormat.BC7;
        this.opaque = bc7 ? new ISPC.bc7_enc_settings() : null;
        this.translucent = bc7 ? new ISPC.bc7_enc_settings() : null;
        if (bc7) switch (this.encoding.effort()) {
            case ULTRAFAST -> {
                ISPC.GetProfile_ultrafast(this.opaque);
                ISPC.GetProfile_alpha_ultrafast(this.translucent);
            }
            case SUPERFAST, VERYFAST -> {
                ISPC.GetProfile_veryfast(this.opaque);
                ISPC.GetProfile_alpha_veryfast(this.translucent);
            }
            case FASTER, FAST -> {
                ISPC.GetProfile_fast(this.opaque);
                ISPC.GetProfile_alpha_fast(this.translucent);
            }
            case MEDIUM, SLOW -> {
                ISPC.GetProfile_basic(this.opaque);
                ISPC.GetProfile_alpha_basic(this.translucent);
            }
            case SLOWER, VERYSLOW, PLACEBO -> {
                ISPC.GetProfile_slow(this.opaque);
                ISPC.GetProfile_alpha_slow(this.translucent);
            }
        }
        // THE SHARED CODEC THREADS TAKE A SLICE ONLY WHILE IDLE AND AT THE PRIORITY OF THE CALLER. BC1 AND BC3 ARE DONE BEFORE THEY WAKE UP
        this.slices = bc7 && this.width * this.height >= SLICED_MIN_PIXELS ? new Lookahead<>(SLICES, slice -> {
            this.compress(slice);
            return slice;
        }) : null;
    }

    // PUBLIC API
    @Override
    public void frame(final IFrame frame) throws IOException {
        if (frame == null) {
            if (!this.ended && this.held != null)
                this.release(this.heldDurationMs > 0L ? Math.min(this.heldDurationMs, Long.MAX_VALUE / 2_000L) * 1_000L : (long) (1_000_000.0 / rate(this.track.fps())));
            this.ended = true;
            return;
        }
        if (this.ended) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_BCENCODER_ENDED) + "Failed to encode the picture, the encoder is closed");
        final long us = this.timeUs(frame);
        this.resampler.frame(frame, this.pixels.clear());

        // SIDES THAT ARE NOT WHOLE BLOCKS REPEAT THEIR LAST COLUMN AND ROW. ROWS SPREAD FROM THE LAST ONE, OVER ROWS ALREADY MOVED
        final ByteBuffer pixels = this.pixels.clear();
        final int row = this.track.width() * 4;
        final int stride = this.width * 4;
        if (row != stride) for (int y = this.track.height() - 1; y >= 0; y--) {
            pixels.put(y * stride, pixels, y * row, row);
            final int edge = pixels.getInt(y * stride + row - 4);
            for (int x = row; x < stride; x += 4) pixels.putInt(y * stride + x, edge);
        }
        for (int y = this.track.height(); y < this.height; y++) pixels.put(y * stride, pixels, (this.track.height() - 1) * stride, stride);

        // ONLY BC7 SPENDS TIME AND QUALITY ON AN ALPHA THAT IS NOT THERE
        boolean alpha = false;
        if (this.format == PixelFormat.BC7) {
            final IntBuffer colors = pixels.asIntBuffer();
            for (int i = 0; i < colors.limit() && !alpha; i++) alpha = colors.get(i) >>> 24 != 0xFF;
        }
        final int rows = this.height / 4;
        // WORK OF THE LOWEST PRIORITY STAYS ON ITS OWN THREAD, AS THE SHARED ONES DECODE WHAT PLAYS
        if (this.slices == null || Thread.currentThread().getPriority() == Thread.MIN_PRIORITY) this.compress(new Slice(0, rows, alpha));
        else {
            for (int i = 0; i < SLICES; i++) this.slices.offer(new Slice(rows * i / SLICES, rows * (i + 1) / SLICES, alpha));
            while (this.slices.pending()) this.slices.take();
        }

        if (this.held != null) this.release(us - this.heldUs);
        this.held = new byte[this.blocks.capacity()];
        this.blocks.get(0, this.held);
        this.heldUs = us;
        this.heldDurationMs = frame.durationMs();
    }

    @Override
    public Packet packet() { return this.ready.poll(); }

    @Override
    public void close() {
        this.ended = true;
        // NO THREAD READS THE SETTINGS ONCE THE SLICES ARE CLOSED
        if (this.slices != null) this.slices.close();
        if (this.opaque != null) this.opaque.close();
        if (this.translucent != null) this.translucent.close();
        this.resampler.close();
        this.held = null;
        this.ready.clear();
    }

    // PRIVATE HELPERS
    // COMPRESSES SOME ROWS OF BLOCKS, ON ANY THREAD
    private void compress(final Slice slice) {
        final int rows = slice.end() - slice.start();
        if (rows == 0) return;
        final int stride = this.width * 4;
        final int line = this.blocks.capacity() / (this.height / 4);
        final ByteBuffer target = this.blocks.slice(slice.start() * line, rows * line);
        try (final BytePointer source = new BytePointer(this.pixels.slice(slice.start() * 4 * stride, rows * 4 * stride)); final ISPC.rgba_surface surface = new ISPC.rgba_surface()) {
            surface.ptr(source).width(this.width).height(rows * 4).stride(stride);
            switch (this.format) {
                case BC1 -> ISPC.CompressBlocksBC1(surface, target);
                case BC3 -> ISPC.CompressBlocksBC3(surface, target);
                default -> ISPC.CompressBlocksBC7(surface, target, slice.alpha() ? this.translucent : this.opaque);
            }
        }
    }

    // TURNS THE HELD BLOCKS INTO A PACKET ONCE THEIR DURATION IS KNOWN. BOTH ENDS ARE ROUNDED, SO THE DURATIONS ADD UP TO THE TIMES
    private void release(final long durationUs) {
        final long timeMs = Math.floorDiv(this.heldUs + 500L, 1_000L);
        this.ready.add(new Packet(this.track, ByteBuffer.wrap(this.held), timeMs, Math.floorDiv(this.heldUs + durationUs + 500L, 1_000L) - timeMs, true));
        this.held = null;
    }

    // NESTED TYPES
    // ROWS OF BLOCKS FROM start TO end, EXCLUSIVE
    private record Slice(int start, int end, boolean alpha) {}
}
