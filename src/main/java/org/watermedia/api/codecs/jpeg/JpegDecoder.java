package org.watermedia.api.codecs.jpeg;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.jpeg.JpegDemuxer.Component;
import org.watermedia.api.codecs.jpeg.JpegDemuxer.JpegPacket;
import org.watermedia.api.codecs.jpeg.JpegDemuxer.Picture;
import org.watermedia.api.codecs.jpeg.JpegDemuxer.Scan;
import org.watermedia.api.util.MathUtil;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Decodes JPEG pictures, each one a whole file: from a {@link JpegDemuxer} or handed over as a plain packet. Color comes
 * out as {@link PixelFormat#BGRA}, converted with the full-range BT.601 matrix JPEG uses, and grayscale as
 * {@link PixelFormat#GRAY}, both already turned into their EXIF orientation.
 */
public final class JpegDecoder extends CanvasDecoder {
    static final int[] ZIGZAG = {
            0, 1, 8, 16, 9, 2, 3, 10,
            17, 24, 32, 25, 18, 11, 4, 5,
            12, 19, 26, 33, 40, 48, 41, 34,
            27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36,
            29, 22, 15, 23, 30, 37, 44, 51,
            58, 59, 52, 45, 38, 31, 39, 46,
            53, 60, 61, 54, 47, 55, 62, 63
    };

    // INTEGER IDCT CONSTANTS (libjpeg "islow" STYLE, 13-BIT FIXED POINT)
    private static final int CONST_BITS = 13;
    private static final int PASS1_BITS = 2;
    private static final int PASS1_SHIFT = CONST_BITS - PASS1_BITS;
    private static final int PASS1_ROUND = 1 << (PASS1_SHIFT - 1);
    private static final int PASS2_SHIFT = CONST_BITS + PASS1_BITS + 3;
    private static final int PASS2_ROUND = 1 << (PASS2_SHIFT - 1);
    private static final int FIX_0_298631336 = 2446;
    private static final int FIX_0_390180644 = 3196;
    private static final int FIX_0_541196100 = 4433;
    private static final int FIX_0_765366865 = 6270;
    private static final int FIX_0_899976223 = 7373;
    private static final int FIX_1_175875602 = 9633;
    private static final int FIX_1_501321110 = 12299;
    private static final int FIX_1_847759065 = 15137;
    private static final int FIX_1_961570560 = 16069;
    private static final int FIX_2_053119869 = 16819;
    private static final int FIX_2_562915447 = 20995;
    private static final int FIX_3_072711026 = 25172;

    // PRECOMPUTED YCbCr -> RGB CONTRIBUTIONS (BT.601, libjpeg jdcolor.c LAYOUT, ABSORB -128 OFFSET).
    // R/B TABLES STORE THE FINAL PER-PIXEL INTEGER CONTRIBUTION. G TABLES STORE 16-BIT FIXED-POINT,
    // SUMMED THEN SHIFTED. ROUNDING BIAS LIVES IN CB_TO_G SO THE SUM ROUNDS-TO-NEAREST.
    private static final int[] CR_TO_R = new int[256];
    private static final int[] CB_TO_B = new int[256];
    private static final int[] CR_TO_G = new int[256];
    private static final int[] CB_TO_G = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            final int v = i - 128;
            CR_TO_R[i] = (int) Math.round(1.402 * v);
            CB_TO_B[i] = (int) Math.round(1.772 * v);
            CR_TO_G[i] = (int) Math.round(-0.71414 * v * 65536.0);
            CB_TO_G[i] = (int) Math.round(-0.34414 * v * 65536.0) + (1 << 15);
        }
    }

    private final ArrayDeque<Packet> waiting = new ArrayDeque<>();
    private ByteBuffer directOut;
    private boolean closed;
    // THE PICTURE BEING DECODED, DROPPED ONCE IT IS
    private Picture picture;
    private Plane[] planes;
    private int restartInterval;
    private int eobRun;

    /** Creates a decoder for one JPEG track. The size and layout of each file win over the track's. */
    public JpegDecoder(final MediaInfo.Track track) { super(track); }

    // PUBLIC API
    @Override
    public synchronized void packet(final Packet packet) throws IOException {
        if (packet != null && this.closed) packet.close();
        this.checkOpen();
        if (packet != null) this.waiting.addLast(packet);
    }

    @Override
    public synchronized void flush() {
        for (final Packet packet: this.waiting) packet.close();
        this.waiting.clear();
    }

    @Override
    public synchronized void close() {
        super.close();
        this.closed = true;
        this.flush();
        // THE PICTURE LIVES OFF-HEAP AND ONLY ITS Cleaner CAN FREE IT, WHICH DROPPING THE REFERENCE ALLOWS
        this.directOut = null;
    }

    // PROTECTED HOOKS
    @Override
    protected synchronized ByteBuffer compose() throws IOException {
        this.checkOpen();
        final Packet packet = this.waiting.poll();
        if (packet == null) return null;
        try {
            final MediaInfo.Track source;
            if (packet instanceof final JpegPacket parsed) {
                source = packet.track();
                this.picture = parsed.picture;
            } else {
                final JpegDemuxer file = new JpegDemuxer(packet.data());
                source = file.info().video();
                this.picture = file.picture();
            }
            this.build();

            // THE TRACK OF A COVER MAY NOT STATE THE SIZE OF ITS FILE
            final MediaInfo.Track own = this.track;
            if (own.width() != source.width() || own.height() != source.height() || own.format() != source.format())
                this.track = new MediaInfo.Track(own.index(), own.codec(), own.kind(), source.width(), source.height(), source.format(), source.bits(), source.color(), source.alpha(), own.cover(),
                        own.fps(), own.frameCount(), own.repeat(), 0, 0, own.bitrate(), own.language(), own.config());
            this.shown(packet.timeMs(), packet.durationMs());
            return this.directOut;
        } finally {
            this.picture = null;
            this.planes = null;
            packet.close();
        }
    }

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_CLOSED) + "Failed to use the JPEG decoder, it is closed");
    }

    // DECODES EVERY SCAN, THEN TURNS THE COEFFICIENTS INTO THE DELIVERED PICTURE
    private void build() throws IOException {
        final Picture picture = this.picture;
        final int width = picture.width();
        final int height = picture.height();
        this.planes = new Plane[picture.components().length];
        for (int i = 0; i < this.planes.length; i++) this.planes[i] = new Plane(picture.components()[i]);
        final ByteBuffer input = picture.data().duplicate();
        for (final Scan scan: picture.scans()) {
            final EntropyReader entropy = new EntropyReader(input.position(scan.at()));
            this.decodeScan(scan, entropy);
            // A SCAN THAT READ NO ENTROPY BYTE CANNOT HAVE MADE PROGRESS. IT ONLY REPLAYS WORK OVER
            // THE COEFFICIENT GRID FOR FREE, SO IT IS MALFORMED RATHER THAN MERELY EMPTY
            if (entropy.consumed == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_SCAN_NO_ENTROPY) + "Failed to decode the JPEG scan due to no entropy data consumed");
        }

        // SAMPLES
        final int[] tmp = new int[64];
        for (final Plane plane: this.planes) {
            final int stride = plane.blocksX * 8;
            plane.samples = new byte[stride * plane.blocksY * 8];
            for (int by = 0; by < plane.blocksY; by++)
                for (int bx = 0; bx < plane.blocksX; bx++)
                    idct(plane.coefficients, plane.blockOffset(bx, by), plane.quant, tmp, plane.samples, by * 8 * stride + bx * 8, stride);
        }

        // THE PICTURE GOES STRAIGHT TO THE REUSED OUTPUT, OR THROUGH A TEMPORARY ONE WHEN IT HAS TO BE TURNED. COLOR IS CONVERTED HERE
        // BECAUSE PICTURE DECODERS HAND OUT BGRA OR GRAY, NEVER PLANAR YUV
        final boolean gray = this.planes.length == 1;
        final int bytes = width * height * (gray ? 1 : 4);
        if (this.directOut == null || this.directOut.capacity() != bytes) this.directOut = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer out = picture.orientation() == 1 ? this.directOut.clear() : ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (gray) {
            // ONE BULK COPY WHEN THE MCU GRID ADDS NO RIGHT PADDING, OTHERWISE ONE PER ROW
            final byte[] samples = this.planes[0].samples;
            final int stride = this.planes[0].blocksX * 8;
            if (stride == width) out.put(samples, 0, bytes);
            else for (int y = 0; y < height; y++) out.put(samples, y * stride, width);
        } else {
            this.writeColorBgra(out);
        }
        out.flip();
        if (out != this.directOut) DataTool.orient(out, this.directOut, width, height, gray ? 1 : 4, picture.orientation());
    }

    private void decodeScan(final Scan scan, final EntropyReader entropy) throws IOException {
        this.eobRun = 0;
        this.restartInterval = scan.restartInterval();
        final Plane[] planes = new Plane[scan.components().length];
        for (int i = 0; i < planes.length; i++) {
            planes[i] = this.planes[scan.components()[i]];
            planes[i].dcTable = scan.dc()[i];
            planes[i].acTable = scan.ac()[i];
        }
        final Plane plane = planes[0];
        final int ss = scan.ss();
        final int se = scan.se();
        final int al = scan.al();
        if (!this.picture.progressive()) {
            if (planes.length == 1) this.forEachBlock(plane, entropy, block -> this.decodeSequentialBlock(plane, entropy, block));
            else this.forEachMcu(planes, entropy, (component, block) -> this.decodeSequentialBlock(component, entropy, block));
        } else if (ss == 0 && se == 0) {
            if (scan.ah() == 0) {
                if (planes.length == 1) this.forEachBlock(plane, entropy, block -> this.decodeDcFirstBlock(plane, entropy, block, al));
                else this.forEachMcu(planes, entropy, (component, block) -> this.decodeDcFirstBlock(component, entropy, block, al));
            } else {
                if (planes.length == 1) this.forEachBlock(plane, entropy, block -> plane.coefficients[block] |= entropy.readBit() << al);
                else this.forEachMcu(planes, entropy, (component, block) -> component.coefficients[block] |= entropy.readBit() << al);
            }
        } else if (scan.ah() == 0) {
            this.forEachBlock(plane, entropy, block -> this.decodeAcFirstBlock(plane, entropy, block, ss, se, al));
        } else {
            this.forEachBlock(plane, entropy, block -> this.decodeAcRefineBlock(plane, entropy, block, ss, se, al));
        }
    }

    private void decodeSequentialBlock(final Plane component, final EntropyReader entropy, final int block) throws IOException {
        this.decodeDcFirstBlock(component, entropy, block, 0);
        this.decodeAcFirstBlock(component, entropy, block, 1, 63, 0);
    }

    private void decodeDcFirstBlock(final Plane component, final EntropyReader entropy, final int block, final int shift) throws IOException {
        final HuffmanTable table = component.dcTable;
        final int bits = table.decode(entropy);
        // DC MAGNITUDE CATEGORY (SSSS) IS 0..15. A CORRUPT TABLE CAN YIELD ANY BYTE, SO REJECT OUT-OF-RANGE
        // INSTEAD OF FEEDING A BOGUS BIT COUNT INTO receiveExtend
        if (bits > 15) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_DC_CATEGORY) + "Failed to decode the JPEG DC coefficient due to invalid magnitude category: " + bits);
        component.dc += entropy.receiveExtend(bits);
        component.coefficients[block] = component.dc << shift;
    }

    private void decodeAcFirstBlock(final Plane component, final EntropyReader entropy, final int block,
                                    final int start, final int end, final int shift) throws IOException {
        if (this.eobRun > 0) {
            this.eobRun--;
            return;
        }

        final HuffmanTable table = component.acTable;
        int k = start;
        while (k <= end) {
            final int symbol;
            try {
                symbol = table.decode(entropy);
            } catch (final CodecException e) {
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_AC_HUFFMAN) + "Failed to decode the JPEG AC coefficients due to invalid Huffman code for component " +
                        component.id + " block " + (block / 64) + " range " + start + "-" + end +
                        " shift " + shift, e);
            }
            final int run = symbol >>> 4;
            final int bits = symbol & 0x0F;
            if (bits == 0) {
                if (run == 15) {
                    k += 16;
                    continue;
                }
                this.eobRun = (1 << run) + entropy.readBits(run) - 1;
                return;
            }
            k += run;
            if (k > end) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_AC_RUN) + "Failed to decode the JPEG AC coefficients due to a run exceeding the spectral selection");
            component.coefficients[block + ZIGZAG[k]] = entropy.receiveExtend(bits) << shift;
            k++;
        }
    }

    private void decodeAcRefineBlock(final Plane component, final EntropyReader entropy, final int block,
                                     final int start, final int end, final int shift) throws IOException {
        final int bit = 1 << shift;
        if (this.eobRun > 0) {
            this.refineNonZero(component.coefficients, block, start, end, bit, entropy);
            this.eobRun--;
            return;
        }

        final HuffmanTable table = component.acTable;
        int k = start;
        while (k <= end) {
            final int symbol;
            try {
                symbol = table.decode(entropy);
            } catch (final CodecException e) {
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_AC_REFINE_HUFFMAN) + "Failed to refine the JPEG AC coefficients due to invalid Huffman code for component " +
                        component.id + " block " + (block / 64) + " range " + start + "-" + end +
                        " shift " + shift, e);
            }
            int run = symbol >>> 4;
            final int bits = symbol & 0x0F;
            final int value;
            if (bits == 0) {
                if (run < 15) {
                    this.eobRun = (1 << run) + entropy.readBits(run);
                    this.refineNonZero(component.coefficients, block, k, end, bit, entropy);
                    this.eobRun--;
                    return;
                }
                value = 0;
                run = 15;
            } else if (bits == 1) {
                value = entropy.readBit() == 1 ? bit : -bit;
            } else {
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_AC_REFINE_SYMBOL) + "Failed to refine the JPEG AC coefficients due to invalid progressive refinement symbol");
            }

            while (k <= end) {
                final int index = block + ZIGZAG[k];
                final int coefficient = component.coefficients[index];
                if (coefficient != 0) {
                    this.refineCoefficient(component.coefficients, index, bit, entropy);
                } else {
                    if (run == 0) break;
                    run--;
                }
                k++;
            }
            if (value != 0) {
                if (k > end) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_AC_REFINE_RUN) + "Failed to refine the JPEG AC coefficients due to a run exceeding the spectral selection");
                component.coefficients[block + ZIGZAG[k]] = value;
            }
            k++;
        }
    }

    private void refineNonZero(final int[] coefficients, final int block, final int start,
                               final int end, final int bit, final EntropyReader entropy) throws IOException {
        for (int k = start; k <= end; k++) {
            final int index = block + ZIGZAG[k];
            if (coefficients[index] != 0) this.refineCoefficient(coefficients, index, bit, entropy);
        }
    }

    private void refineCoefficient(final int[] coefficients, final int index, final int bit,
                                   final EntropyReader entropy) throws IOException {
        final int value = coefficients[index];
        final int correction = entropy.readBit();
        if ((Math.abs(value) & bit) == 0 && correction == 1) coefficients[index] += value > 0 ? bit : -bit;
    }

    private void forEachMcu(final Plane[] planes, final EntropyReader entropy, final BlockConsumer consumer) throws IOException {
        int restartCount = 0;
        int mcu = 0;
        final int mcusX = this.picture.mcusX();
        final int mcusY = this.picture.mcusY();
        final int total = mcusX * mcusY;
        for (int my = 0; my < mcusY; my++) {
            for (int mx = 0; mx < mcusX; mx++) {
                for (final Plane component: planes) {
                    for (int y = 0; y < component.v; y++) {
                        for (int x = 0; x < component.h; x++) {
                            final int blockX = mx * component.h + x;
                            final int blockY = my * component.v + y;
                            consumer.accept(component, component.blockOffset(blockX, blockY));
                        }
                    }
                }
                mcu++;
                restartCount = this.advanceRestart(entropy, restartCount, mcu < total);
            }
        }
    }

    // NON-INTERLEAVED ITERATION: WALKS THE COMPONENT'S OWN BLOCK GRID (NOT THE MCU-PADDED ONE).
    // blockOffset() STILL USES THE MCU-PADDED blocksX STRIDE SO COEFFICIENTS LAND IN THE SHARED BUFFER.
    private void forEachBlock(final Plane component, final EntropyReader entropy, final SingleBlockConsumer consumer) throws IOException {
        int restartCount = 0;
        int blockIndex = 0;
        final int total = component.widthInBlocks * component.heightInBlocks;
        for (int y = 0; y < component.heightInBlocks; y++) {
            for (int x = 0; x < component.widthInBlocks; x++) {
                consumer.accept(component.blockOffset(x, y));
                blockIndex++;
                restartCount = this.advanceRestart(entropy, restartCount, blockIndex < total);
            }
        }
    }

    private int advanceRestart(final EntropyReader entropy, final int count, final boolean moreData) throws IOException {
        if (this.restartInterval <= 0 || !moreData) return count;
        final int next = count + 1;
        if (next < this.restartInterval) return next;
        entropy.consumeRestart();
        for (final Plane component: this.planes) component.dc = 0;
        this.eobRun = 0;
        return 0;
    }

    private void writeColorBgra(final ByteBuffer out) {
        final boolean rgb = this.picture.rgb();
        final int width = this.picture.width();
        final int height = this.picture.height();
        final int maxH = this.picture.maxH();
        final int maxV = this.picture.maxV();
        final Plane yc = this.planes[0];
        final Plane cbc = this.planes[1];
        final Plane crc = this.planes[2];
        final byte[] ySrc = yc.samples;
        final byte[] cbSrc = cbc.samples;
        final byte[] crSrc = crc.samples;
        final int yStride = yc.blocksX * 8;
        final int cbStride = cbc.blocksX * 8;
        final int crStride = crc.blocksX * 8;

        // PRECOMPUTE PER-DESTINATION-COLUMN SAMPLE INDICES (REMOVES MUL/DIV/MIN PER PIXEL). EVERY COMPONENT, LUMA
        // INCLUDED, IS RESAMPLED ONTO THE MAX SAMPLING GRID WITH CLAMPED INDEXES, SO ANY T.81 LAYOUT (4:4:4, 4:2:2,
        // 4:2:0, 4:1:1, 4:4:0 OR CHROMA SAMPLED ABOVE LUMA) STAYS IN BOUNDS AT THE COST OF ONE TABLE LOOKUP.
        final int[] yX = new int[width];
        final int[] cbX = new int[width];
        final int[] crX = new int[width];
        final int ySampleW = yc.blocksX * 8;
        final int cbSampleW = cbc.blocksX * 8;
        final int crSampleW = crc.blocksX * 8;
        for (int x = 0; x < width; x++) {
            yX[x] = Math.min(ySampleW - 1, (x * yc.h) / maxH);
            cbX[x] = Math.min(cbSampleW - 1, (x * cbc.h) / maxH);
            crX[x] = Math.min(crSampleW - 1, (x * crc.h) / maxH);
        }

        final int ySampleH = yc.blocksY * 8;
        final int cbSampleH = cbc.blocksY * 8;
        final int crSampleH = crc.blocksY * 8;
        for (int y = 0; y < height; y++) {
            final int yRow = Math.min(ySampleH - 1, (y * yc.v) / maxV) * yStride;
            final int cbRow = Math.min(cbSampleH - 1, (y * cbc.v) / maxV) * cbStride;
            final int crRow = Math.min(crSampleH - 1, (y * crc.v) / maxV) * crStride;
            for (int x = 0; x < width; x++) {
                final int c0 = ySrc[yRow + yX[x]] & 0xFF;
                final int c1 = cbSrc[cbRow + cbX[x]] & 0xFF;
                final int c2 = crSrc[crRow + crX[x]] & 0xFF;
                final int r, g, b;
                if (rgb) {
                    r = c0;
                    g = c1;
                    b = c2;
                } else {
                    r = MathUtil.clip255(c0 + CR_TO_R[c2]);
                    g = MathUtil.clip255(c0 + ((CB_TO_G[c1] + CR_TO_G[c2]) >> 16));
                    b = MathUtil.clip255(c0 + CB_TO_B[c1]);
                }
                out.putInt(0xFF000000 | (r << 16) | (g << 8) | b);
            }
        }
    }

    // UTILITY
    // INTEGER IDCT (libjpeg "islow"): ROW PASS THEN COLUMN PASS WITH INLINED DEQUANTIZATION.
    // ROW PASS WRITES TO 64-INT SCRATCH. COLUMN PASS LEVEL-SHIFTS BY 128, CLAMPS, AND WRITES BYTES DIRECTLY.
    private static void idct(final int[] coef, final int block, final int[] quant,
                             final int[] tmp, final byte[] dst, final int dstOff, final int dstStride) {
        // FAST PATH: ENTIRE BLOCK IS DC ONLY (FLAT 8x8)
        int ac = 1;
        while (ac < 64 && coef[block + ac] == 0) ac++;
        if (ac == 64) {
            final int dc = MathUtil.clip255(((coef[block] * quant[0] + 4) >> 3) + 128);
            final byte b = (byte) dc;
            for (int y = 0; y < 8; y++) {
                final int row = dstOff + y * dstStride;
                dst[row]     = b; dst[row + 1] = b; dst[row + 2] = b; dst[row + 3] = b;
                dst[row + 4] = b; dst[row + 5] = b; dst[row + 6] = b; dst[row + 7] = b;
            }
            return;
        }

        // ROW PASS
        for (int row = 0; row < 8; row++) {
            final int b = block + row * 8;
            final int q = row * 8;

            // FAST ROW PATH: ALL AC IN ROW ARE ZERO -> CONSTANT ROW
            if (coef[b + 1] == 0 && coef[b + 2] == 0 && coef[b + 3] == 0 &&
                coef[b + 4] == 0 && coef[b + 5] == 0 && coef[b + 6] == 0 && coef[b + 7] == 0) {
                final int dcval = (coef[b] * quant[q]) << PASS1_BITS;
                final int o = row * 8;
                tmp[o]     = dcval; tmp[o + 1] = dcval; tmp[o + 2] = dcval; tmp[o + 3] = dcval;
                tmp[o + 4] = dcval; tmp[o + 5] = dcval; tmp[o + 6] = dcval; tmp[o + 7] = dcval;
                continue;
            }

            int z2 = coef[b + 2] * quant[q + 2];
            int z3 = coef[b + 6] * quant[q + 6];
            int z1 = (z2 + z3) * FIX_0_541196100;
            int tmp2 = z1 + z3 * (-FIX_1_847759065);
            int tmp3 = z1 + z2 * FIX_0_765366865;

            z2 = coef[b] * quant[q];
            z3 = coef[b + 4] * quant[q + 4];
            int tmp0 = (z2 + z3) << CONST_BITS;
            int tmp1 = (z2 - z3) << CONST_BITS;

            final int tmp10 = tmp0 + tmp3;
            final int tmp13 = tmp0 - tmp3;
            final int tmp11 = tmp1 + tmp2;
            final int tmp12 = tmp1 - tmp2;

            tmp0 = coef[b + 7] * quant[q + 7];
            tmp1 = coef[b + 5] * quant[q + 5];
            tmp2 = coef[b + 3] * quant[q + 3];
            tmp3 = coef[b + 1] * quant[q + 1];

            z1 = tmp0 + tmp3;
            z2 = tmp1 + tmp2;
            z3 = tmp0 + tmp2;
            int z4 = tmp1 + tmp3;
            final int z5 = (z3 + z4) * FIX_1_175875602;

            tmp0 *= FIX_0_298631336;
            tmp1 *= FIX_2_053119869;
            tmp2 *= FIX_3_072711026;
            tmp3 *= FIX_1_501321110;
            z1 *= -FIX_0_899976223;
            z2 *= -FIX_2_562915447;
            z3 *= -FIX_1_961570560;
            z4 *= -FIX_0_390180644;

            z3 += z5;
            z4 += z5;

            tmp0 += z1 + z3;
            tmp1 += z2 + z4;
            tmp2 += z2 + z3;
            tmp3 += z1 + z4;

            final int o = row * 8;
            tmp[o]     = (tmp10 + tmp3 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 7] = (tmp10 - tmp3 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 1] = (tmp11 + tmp2 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 6] = (tmp11 - tmp2 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 2] = (tmp12 + tmp1 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 5] = (tmp12 - tmp1 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 3] = (tmp13 + tmp0 + PASS1_ROUND) >> PASS1_SHIFT;
            tmp[o + 4] = (tmp13 - tmp0 + PASS1_ROUND) >> PASS1_SHIFT;
        }

        // COLUMN PASS: WRITES INTO dst[] APPLYING LEVEL SHIFT +128 AND CLAMP TO 0..255
        for (int col = 0; col < 8; col++) {
            int z2 = tmp[2 * 8 + col];
            int z3 = tmp[6 * 8 + col];
            int z1 = (z2 + z3) * FIX_0_541196100;
            int tmp2 = z1 + z3 * (-FIX_1_847759065);
            int tmp3 = z1 + z2 * FIX_0_765366865;

            z2 = tmp[col];
            z3 = tmp[4 * 8 + col];
            int tmp0 = (z2 + z3) << CONST_BITS;
            int tmp1 = (z2 - z3) << CONST_BITS;

            final int tmp10 = tmp0 + tmp3;
            final int tmp13 = tmp0 - tmp3;
            final int tmp11 = tmp1 + tmp2;
            final int tmp12 = tmp1 - tmp2;

            tmp0 = tmp[7 * 8 + col];
            tmp1 = tmp[5 * 8 + col];
            tmp2 = tmp[3 * 8 + col];
            tmp3 = tmp[8 + col];

            z1 = tmp0 + tmp3;
            z2 = tmp1 + tmp2;
            z3 = tmp0 + tmp2;
            int z4 = tmp1 + tmp3;
            final int z5 = (z3 + z4) * FIX_1_175875602;

            tmp0 *= FIX_0_298631336;
            tmp1 *= FIX_2_053119869;
            tmp2 *= FIX_3_072711026;
            tmp3 *= FIX_1_501321110;
            z1 *= -FIX_0_899976223;
            z2 *= -FIX_2_562915447;
            z3 *= -FIX_1_961570560;
            z4 *= -FIX_0_390180644;

            z3 += z5;
            z4 += z5;

            tmp0 += z1 + z3;
            tmp1 += z2 + z4;
            tmp2 += z2 + z3;
            tmp3 += z1 + z4;

            final int base = dstOff + col;
            dst[base]                 = (byte) MathUtil.clip255(((tmp10 + tmp3 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 7] = (byte) MathUtil.clip255(((tmp10 - tmp3 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride]     = (byte) MathUtil.clip255(((tmp11 + tmp2 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 6] = (byte) MathUtil.clip255(((tmp11 - tmp2 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 2] = (byte) MathUtil.clip255(((tmp12 + tmp1 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 5] = (byte) MathUtil.clip255(((tmp12 - tmp1 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 3] = (byte) MathUtil.clip255(((tmp13 + tmp0 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
            dst[base + dstStride * 4] = (byte) MathUtil.clip255(((tmp13 - tmp0 + PASS2_ROUND) >> PASS2_SHIFT) + 128);
        }
    }

    // NESTED TYPES
    @FunctionalInterface
    private interface BlockConsumer {
        void accept(Plane component, int block) throws IOException;
    }

    @FunctionalInterface
    private interface SingleBlockConsumer {
        void accept(int block) throws IOException;
    }

    // WHAT ONE COMPONENT DECODES INTO, WITH THE TABLES OF THE SCAN IN PROGRESS
    private static final class Plane {
        private final int id;
        private final int h;
        private final int v;
        private final int blocksX;
        private final int blocksY;
        private final int widthInBlocks;
        private final int heightInBlocks;
        private final int[] quant;
        private final int[] coefficients;
        private byte[] samples;
        private HuffmanTable dcTable;
        private HuffmanTable acTable;
        private int dc;

        private Plane(final Component component) {
            this.id = component.id;
            this.h = component.h;
            this.v = component.v;
            this.blocksX = component.blocksX;
            this.blocksY = component.blocksY;
            this.widthInBlocks = component.widthInBlocks;
            this.heightInBlocks = component.heightInBlocks;
            this.quant = component.quant;
            this.coefficients = new int[this.blocksX * this.blocksY * 64];
        }

        private int blockOffset(final int x, final int y) {
            return (y * this.blocksX + x) * 64;
        }
    }

    static final class HuffmanTable {
        private static final int LUT_BITS = 8;
        private static final int LUT_SIZE = 1 << LUT_BITS;

        private final int[] maxCode = new int[18];
        private final int[] valueOffset = new int[17];
        private final int[] values;
        // PER-PREFIX FAST LOOKUP: ENTRY 0 = NO MATCH (CODE LONGER THAN LUT_BITS),
        // OTHERWISE (LENGTH << 8) | SYMBOL WITH LENGTH IN 1..LUT_BITS AND SYMBOL IN 0..255
        private final int[] lut = new int[LUT_SIZE];

        HuffmanTable(final int[] counts, final int[] values) throws CodecException {
            this.values = values;
            Arrays.fill(this.maxCode, -1);
            int code = 0;
            int index = 0;
            for (int length = 1; length <= 16; length++) {
                final int count = counts[length];
                if (count > 0) {
                    // REJECT AN OVERSUBSCRIBED (NON-CANONICAL) CODE: MORE CODES AT THIS LENGTH THAN THE
                    // CODE SPACE ALLOWS OVERFLOWS THE LUT PREFIX ((code+n) << (LUT_BITS-length)) PAST 255
                    // AND THE values[] INDEXING: AN AIOOBE THAT WOULD ESCAPE THE IOException CONTRACT
                    if (code + count > (1 << length)) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_HUFFMAN_OVERSUBSCRIBED) + "Failed to build the JPEG Huffman table due to oversubscribed codes");
                    this.maxCode[length] = code + count - 1;
                    this.valueOffset[length] = index - code;
                    // FILL LOOKUP TABLE FOR CODES THAT FIT IN LUT_BITS
                    if (length <= LUT_BITS) {
                        for (int n = 0; n < count; n++) {
                            final int sym = values[index + n] & 0xFF;
                            final int entry = (length << 8) | sym;
                            final int prefix = (code + n) << (LUT_BITS - length);
                            final int suffixes = 1 << (LUT_BITS - length);
                            for (int s = 0; s < suffixes; s++) this.lut[prefix | s] = entry;
                        }
                    }
                    index += count;
                    code += count;
                }
                code <<= 1;
            }
            this.maxCode[17] = Integer.MAX_VALUE;
        }

        int decode(final EntropyReader r) throws CodecException {
            if (r.bitCount < LUT_BITS) r.refill();
            if (r.bitCount >= LUT_BITS) {
                final int peek = (int) (r.bitBuf >>> (r.bitCount - LUT_BITS)) & (LUT_SIZE - 1);
                final int entry = this.lut[peek];
                if (entry != 0) {
                    r.bitCount -= entry >>> 8;
                    return entry & 0xFF;
                }
            }
            // SLOW PATH: WALK BIT-BY-BIT (FOR CODES > LUT_BITS OR LOW BUFFER STATE NEAR EOF)
            int code = 0;
            for (int length = 1; length <= 16; length++) {
                code = (code << 1) | r.readBit();
                if (code <= this.maxCode[length]) return this.values[this.valueOffset[length] + code];
            }
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_HUFFMAN_CODE) + "Failed to decode the JPEG Huffman code due to invalid code");
        }
    }

    private static final class EntropyReader {
        private final ByteBuffer input;
        long bitBuf;
        int bitCount;
        // ENTROPY BYTES FED INTO bitBuf. A SCAN THAT ENDS WITH ZERO OF THEM MADE NO PROGRESS AT ALL
        int consumed;
        private int pendingMarker = -1;

        EntropyReader(final ByteBuffer input) {
            this.input = input;
        }

        // FAST REFILL: ACCUMULATES UP TO 32 BITS INTO bitBuf. STOPS AT TRUNCATION OR EMBEDDED MARKER.
        void refill() throws CodecException {
            while (this.bitCount <= 24) {
                if (this.pendingMarker >= 0 || !this.input.hasRemaining()) return;
                final int v = this.input.get() & 0xFF;
                if (v == 0xFF) {
                    int marker;
                    do {
                        if (!this.input.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_ENTROPY_TRUNCATED) + "Failed to read the JPEG entropy stream due to truncated data");
                        marker = this.input.get() & 0xFF;
                    } while (marker == 0xFF);
                    if (marker != 0x00) {
                        this.pendingMarker = marker;
                        return;
                    }
                    // STUFFED 0xFF00 -> EMIT REAL 0xFF
                    this.bitBuf = (this.bitBuf << 8) | 0xFF;
                } else {
                    this.bitBuf = (this.bitBuf << 8) | v;
                }
                this.bitCount += 8;
                this.consumed++;
            }
        }

        int readBit() throws CodecException {
            if (this.bitCount == 0) {
                this.refill();
                if (this.bitCount == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_ENTROPY_MARKER_BIT) + "Failed to read the JPEG entropy stream due to unexpected marker FF" + String.format("%02X", this.pendingMarker));
            }
            this.bitCount--;
            return (int) (this.bitBuf >>> this.bitCount) & 1;
        }

        int readBits(final int count) throws CodecException {
            if (count == 0) return 0;
            if (this.bitCount < count) {
                this.refill();
                if (this.bitCount < count) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_ENTROPY_MARKER_BITS) + "Failed to read the JPEG entropy stream due to unexpected marker FF" + String.format("%02X", this.pendingMarker));
            }
            this.bitCount -= count;
            return (int) (this.bitBuf >>> this.bitCount) & ((1 << count) - 1);
        }

        int receiveExtend(final int count) throws CodecException {
            if (count == 0) return 0;
            final int value = this.readBits(count);
            final int threshold = 1 << (count - 1);
            return value < threshold ? value - ((1 << count) - 1) : value;
        }

        void consumeRestart() throws CodecException {
            this.bitCount = 0;
            this.bitBuf = 0L;
            int marker = -1;
            if (this.pendingMarker >= 0) {
                marker = this.pendingMarker;
                this.pendingMarker = -1;
            } else {
                while (this.input.hasRemaining()) {
                    final int value = this.input.get() & 0xFF;
                    if (value != 0xFF) continue;
                    do {
                        if (!this.input.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_RESTART_TRUNCATED) + "Failed to read the JPEG restart marker due to truncated data");
                        marker = this.input.get() & 0xFF;
                    } while (marker == 0xFF);
                    break;
                }
            }
            if (marker < 0xD0 || marker > 0xD7) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DECODER_RESTART_EXPECTED) + "Failed to read the JPEG restart marker due to a different marker found");
        }
    }
}
