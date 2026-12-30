package org.watermedia.api.codecs.netpbm;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.netpbm.NetpbmDemuxer.FilePacket;
import org.watermedia.api.codecs.netpbm.NetpbmDemuxer.Header;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

import static org.watermedia.api.codecs.netpbm.NetpbmDemuxer.whitespace;

/** Decodes Netpbm files, one per packet, into BGRA. */
public final class NetpbmDecoder extends CanvasDecoder {
    // A PLAIN SAMPLE IS AT MOST MAXVAL (65535), SO FIVE DIGITS; LONGER RUNS ARE MALFORMED, NOT BIG NUMBERS
    private static final int MAX_SAMPLE_DIGITS = 5;

    private final ArrayDeque<Packet> pending = new ArrayDeque<>();
    private ByteBuffer out; // BGRA RESULT, REUSED
    private boolean closed;

    /** Creates a decoder that needs nothing but the packets of the track. */
    public NetpbmDecoder(final MediaInfo.Track track) { super(track); }

    // PUBLIC API
    @Override
    public synchronized void packet(final Packet packet) {
        if (this.closed) {
            if (packet != null) packet.close();
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_CLOSED) + "Failed to feed the Netpbm decoder, it is closed");
        }
        if (packet != null) this.pending.addLast(packet);
    }

    @Override
    public synchronized void flush() {
        for (final Packet packet: this.pending) packet.close();
        this.pending.clear();
    }

    @Override
    public synchronized void close() {
        super.close();
        this.closed = true;
        this.flush();
        this.out = null;
    }

    // PROTECTED HOOKS
    @Override
    protected synchronized ByteBuffer compose() throws IOException {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_CLOSED_READING) + "Failed to read the Netpbm picture, the decoder is closed");
        final Packet packet = this.pending.pollFirst();
        if (packet == null) return null;
        try {
            final FilePacket file = packet instanceof final FilePacket own ? own : (FilePacket) new NetpbmDemuxer(packet.data()).read();
            final Header header = file.header;
            if (header.width() != this.track.width() || header.height() != this.track.height())
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_SIZE) + "Failed to decode the Netpbm picture, it is " + header.width() + "x" + header.height()
                        + " and the track is " + this.track.width() + "x" + this.track.height());
            if (this.out == null) this.out = ByteBuffer.allocateDirect(header.width() * header.height() * 4).order(ByteOrder.LITTLE_ENDIAN);
            decode(header, file.source.duplicate().position(file.raster), this.out.clear());
            this.shown(packet.timeMs(), packet.durationMs());
            return this.out.flip();
        } finally {
            packet.close();
        }
    }

    // UTILITY
    private static void decode(final Header header, final ByteBuffer in, final ByteBuffer out) throws CodecException {
        final int width = header.width();
        final int pixels = width * header.height();
        final int maxVal = header.maxVal() != null ? header.maxVal() : 1;
        switch (header.version()) {
            // PLAIN RASTERS ARE DECIMAL TOKENS; A PLAIN BITMAP BIT IS ONE CHARACTER THAT NEEDS NO SEPARATOR
            case 1 -> {
                for (int i = 0; i < pixels; i++) out.putInt(plainSample(in, true) == 1 ? 0xFF000000 : 0xFFFFFFFF);
            }
            case 2 -> {
                for (int i = 0; i < pixels; i++) out.putInt(0xFF000000 | Math.min(255, plainSample(in, false) * 255 / maxVal) * 0x010101);
            }
            case 3 -> {
                for (int i = 0; i < pixels; i++) {
                    final int r = Math.min(255, plainSample(in, false) * 255 / maxVal);
                    final int g = Math.min(255, plainSample(in, false) * 255 / maxVal);
                    final int b = Math.min(255, plainSample(in, false) * 255 / maxVal);
                    out.putInt(0xFF000000 | (r << 16) | (g << 8) | b);
                }
            }
            case 4 -> {
                final int rowBytes = (width + 7) >> 3;
                int row = raster(in, rowBytes, header.height());
                for (int y = 0; y < header.height(); y++, row += rowBytes)
                    for (int x = 0; x < width; x++) out.putInt(((in.get(row + (x >> 3)) >> (7 - (x & 7))) & 1) == 1 ? 0xFF000000 : 0xFFFFFFFF);
            }
            case 5 -> grayscale(header, in, out, 1, maxVal, false);
            case 6 -> color(header, in, out, 3, maxVal, false);
            default -> {
                // THE HEADER ALREADY BOUND DEPTH AND MAXVAL TO A KNOWN TUPLE TYPE, SO EACH DECODER TRUSTS ITS SAMPLE COUNT
                final int depth = header.depth();
                switch (header.tuplType()) {
                    case "BLACKANDWHITE", "BLACKANDWHITE_ALPHA" -> {
                        // MAXVAL 1 MEANS ONE BYTE PER SAMPLE; ANY NONZERO SAMPLE IS WHITE OR OPAQUE
                        int offset = raster(in, (long) width * depth, header.height());
                        for (int i = 0; i < pixels; i++, offset += depth)
                            out.putInt((depth == 2 && in.get(offset + 1) == 0 ? 0 : 0xFF000000) | (in.get(offset) == 0 ? 0 : 0xFFFFFF));
                    }
                    case "GRAYSCALE" -> grayscale(header, in, out, depth, maxVal, false);
                    case "GRAYSCALE_ALPHA" -> grayscale(header, in, out, depth, maxVal, true);
                    case "RGB" -> color(header, in, out, depth, maxVal, false);
                    case "RGB_ALPHA" -> color(header, in, out, depth, maxVal, true);
                }
            }
        }
    }

    private static void grayscale(final Header header, final ByteBuffer in, final ByteBuffer out, final int depth, final int maxVal, final boolean alpha) throws CodecException {
        final int bytes = maxVal < 256 ? 1 : 2;
        int offset = raster(in, (long) header.width() * depth * bytes, header.height());
        for (int i = header.width() * header.height(); i > 0; i--, offset += depth * bytes) {
            // CLAMP: A MALFORMED SAMPLE ABOVE maxVal WOULD RESCALE PAST 8 BITS AND CORRUPT ADJACENT CHANNELS
            final int gray = Math.min(255, sample(in, offset, bytes) * 255 / maxVal);
            final int a = alpha ? Math.min(255, sample(in, offset + bytes, bytes) * 255 / maxVal) : 255;
            out.putInt((a << 24) | (gray << 16) | (gray << 8) | gray);
        }
    }

    private static void color(final Header header, final ByteBuffer in, final ByteBuffer out, final int depth, final int maxVal, final boolean alpha) throws CodecException {
        final int bytes = maxVal < 256 ? 1 : 2;
        int offset = raster(in, (long) header.width() * depth * bytes, header.height());
        for (int i = header.width() * header.height(); i > 0; i--, offset += depth * bytes) {
            // CLAMPED LIKE THE GRAYSCALE ONES
            final int r = Math.min(255, sample(in, offset, bytes) * 255 / maxVal);
            final int g = Math.min(255, sample(in, offset + bytes, bytes) * 255 / maxVal);
            final int b = Math.min(255, sample(in, offset + bytes * 2, bytes) * 255 / maxVal);
            final int a = alpha ? Math.min(255, sample(in, offset + bytes * 3, bytes) * 255 / maxVal) : 255;
            out.putInt((a << 24) | (r << 16) | (g << 8) | b);
        }
    }

    // PROVES THE WHOLE BINARY RASTER IS PRESENT BEFORE A PIXEL IS WRITTEN AND RETURNS WHERE IT STARTS; THE ROW SIZE DERIVES
    // FROM HEADER FIELDS, SO A 69-BYTE FILE CAN DECLARE GIGABYTES OF IT
    private static int raster(final ByteBuffer in, final long rowBytes, final int height) throws CodecException {
        final long need = rowBytes * height;
        if (need > in.remaining())
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_RASTER_TRUNCATED) + "Failed to read the Netpbm raster due to truncated data: need " + need + " bytes, have " + in.remaining());
        return in.position();
    }

    // ONE BINARY SAMPLE: A BYTE, OR A BIG-ENDIAN SHORT WHEN MAXVAL EXCEEDS 255
    private static int sample(final ByteBuffer in, final int offset, final int bytes) {
        return bytes == 1 ? in.get(offset) & 0xFF : DataTool.u16(in, offset, ByteOrder.BIG_ENDIAN);
    }

    // NEXT SAMPLE OF A PLAIN RASTER: WHITESPACE AND '#' COMMENTS MAY APPEAR ANYWHERE, A BITMAP BIT IS A SINGLE
    // '0' OR '1' CHARACTER AND EVERY OTHER SAMPLE IS A DECIMAL RUN ENDED BY WHITESPACE, A COMMENT OR EOF
    private static int plainSample(final ByteBuffer in, final boolean bit) throws CodecException {
        int c;
        while (true) {
            c = NetpbmDemuxer.next(in);
            if (c == '#') {
                while (c >= 0 && c != '\n') c = NetpbmDemuxer.next(in);
                continue;
            }
            if (c < 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_PLAIN_TRUNCATED) + "Failed to read the Netpbm plain raster due to truncated data");
            if (!whitespace(c)) break;
        }
        if (bit) {
            if (c != '0' && c != '1') throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_PLAIN_BIT) + "Failed to read the plain bitmap due to invalid bit: " + (char) c);
            return c - '0';
        }
        int value = 0;
        int digits = 0;
        while (c >= '0' && c <= '9') {
            if (++digits > MAX_SAMPLE_DIGITS) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_PLAIN_LONG) + "Failed to read the plain Netpbm sample due to excessive length");
            value = value * 10 + (c - '0');
            c = NetpbmDemuxer.next(in);
        }
        if (digits == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDECODER_PLAIN_SAMPLE) + "Failed to read the plain Netpbm sample due to invalid character: " + (char) c);
        // THE TERMINATOR IS CONSUMED UNLESS IT OPENS A COMMENT, WHICH THE NEXT SAMPLE SKIPS WHOLE
        if (c == '#') in.position(in.position() - 1);
        return value;
    }
}
