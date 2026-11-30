package org.watermedia.api.codecs.readers.webp;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.readers.webp.lossless.VP8LosslessDecoder;
import org.watermedia.api.util.MathUtil;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.watermedia.WaterMedia.LOGGER;

/** WebP ALPH chunk decoder: uncompressed or VP8L-compressed planes with optional horizontal, vertical or gradient filtering. */
public final class AlphaDecoder {
    private static final Marker IT = MarkerManager.getMarker(AlphaDecoder.class.getSimpleName());

    // COMPRESSION METHODS
    private static final int COMPRESS_NONE = 0;
    private static final int COMPRESS_LOSSLESS = 1;

    // FILTERING METHODS; 3 IS GRADIENT
    private static final int FILTER_NONE = 0;
    private static final int FILTER_HORIZ = 1;
    private static final int FILTER_VERT = 2;

    // THE PLANE AND THE VP8L PIXELS IT DECODES FROM, GROWN FOR A LARGER PLANE AND REUSED: A DECODE WRITES EVERY BYTE IT HANDS BACK
    private final VP8LosslessDecoder lossless = new VP8LosslessDecoder();
    private byte[] plane = new byte[0];
    private int[] argb;
    private long fill;

    /** Creates a decoder whose plane grows with the largest one it decodes and serves every later one. */
    public AlphaDecoder() {}

    /** Decodes a WebP ALPH payload, inverse filter included, into one alpha byte per pixel: the first {@code w * h} bytes of a plane the next decode reuses. An unknown compression throws {@link UnsupportedFormatException}. */
    public byte[] decode(final ByteBuffer data, final int w, final int h) throws CodecException {
        final ByteBuffer buffer = data.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.remaining() < 1) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_ALPHA_SMALL) + "Failed to decode ALPH due to small chunk");

        // HEADER BYTE: [RESERVED:2][PREPROC:2][FILTER:2][COMPRESSION:2]; PREPROCESSING IS A HINT WITHOUT EFFECT
        final int hdr = buffer.get() & 0xFF;
        final int filterMeth = (hdr >> 2) & 0x03;
        final int compMeth = hdr & 0x03;
        LOGGER.debug(IT, "Alpha: filter={}, compression={}", filterMeth, compMeth);

        final int size = w * h;
        this.fill = 0L;
        if (compMeth == COMPRESS_NONE) {
            // UNCOMPRESSED: RAW BYTES. THE TRUNCATION CHECK COMES FIRST SO A ONE-BYTE CHUNK CANNOT
            // BUY A FULL-CANVAS PLANE BEFORE FAILING
            if (buffer.remaining() < size)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_ALPHA_TRUNCATED) + "Failed to decode ALPH due to truncated data: declared " + size + " bytes, " + buffer.remaining() + " available");
            if (this.plane.length < size) this.plane = new byte[size];
            buffer.get(this.plane, 0, size);
        } else if (compMeth == COMPRESS_LOSSLESS) {
            // VP8L COMPRESSED WITHOUT ITS HEADER: THE GREEN CHANNEL CARRIES THE ALPHA
            final int[] argb = this.lossless.decode(buffer, w, h, this.argb);
            this.argb = argb;
            this.fill = this.lossless.fill();
            if (this.plane.length < size) this.plane = new byte[size];
            final byte[] plane = this.plane;
            for (int i = 0; i < size; i++) plane[i] = (byte) (argb[i] >> 8);
        } else {
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBP_ALPHA_COMPRESSION) + "Failed to decode ALPH due to unsupported compression method: " + compMeth);
        }

        if (filterMeth != FILTER_NONE) unfilter(this.plane, w, h, filterMeth);
        return this.plane;
    }

    /** Returns the pixels the latest decode filled from zero bits past what its VP8L bitstream bounds, 0 for a raw plane. */
    public long fill() {
        return this.fill;
    }

    /** Replaces the alpha of the first {@code count} ARGB pixels with the plane's bytes, leaving RGB unchanged. */
    public static void applyAlpha(final int[] argb, final byte[] alpha, final int count) {
        for (int i = 0; i < count; i++) argb[i] = ((alpha[i] & 0xFF) << 24) | (argb[i] & 0x00FFFFFF);
    }

    // UTILITY
    // INVERSE FILTER (RFC 9649): EVERY METHOD PREDICTS ROW 0 FROM THE LEFT AND COLUMN 0 FROM ABOVE; INTERIOR PIXELS
    // ADD THE LEFT NEIGHBOUR (HORIZONTAL), THE TOP ONE (VERTICAL) OR CLAMP(LEFT + TOP - TOP_LEFT) (GRADIENT), MOD 256
    private static void unfilter(final byte[] alpha, final int w, final int h, final int method) {
        for (int x = 1; x < w; x++) alpha[x] += alpha[x - 1];
        for (int y = 1; y < h; y++) {
            final int row = y * w;
            alpha[row] += alpha[row - w];
            if (method == FILTER_HORIZ) {
                for (int pos = row + 1; pos < row + w; pos++) alpha[pos] += alpha[pos - 1];
            } else if (method == FILTER_VERT) {
                for (int pos = row + 1; pos < row + w; pos++) alpha[pos] += alpha[pos - w];
            } else {
                for (int pos = row + 1; pos < row + w; pos++) {
                    final int pred = (alpha[pos - 1] & 0xFF) + (alpha[pos - w] & 0xFF) - (alpha[pos - w - 1] & 0xFF);
                    alpha[pos] += (byte) MathUtil.clip255(pred);
                }
            }
        }
    }
}
