package org.watermedia.api.codecs.readers.webp.lossy;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.MathUtil;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.api.codecs.readers.webp.lossy.VP8Tables.*;

/** RFC 6386 VP8 key-frame decoder of lossy WebP into packed opaque ARGB; one instance reuses its planes and scratch across frames. */
public final class VP8LossyDecoder {
    static final Marker IT = MarkerManager.getMarker(VP8LossyDecoder.class.getSimpleName());

    // CAPS
    // EVERY MACROBLOCK CODES ITS LUMA AND CHROMA MODES IN PARTITION 0, ABOUT 3.4 BITS AT THE CHEAPEST: A PARTITION 0
    // UNDER 2 BITS PER MACROBLOCK CANNOT HOLD THE FRAME AND IS REFUSED BEFORE ANY PLANE IS ALLOCATED
    private static final int MAX_MBS_PER_P0_BYTE = 4;

    // COEFFICIENT PROBABILITIES, FLAT IN [TYPE][BAND][CONTEXT][NODE] ORDER
    private static final int NODES = 11;
    private static final int BAND_PROBS = 3 * NODES;
    private static final int TYPE_PROBS = 8 * BAND_PROBS;
    private static final int[] DEFAULT_PROBS = flatten(DEFAULT_COEFF_PROBS);
    private static final int[] UPDATE_PROBS = flatten(COEFF_UPDATE_PROBS);
    // STAND-IN BYTES OF AN UNUSABLE TOKEN PARTITION REPAIRED WITHOUT A PREVIOUS ONE, ONLY EVER READ
    private static final byte[] ZERO_PARTITION = new byte[2];
    // YUV TO RGB: CLIP[v + CLIP_OFFSET] = clamp(v, 0, 255) FOR EVERY REACHABLE (LUMA + CHROMA TERM) >> 8, WHICH SPANS [-277, 534]
    private static final int CLIP_OFFSET = 512;
    private static final int[] CLIP = new int[3 * CLIP_OFFSET];

    static {
        for (int i = 0; i < CLIP.length; i++) CLIP[i] = MathUtil.clip255(i - CLIP_OFFSET);
    }

    // PLANES WITH MACROBLOCK PADDING, GROWN FOR A LARGER FRAME AND NEVER CLEARED: EVERY SAMPLE IS PREDICTED BEFORE IT IS READ
    private byte[] yPln = new byte[0];
    private byte[] uPln = new byte[0];
    private byte[] vPln = new byte[0];
    // PER MACROBLOCK COLUMN: NON-ZERO FLAGS OF THE BLOCKS ABOVE AND THE SUBBLOCK MODES ABOVE
    private int[] topNzY = new int[0];
    private int[] topNzU = new int[0];
    private int[] topNzV = new int[0];
    private int[] topNzDc = new int[0];
    private SubMode[] topSubModes = new SubMode[0];
    // LOOP FILTER INPUT OF THE LAST TWO MACROBLOCK ROWS: SEGMENT << 2 | I4X4 << 1 | INNER EDGES
    private byte[] mbFilter = new byte[0];
    // THE FRAME BYTES WHEN THE SOURCE BUFFER EXPOSES NO ARRAY
    private byte[] source = new byte[0];
    private final int[] probs = new int[DEFAULT_PROBS.length];
    // SCRATCH OF ONE MACROBLOCK
    private final short[] coeffs = new short[16];
    private final short[] y2dc = new short[16];
    private final int[] tmp = new int[16];
    private final byte[] above = new byte[16];
    private final byte[] left = new byte[16];
    private final SubMode[] subModes = new SubMode[16];
    private final SubMode[] leftSubModes = new SubMode[4];

    /** Creates a decoder whose planes and scratch grow with the largest frame it decodes. */
    public VP8LossyDecoder() {}

    /** Decodes an opaque VP8 key frame of the declared size into packed ARGB at stride {@code width} (BGRA bytes once written little-endian), in {@code reuse} when it holds the frame; {@code warned} latches the repair notice. */
    public int[] decode(final ByteBuffer data, final int width, final int height, final boolean[] warned, final int[] reuse) throws CodecException {
        final ByteBuffer buf = data.slice().order(ByteOrder.LITTLE_ENDIAN);

        // RFC6386 SECTION 9.1: PARSE UNCOMPRESSED FRAME HEADER
        final FrameInfo frm = parseFrameHeader(buf);
        if (!frm.keyFrame) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_INTERFRAME) + "Failed to decode the VP8 frame due to unsupported interframes, only key frames are supported");
        if (frm.w <= 0 || frm.h <= 0)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_FRAME_SIZE) + "Failed to decode the VP8 frame due to invalid frame size: " + frm.w + "x" + frm.h);
        // THE CONTAINER (SIMPLE HEADER, VP8X CANVAS OR ANMF FRAME) AND THE BITSTREAM MUST AGREE:
        // CALLERS SIZE THEIR OUTPUT BUFFERS FROM THE CONTAINER, SO A MISMATCH WOULD OVERRUN THEM
        if (frm.w != width || frm.h != height)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_MISMATCH) + "Failed to decode the VP8 frame due to size mismatch with the container: frame is " + frm.w + "x" + frm.h + ", container declares " + width + "x" + height);

        // PARTITION 0 IS THE COMPRESSED HEADER. p0Sz COMES FROM THE FRAME TAG AND CAN OVERRUN THE CHUNK
        if (frm.hdrSz + frm.p0Sz > buf.limit()) {
            if (!WaterMediaConfig.codecs.vp8.brokenTokens)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_PARTITION_0) + "Failed to decode the VP8 frame due to broken partition 0: declared " + frm.p0Sz + " bytes, chunk has " + (buf.limit() - frm.hdrSz));
            repaired(warned, "Broken VP8 partition 0: declared {} bytes, only {} available; clamping", frm.p0Sz, buf.limit() - frm.hdrSz);
            frm.p0Sz = buf.limit() - frm.hdrSz;
        }
        final int mbW = (frm.w + 15) >> 4;
        final int mbH = (frm.h + 15) >> 4;
        if ((long) mbW * mbH > (long) MAX_MBS_PER_P0_BYTE * frm.p0Sz)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_PARTITION_0_SMALL) + "Failed to decode the VP8 frame due to partition 0 too small for its macroblocks: "
                    + frm.p0Sz + " bytes for " + mbW + "x" + mbH + " macroblocks");

        // THE BOOL DECODERS READ A byte[]: THE SOURCE ARRAY ITSELF, OR ONE REUSED COPY WHEN THE BUFFER HAS NONE
        final byte[] src;
        final int base;
        if (buf.hasArray()) {
            src = buf.array();
            base = buf.arrayOffset();
        } else {
            if (this.source.length < buf.limit()) this.source = new byte[buf.limit()];
            buf.get(0, this.source, 0, buf.limit());
            src = this.source;
            base = 0;
        }
        final VP8BoolDecoder hdrBr = new VP8BoolDecoder(src, base + frm.hdrSz, base + frm.hdrSz + frm.p0Sz);

        // RFC6386 SECTION 9.2-9.11: PARSE COMPRESSED HEADER
        final State st = this.parseCompressedHeader(hdrBr, frm);
        // THE COMPRESSED HEADER IS FIXED-SHAPE (OVER A THOUSAND BOOLS), SO A PARTITION 0 THAT RAN
        // OUT WHILE PARSING IT MEANS EVERY FIELD BELOW WAS INVENTED. FAIL HERE, BEFORE THE
        // FRAME-SIZED PLANES ARE ALLOCATED FROM THOSE FIELDS
        if (hdrBr.eof())
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_HEADER_EOF) + "Failed to decode the VP8 frame due to truncated bitstream, bool decoder ran past partition 0 end");

        // RFC6386 SECTION 9.5: TOKEN PARTITION SIZES AND DECODERS
        buf.position(frm.hdrSz + frm.p0Sz);
        final VP8BoolDecoder[] tokBr = readTokenParts(buf, src, base, st.numParts, warned);

        // PLANES AND PER-MACROBLOCK CONTEXT, GROWN ONLY FOR A LARGER FRAME
        final int yStr = mbW * 16;
        final int uvStr = mbW * 8;
        if (this.yPln.length < yStr * mbH * 16) {
            this.yPln = new byte[yStr * mbH * 16];
            this.uPln = new byte[uvStr * mbH * 8];
            this.vPln = new byte[uvStr * mbH * 8];
        }
        if (this.topNzDc.length < mbW) {
            this.topNzY = new int[mbW * 4];
            this.topNzU = new int[mbW * 2];
            this.topNzV = new int[mbW * 2];
            this.topNzDc = new int[mbW];
            this.topSubModes = new SubMode[mbW * 4];
            this.mbFilter = new byte[mbW * 2];
        }
        Arrays.fill(this.topNzY, 0);
        Arrays.fill(this.topNzU, 0);
        Arrays.fill(this.topNzV, 0);
        Arrays.fill(this.topNzDc, 0);
        Arrays.fill(this.topSubModes, SubMode.B_DC);
        final int[] out = reuse != null && reuse.length >= frm.w * frm.h ? reuse : new int[frm.w * frm.h];

        // RFC6386 SECTION 15.1: A FRAME LEVEL OF 0 TURNS THE FILTER OFF, WHATEVER THE SEGMENT LEVELS SAY (LIBVPX, LIBWEBP)
        final boolean filter = st.loopLvl > 0;
        LOGGER.debug(IT, "Frame: {}x{} = {}x{} MBs, {} parts, loopLvl={}, skipProb={}", frm.w, frm.h, mbW, mbH, st.numParts, st.loopLvl, st.skipProb);

        // RFC6386 SECTIONS 11-15: ROW PIPELINE WHILE THE ROWS ARE CACHE-HOT. THE FILTER RUNS ONE ROW BEHIND THE DECODE,
        // SO PREDICTION STILL READS UNFILTERED SAMPLES, AND A ROW IS CONVERTED ONCE THE ROW BELOW IT IS FILTERED (THAT
        // FILTER REACHES THREE LINES UP)
        int converted = 0;
        for (int mbY = 0; mbY < mbH; mbY++) {
            this.decodeRow(hdrBr, tokBr[mbY % st.numParts], st, mbY, mbW, mbH, yStr, uvStr);
            if (filter && mbY > 0) this.filterRow(st, mbY - 1, mbW, yStr, uvStr);
            final int done = Math.min(frm.h, 16 * (filter ? mbY - 1 : mbY + 1));
            if (done > converted) {
                this.convert(out, frm.w, converted, done, yStr, uvStr);
                converted = done;
            }
        }
        if (filter) this.filterRow(st, mbH - 1, mbW, yStr, uvStr);
        this.convert(out, frm.w, converted, frm.h, yStr, uvStr);
        return out;
    }

    // RFC6386 SECTION 9: FRAME HEADER AND PARTITIONS
    // RFC6386 SECTION 9.5: ONE BOOL DECODER PER TOKEN PARTITION. FILE SIZES CAN BE BROKEN (OVERLONG, TRUNCATED TABLE,
    // EMPTY PARTITION): STRICT MODE FAILS, codecs.vp8.brokenTokens CLAMPS THEM AND STANDS IN THE PREVIOUS PARTITION OR
    // ZEROED DATA FOR AN UNUSABLE ONE, SO THE MACROBLOCK LOOP STILL RUNS BEST-EFFORT
    private static VP8BoolDecoder[] readTokenParts(final ByteBuffer buf, final byte[] src, final int base, final int numParts, final boolean[] warned) throws CodecException {
        final boolean repair = WaterMediaConfig.codecs.vp8.brokenTokens;

        // SIZE TABLE: 3 BYTES PER PARTITION EXCEPT THE LAST ONE (IMPLICIT REMAINDER)
        final int tableLen = (numParts - 1) * 3;
        if (buf.remaining() < tableLen) {
            if (!repair)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_SIZE_TABLE) + "Failed to read the VP8 partition size table due to truncated data: " + buf.remaining() + " of " + tableLen + " bytes");
            repaired(warned, "Truncated VP8 partition size table ({} of {} bytes); missing sizes assumed 0", buf.remaining(), tableLen);
        }
        final int[] partSz = new int[numParts];
        for (int i = 0; i < numParts - 1; i++)
            partSz[i] = buf.remaining() >= 3
                    ? (buf.get() & 0xFF) | ((buf.get() & 0xFF) << 8) | ((buf.get() & 0xFF) << 16)
                    : 0;

        // VALIDATE DECLARED SIZES AGAINST THE BYTES LEFT; THE LAST PARTITION TAKES THE REMAINDER
        int avail = buf.remaining();
        for (int i = 0; i < numParts - 1; i++) {
            if (partSz[i] > avail) {
                if (!repair)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_TOKEN_DECLARED) + "Failed to read the VP8 token partition " + i + " due to broken size: declared " + partSz[i] + " bytes, only " + avail + " available");
                repaired(warned, "Broken VP8 token partition {}: declared {} bytes, only {} available; clamping", i, partSz[i], avail);
                partSz[i] = avail;
            }
            avail -= partSz[i];
        }
        partSz[numParts - 1] = avail;

        final VP8BoolDecoder[] tokBr = new VP8BoolDecoder[numParts];
        int pos = base + buf.position();
        byte[] prevSrc = null;
        int prevStart = 0, prevEnd = 0;
        for (int i = 0; i < numParts; i++) {
            byte[] partSrc = src;
            int start = pos;
            int end = pos + partSz[i];
            pos = end;
            // THE BOOL DECODER NEEDS AT LEAST 2 BYTES; REPAIR BY DUPLICATING THE PREVIOUS
            // PARTITION BYTES OR, WHEN THERE IS NO PREVIOUS ONE, BY FAKING ZEROED DATA
            if (partSz[i] < 2) {
                if (!repair)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_TOKEN_SMALL) + "Failed to read the VP8 token partition " + i + " due to broken size: only " + partSz[i] + " bytes");
                repaired(warned, "Empty VP8 token partition {}; {}", i, prevSrc != null ? "duplicating previous partition" : "faking zeroed data");
                partSrc = prevSrc != null ? prevSrc : ZERO_PARTITION;
                start = prevSrc != null ? prevStart : 0;
                end = prevSrc != null ? prevEnd : ZERO_PARTITION.length;
            }
            prevSrc = partSrc;
            prevStart = start;
            prevEnd = end;
            tokBr[i] = new VP8BoolDecoder(partSrc, start, end);
        }
        return tokBr;
    }

    // ONE NOTICE PER READER: AN ANIMATED WEBP WITH BROKEN PARTITIONS WOULD OTHERWISE WARN ON EVERY FRAME
    private static void repaired(final boolean[] warned, final String pattern, final Object... args) {
        if (warned[0]) return;
        warned[0] = true;
        LOGGER.warn(IT, pattern, args);
    }

    // RFC6386 SECTION 9.1: FRAME HEADER, UNCOMPRESSED DATA CHUNK
    private static FrameInfo parseFrameHeader(final ByteBuffer buf) throws CodecException {
        if (buf.remaining() < 10) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_FRAME_SMALL) + "Failed to read the VP8 frame header due to small frame");

        final FrameInfo f = new FrameInfo();
        final int b0 = buf.get() & 0xFF;
        final int b1 = buf.get() & 0xFF;
        final int b2 = buf.get() & 0xFF;

        f.keyFrame = (b0 & 1) == 0;
        f.p0Sz = ((b0 >> 5) & 7) | (b1 << 3) | (b2 << 11);

        if (f.keyFrame) {
            // KEY FRAME START CODE: 0x9D 0x01 0x2A
            if ((buf.get() & 0xFF) != 0x9D || (buf.get() & 0xFF) != 0x01 || (buf.get() & 0xFF) != 0x2A)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_START_CODE) + "Failed to read the VP8 frame header due to invalid start code");
            f.w = buf.getShort() & 0x3FFF;
            f.h = buf.getShort() & 0x3FFF;
            f.hdrSz = 10;
        } else {
            f.hdrSz = 3;
        }
        return f;
    }

    // RFC6386 SECTIONS 9.2-9.11: COMPRESSED HEADER, WHOSE COEFFICIENT PROBABILITIES LAND IN probs
    private State parseCompressedHeader(final VP8BoolDecoder br, final FrameInfo frm) {
        final State st = new State();

        // RFC6386 SECTION 9.2: COLOR SPACE AND PIXEL TYPE (KEY FRAMES)
        if (frm.keyFrame) {
            br.readBool();
            br.readBool();
        }

        // RFC6386 SECTION 9.3: SEGMENT-BASED ADJUSTMENTS
        st.segEnabled = br.readBool();
        if (st.segEnabled) {
            st.segUpdMap = br.readBool();
            if (br.readBool()) {
                st.segAbsMode = br.readBool();
                for (int i = 0; i < 4; i++) if (br.readBool()) st.segQuant[i] = br.readSigned(7);
                for (int i = 0; i < 4; i++) if (br.readBool()) st.segLoop[i] = br.readSigned(6);
            }
            if (st.segUpdMap)
                for (int i = 0; i < 3; i++) if (br.readBool()) st.segProbs[i] = br.readLit(8);
        }

        // RFC6386 SECTION 9.4: LOOP FILTER TYPE AND LEVELS
        st.filterSimple = br.readBool();
        st.loopLvl = br.readLit(6);
        st.sharpLvl = br.readLit(3);
        st.useLfDelta = br.readBool();
        if (st.useLfDelta && br.readBool()) {
            for (int i = 0; i < 4; i++) if (br.readBool()) st.refLfDelta[i] = br.readSigned(6);
            for (int i = 0; i < 4; i++) if (br.readBool()) st.modeLfDelta[i] = br.readSigned(6);
        }

        // RFC6386 SECTION 9.5: TOKEN PARTITION COUNT
        st.numParts = 1 << br.readLit(2);

        // RFC6386 SECTION 9.6: DEQUANTIZATION INDICES
        final int yacIdx = br.readLit(7);
        final int ydcD = br.readBool() ? br.readSigned(4) : 0;
        final int y2dcD = br.readBool() ? br.readSigned(4) : 0;
        final int y2acD = br.readBool() ? br.readSigned(4) : 0;
        final int uvdcD = br.readBool() ? br.readSigned(4) : 0;
        final int uvacD = br.readBool() ? br.readSigned(4) : 0;

        // CALCULATE QUANTIZERS FOR EACH SEGMENT
        for (int seg = 0; seg < 4; seg++) {
            int base = yacIdx;
            if (st.segEnabled && st.segAbsMode) base = st.segQuant[seg];
            else if (st.segEnabled) base += st.segQuant[seg];

            st.segQ[seg][0] = DC_QUANT[MathUtil.clamp(base + ydcD, 0, 127)];
            st.segQ[seg][1] = AC_QUANT[MathUtil.clamp(base, 0, 127)];
            st.segQ[seg][2] = DC_QUANT[MathUtil.clamp(base + y2dcD, 0, 127)] * 2;
            st.segQ[seg][3] = Math.max(8, AC_QUANT[MathUtil.clamp(base + y2acD, 0, 127)] * 155 / 100);
            st.segQ[seg][4] = DC_QUANT[MathUtil.clamp(base + uvdcD, 0, 117)];
            st.segQ[seg][5] = AC_QUANT[MathUtil.clamp(base + uvacD, 0, 127)];
        }

        // RFC6386 SECTION 9.11: KEY FRAME REFRESH_ENTROPY_PROBS
        if (frm.keyFrame) br.readBool();

        // RFC6386 SECTIONS 13.4-13.5: THE DEFAULT COEFFICIENT PROBABILITIES, THEN THE UPDATES THE FRAME CODES
        final int[] probs = this.probs;
        System.arraycopy(DEFAULT_PROBS, 0, probs, 0, probs.length);
        for (int k = 0; k < probs.length; k++)
            if (br.readBool(UPDATE_PROBS[k])) probs[k] = br.readLit(8);

        // RFC6386 SECTION 11.1: MB_SKIP_COEFF
        st.useSkip = br.readBool();
        if (st.useSkip) st.skipProb = br.readLit(8);

        return st;
    }

    // RFC6386 SECTIONS 10-14: ONE MACROBLOCK ROW, MODES FROM PARTITION 0 AND RESIDUALS FROM THE ROW'S TOKEN PARTITION
    private void decodeRow(final VP8BoolDecoder hdrBr, final VP8BoolDecoder tbr, final State st, final int mbY,
                           final int mbW, final int mbH, final int yStr, final int uvStr) throws CodecException {
        final byte[] yPln = this.yPln;
        final byte[] uPln = this.uPln;
        final byte[] vPln = this.vPln;
        final int[] probs = this.probs;
        final short[] coeffs = this.coeffs;
        final short[] y2dc = this.y2dc;
        final int[] tmp = this.tmp;
        final int[] topNzY = this.topNzY;
        final int[] topNzU = this.topNzU;
        final int[] topNzV = this.topNzV;
        final int[] topNzDc = this.topNzDc;
        final SubMode[] topSubModes = this.topSubModes;
        final SubMode[] leftSubModes = this.leftSubModes;
        final SubMode[] subModes = this.subModes;
        int leftNzY = 0, leftNzU = 0, leftNzV = 0, leftNzDc = 0;
        Arrays.fill(leftSubModes, SubMode.B_DC);

        for (int mbX = 0; mbX < mbW; mbX++) {
            // RFC6386 SECTION 10: SEGMENT ID
            int seg = 0;
            if (st.segEnabled && st.segUpdMap) {
                if (!hdrBr.readBool(st.segProbs[0])) seg = hdrBr.readBool(st.segProbs[1]) ? 1 : 0;
                else seg = hdrBr.readBool(st.segProbs[2]) ? 3 : 2;
            }
            final int[] q = st.segQ[seg];

            // RFC6386 SECTION 11.1-11.2: SKIP AND LUMA MODE
            final boolean skip = st.useSkip && hdrBr.readBool(st.skipProb);
            final boolean isI4x4 = !hdrBr.readBool(145);

            final MBMode yMode;
            if (isI4x4) {
                // RFC6386 SECTION 11.2-11.3: I4X4 SUBBLOCK MODES
                yMode = null;
                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) {
                        final SubMode above = (j > 0) ? subModes[(j - 1) * 4 + i] : topSubModes[mbX * 4 + i];
                        final SubMode left = (i > 0) ? subModes[j * 4 + i - 1] : leftSubModes[j];
                        subModes[j * 4 + i] = readSubMode(hdrBr, above, left);
                    }

                // UPDATE SUBBLOCK MODE CONTEXT
                System.arraycopy(subModes, 12, topSubModes, mbX * 4, 4);
                for (int j = 0; j < 4; j++) leftSubModes[j] = subModes[j * 4 + 3];
            } else {
                // RFC6386 SECTION 11.2: 16X16 LUMA MODE TREE
                final int modeIdx;
                if (!hdrBr.readBool(156)) modeIdx = hdrBr.readBool(163) ? 1 : 0;
                else modeIdx = hdrBr.readBool(128) ? 3 : 2;
                yMode = MBMode.VALUES[modeIdx];

                // UPDATE SUBBLOCK MODE CONTEXT
                final SubMode derived = SubMode.fromMBMode(yMode);
                Arrays.fill(topSubModes, mbX * 4, mbX * 4 + 4, derived);
                Arrays.fill(leftSubModes, derived);
            }

            // RFC6386 SECTION 11.4: CHROMA MODE
            final int uvModeIdx;
            if (!hdrBr.readBool(142)) uvModeIdx = 0;
            else if (!hdrBr.readBool(114)) uvModeIdx = 1;
            else uvModeIdx = hdrBr.readBool(183) ? 3 : 2;
            final MBMode uvMode = MBMode.VALUES[uvModeIdx];

            // RFC6386 SECTION 12: INTRAFRAME PREDICTION. I4X4 SUBBLOCKS ARE PREDICTED ONE BY ONE WITH THEIR RESIDUALS
            final int yOff = mbY * 16 * yStr + mbX * 16;
            final int uvOff = mbY * 8 * uvStr + mbX * 8;
            final boolean hasAbove = mbY > 0, hasLeft = mbX > 0;
            if (!isI4x4) this.predictBlock(yMode, yPln, yOff, yStr, 16, hasAbove, hasLeft);
            this.predictBlock(uvMode, uPln, uvOff, uvStr, 8, hasAbove, hasLeft);
            this.predictBlock(uvMode, vPln, uvOff, uvStr, 8, hasAbove, hasLeft);

            // RFC6386 SECTION 13: DCT COEFFICIENT DECODING. A BLOCK COUNTS AS CODED WHEN ITS TOKENS RUN PAST ITS FIRST
            // POSITION: THAT IS ITS NEIGHBOURS' CONTEXT AND, OVER THE MACROBLOCK, WHAT ENABLES THE INNER LOOP FILTER EDGES
            // (LIBVPX eobtotal, FFMPEG nnz_total)
            boolean coded = false;
            if (!skip) {
                final int first;
                final int yType;
                if (!isI4x4) {
                    Arrays.fill(coeffs, (short) 0);
                    final int pos = decodeCoeffs(tbr, probs, 1, coeffs, 0, q[2], q[3], leftNzDc + topNzDc[mbX]);
                    leftNzDc = pos > 0 ? 1 : 0;
                    topNzDc[mbX] = leftNzDc;
                    coded = pos > 0;
                    // RFC6386 SECTION 14.3: THE WHT OF A LONE DC IS (dc + 3) >> 3 IN EVERY OUTPUT
                    if (pos > 1) inverseWHT(coeffs, y2dc, tmp);
                    else Arrays.fill(y2dc, (short) ((coeffs[0] + 3) >> 3));
                    first = 1;
                    yType = 0;
                } else {
                    first = 0;
                    yType = 3;
                }

                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) {
                        final int sOff = yOff + j * 4 * yStr + i * 4;
                        if (isI4x4) this.predictSubblock(subModes[j * 4 + i], yPln, yOff, sOff, yStr, mbX, mbY, mbW, i, j);
                        Arrays.fill(coeffs, (short) 0);
                        if (!isI4x4) coeffs[0] = y2dc[j * 4 + i];
                        final int pos = decodeCoeffs(tbr, probs, yType, coeffs, first, q[0], q[1], ((leftNzY >> j) & 1) + topNzY[mbX * 4 + i]);
                        addResidual(coeffs, pos, yPln, sOff, yStr, tmp);
                        final int nz = pos > first ? 1 : 0;
                        leftNzY = (leftNzY & ~(1 << j)) | (nz << j);
                        topNzY[mbX * 4 + i] = nz;
                        coded |= nz != 0;
                    }

                for (int j = 0; j < 2; j++)
                    for (int i = 0; i < 2; i++) {
                        Arrays.fill(coeffs, (short) 0);
                        final int pos = decodeCoeffs(tbr, probs, 2, coeffs, 0, q[4], q[5], ((leftNzU >> j) & 1) + topNzU[mbX * 2 + i]);
                        addResidual(coeffs, pos, uPln, uvOff + j * 4 * uvStr + i * 4, uvStr, tmp);
                        final int nz = pos > 0 ? 1 : 0;
                        leftNzU = (leftNzU & ~(1 << j)) | (nz << j);
                        topNzU[mbX * 2 + i] = nz;
                        coded |= nz != 0;
                    }

                for (int j = 0; j < 2; j++)
                    for (int i = 0; i < 2; i++) {
                        Arrays.fill(coeffs, (short) 0);
                        final int pos = decodeCoeffs(tbr, probs, 2, coeffs, 0, q[4], q[5], ((leftNzV >> j) & 1) + topNzV[mbX * 2 + i]);
                        addResidual(coeffs, pos, vPln, uvOff + j * 4 * uvStr + i * 4, uvStr, tmp);
                        final int nz = pos > 0 ? 1 : 0;
                        leftNzV = (leftNzV & ~(1 << j)) | (nz << j);
                        topNzV[mbX * 2 + i] = nz;
                        coded |= nz != 0;
                    }
            } else {
                // A SKIPPED MACROBLOCK CODES NO TOKEN: ITS CONTEXTS RESET AND AN I4X4 ONE IS PREDICTION ONLY
                leftNzY = 0;
                leftNzU = 0;
                leftNzV = 0;
                Arrays.fill(topNzY, mbX * 4, mbX * 4 + 4, 0);
                Arrays.fill(topNzU, mbX * 2, mbX * 2 + 2, 0);
                Arrays.fill(topNzV, mbX * 2, mbX * 2 + 2, 0);
                if (isI4x4) {
                    for (int j = 0; j < 4; j++)
                        for (int i = 0; i < 4; i++)
                            this.predictSubblock(subModes[j * 4 + i], yPln, yOff, yOff + j * 4 * yStr + i * 4, yStr, mbX, mbY, mbW, i, j);
                } else {
                    leftNzDc = 0;
                    topNzDc[mbX] = 0;
                }
            }

            // INNER-EDGE FILTERING APPLIES TO I4X4 MBS OR MBS THAT CODED COEFFICIENTS
            this.mbFilter[(mbY & 1) * mbW + mbX] = (byte) ((seg << 2) | (isI4x4 ? 2 : 0) | (isI4x4 || coded ? 1 : 0));

            // PER-MACROBLOCK EXHAUSTION CHECK (WHAT libwebp DOES): ONCE EITHER PARTITION IS
            // SPENT THE REMAINING GRID WOULD BE SYNTHESISED FROM IMPLICIT ZERO BYTES, WHICH IS
            // HOW A 2-BYTE TOKEN PARTITION "DECODES" A 64-MEGAPIXEL FRAME
            if (hdrBr.eof() || tbr.eof())
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_DECODER_MACROBLOCK_EOF) + "Failed to decode the VP8 frame due to truncated bitstream, bool decoder ran past partition end at macroblock "
                        + mbX + "," + mbY + " of " + mbW + "x" + mbH);
        }
    }

    // RFC6386 SECTION 13: TOKENS OF ONE BLOCK FROM POSITION first, type 0=Y_AFTER_Y2, 1=Y2, 2=UV OR 3=Y_I4X4. RETURNS THE
    // POSITION AFTER THE LAST TOKEN (LIBWEBP GetCoeffs): first WHEN THE BLOCK IS EMPTY, 16 AFTER A RUN OF ZEROS TO THE END
    private static int decodeCoeffs(final VP8BoolDecoder br, final int[] probs, final int type, final short[] out,
                                    final int first, final int dcQ, final int acQ, final int ctx) {
        final int typeBase = type * TYPE_PROBS;
        int p = typeBase + COEFF_BANDS[first] * BAND_PROBS + ctx * NODES;
        for (int n = first; n < 16; n++) {
            if (!br.readBool(probs[p])) return n;
            // AFTER A ZERO TOKEN THE EOB BRANCH IS SKIPPED: ONLY THE ZERO/NON-ZERO DECISION IS CODED, IN CONTEXT 0
            while (!br.readBool(probs[p + 1])) {
                if (++n == 16) return 16;
                p = typeBase + COEFF_BANDS[n] * BAND_PROBS;
            }
            // THE NEXT CONTEXT IS 1 AFTER A ONE AND 2 AFTER ANYTHING LARGER
            final int v;
            final int next;
            if (!br.readBool(probs[p + 2])) {
                v = 1;
                next = NODES;
            } else {
                v = largeValue(br, probs, p);
                next = 2 * NODES;
            }
            out[ZIGZAG[n]] = (short) ((br.readBool(128) ? -v : v) * (n == 0 ? dcQ : acQ));
            p = typeBase + COEFF_BANDS[n + 1] * BAND_PROBS + next;
        }
        return 16;
    }

    // RFC6386 SECTION 13.2: TOKEN VALUES FROM 2 UP, DCT_CAT1 TO DCT_CAT6 WITH THEIR EXTRA BITS
    private static int largeValue(final VP8BoolDecoder br, final int[] probs, final int p) {
        if (!br.readBool(probs[p + 3])) {
            if (!br.readBool(probs[p + 4])) return 2;
            return br.readBool(probs[p + 5]) ? 4 : 3;
        }
        if (!br.readBool(probs[p + 6])) {
            if (!br.readBool(probs[p + 7])) return 5 + readExtra(br, PCAT1);
            return 7 + readExtra(br, PCAT2);
        }
        final int b1 = br.readBool(probs[p + 8]) ? 1 : 0;
        final int b0 = br.readBool(probs[p + 9 + b1]) ? 1 : 0;
        final int cat = 2 * b1 + b0 + 2;
        return CATEGORY_BASE[cat] + readExtra(br, CATEGORY_PROBS[cat]);
    }

    private static int readExtra(final VP8BoolDecoder br, final int[] probs) {
        int v = 0;
        for (final int prob: probs) v = (v << 1) | (br.readBool(prob) ? 1 : 0);
        return v;
    }

    // RFC6386 SECTION 11.2: B-MODE TREE
    private static SubMode readSubMode(final VP8BoolDecoder br, final SubMode above, final SubMode left) {
        final int[] p = KF_BMODE_PROB[above.ordinal()][left.ordinal()];
        if (!br.readBool(p[0])) return SubMode.B_DC;
        if (!br.readBool(p[1])) return SubMode.B_TM;
        if (!br.readBool(p[2])) return SubMode.B_VE;
        if (!br.readBool(p[3])) {
            if (!br.readBool(p[4])) return SubMode.B_HE;
            return br.readBool(p[5]) ? SubMode.B_VR : SubMode.B_RD;
        }
        if (!br.readBool(p[6])) return SubMode.B_LD;
        if (!br.readBool(p[7])) return SubMode.B_VL;
        return br.readBool(p[8]) ? SubMode.B_HU : SubMode.B_HD;
    }

    // RFC6386 SECTION 14: DCT/WHT INVERSION
    private static void inverseWHT(final short[] in, final short[] out, final int[] t) {
        for (int i = 0; i < 4; i++) {
            final int a1 = in[i] + in[12 + i];
            final int b1 = in[4 + i] + in[8 + i];
            final int c1 = in[4 + i] - in[8 + i];
            final int d1 = in[i] - in[12 + i];
            t[i] = a1 + b1;
            t[4 + i] = c1 + d1;
            t[8 + i] = a1 - b1;
            t[12 + i] = d1 - c1;
        }

        for (int i = 0; i < 4; i++) {
            final int a1 = t[i * 4] + t[i * 4 + 3];
            final int b1 = t[i * 4 + 1] + t[i * 4 + 2];
            final int c1 = t[i * 4 + 1] - t[i * 4 + 2];
            final int d1 = t[i * 4] - t[i * 4 + 3];
            final int a2 = a1 + b1;
            final int b2 = c1 + d1;
            final int c2 = a1 - b1;
            final int d2 = d1 - c1;
            out[i * 4] = (short) ((a2 + 3) >> 3);
            out[i * 4 + 1] = (short) ((b2 + 3) >> 3);
            out[i * 4 + 2] = (short) ((c2 + 3) >> 3);
            out[i * 4 + 3] = (short) ((d2 + 3) >> 3);
        }
    }

    // ADDS THE RESIDUAL OF A BLOCK WHOSE TOKENS END AT pos. WITH ONLY THE DC SET (POSITION 1 OR LESS) THE FULL TRANSFORM
    // ADDS (dc + 4) >> 3 TO EVERY PIXEL, SO THAT IS ALL IT COMPUTES (LIBWEBP TransformDC)
    private static void addResidual(final short[] c, final int pos, final byte[] dst, final int off, final int str, final int[] t) {
        if (pos > 1) {
            inverseDCT(c, dst, off, str, t);
            return;
        }
        final int dc = (c[0] + 4) >> 3;
        if (dc == 0) return;
        for (int y = 0; y < 4; y++)
            for (int x = 0; x < 4; x++) {
                final int k = off + y * str + x;
                dst[k] = (byte) MathUtil.clip255((dst[k] & 0xFF) + dc);
            }
    }

    private static void inverseDCT(final short[] c, final byte[] dst, final int off, final int str, final int[] t) {
        for (int i = 0; i < 4; i++) {
            final int c0 = c[i], c1 = c[4 + i], c2 = c[8 + i], c3 = c[12 + i];
            final int a = c0 + c2;
            final int b = c0 - c2;
            int tmp1 = (c1 * SINPI8SQRT2) >> 16;
            int tmp2 = c3 + ((c3 * COSPI8SQRT2MINUS1) >> 16);
            final int tt = tmp1 - tmp2;
            tmp1 = c1 + ((c1 * COSPI8SQRT2MINUS1) >> 16);
            tmp2 = (c3 * SINPI8SQRT2) >> 16;
            final int d = tmp1 + tmp2;
            t[i] = a + d;
            t[12 + i] = a - d;
            t[4 + i] = b + tt;
            t[8 + i] = b - tt;
        }

        for (int i = 0; i < 4; i++) {
            final int t0 = t[i * 4], t1 = t[i * 4 + 1], t2 = t[i * 4 + 2], t3 = t[i * 4 + 3];
            final int a = t0 + t2;
            final int b = t0 - t2;
            int tmp1 = (t1 * SINPI8SQRT2) >> 16;
            int tmp2 = t3 + ((t3 * COSPI8SQRT2MINUS1) >> 16);
            final int tt = tmp1 - tmp2;
            tmp1 = t1 + ((t1 * COSPI8SQRT2MINUS1) >> 16);
            tmp2 = (t3 * SINPI8SQRT2) >> 16;
            final int d = tmp1 + tmp2;
            dst[off + i * str] = (byte) MathUtil.clip255((dst[off + i * str] & 0xFF) + ((a + d + 4) >> 3));
            dst[off + i * str + 3] = (byte) MathUtil.clip255((dst[off + i * str + 3] & 0xFF) + ((a - d + 4) >> 3));
            dst[off + i * str + 1] = (byte) MathUtil.clip255((dst[off + i * str + 1] & 0xFF) + ((b + tt + 4) >> 3));
            dst[off + i * str + 2] = (byte) MathUtil.clip255((dst[off + i * str + 2] & 0xFF) + ((b - tt + 4) >> 3));
        }
    }

    // RFC6386 SECTION 12: INTRAFRAME PREDICTION
    // PREDICTS A WHOLE sz x sz BLOCK (THE 16X16 LUMA OR AN 8X8 CHROMA PLANE) FROM THE UNFILTERED ROW ABOVE AND COLUMN TO
    // THE LEFT, OR THE LIBWEBP BORDERS WHERE THEY ARE MISSING: 127 ABOVE THE FRAME, 129 LEFT OF IT
    private void predictBlock(final MBMode mode, final byte[] dst, final int off, final int str, final int sz,
                              final boolean hasAbove, final boolean hasLeft) {
        final byte[] above = this.above;
        final byte[] left = this.left;
        if (hasAbove) System.arraycopy(dst, off - str, above, 0, sz);
        else Arrays.fill(above, 0, sz, (byte) 127);
        if (hasLeft) getLeft(dst, off, str, sz, left);
        else Arrays.fill(left, 0, sz, (byte) 129);
        final int tl = hasAbove ? (hasLeft ? (dst[off - str - 1] & 0xFF) : 129) : 127;

        switch (mode) {
            case DC -> {
                // LIBWEBP CheckMode: DC USES ONLY REAL NEIGHBORS, NOT BORDER VALUES
                int sum = 0, cnt = 0;
                if (hasAbove) {
                    for (int i = 0; i < sz; i++) sum += above[i] & 0xFF;
                    cnt += sz;
                }
                if (hasLeft) {
                    for (int i = 0; i < sz; i++) sum += left[i] & 0xFF;
                    cnt += sz;
                }
                fill(dst, off, str, sz, (byte) (cnt > 0 ? (sum + cnt / 2) / cnt : 128));
            }
            case V -> {
                for (int y = 0; y < sz; y++) System.arraycopy(above, 0, dst, off + y * str, sz);
            }
            case H -> {
                for (int y = 0; y < sz; y++) Arrays.fill(dst, off + y * str, off + y * str + sz, left[y]);
            }
            case TM -> {
                for (int y = 0; y < sz; y++)
                    for (int x = 0; x < sz; x++)
                        dst[off + y * str + x] = (byte) MathUtil.clip255((left[y] & 0xFF) + (above[x] & 0xFF) - tl);
            }
        }
    }

    // PREDICTS SUBBLOCK (i, j) OF THE I4X4 MACROBLOCK AT yOff FROM ITS 8 ABOVE (WITH ABOVE-RIGHT), 4 LEFT AND TOP-LEFT
    // SAMPLES, USING THE SAME 127/129 BORDERS AT THE FRAME EDGES
    private void predictSubblock(final SubMode mode, final byte[] pln, final int yOff, final int sOff, final int str,
                                 final int mbX, final int mbY, final int mbW, final int i, final int j) {
        final byte[] above = this.above;
        final byte[] left = this.left;
        if (mbY > 0 || j > 0) getAbove8Sub(pln, sOff, str, i == 3 && mbX == mbW - 1, mbY, i, yOff, above);
        else Arrays.fill(above, 0, 8, (byte) 127);
        if (mbX > 0 || i > 0) getLeft(pln, sOff, str, 4, left);
        else Arrays.fill(left, 0, 4, (byte) 129);
        predict4(mode, pln, sOff, str, above, left, subTl(mbX, mbY, i, j, pln, sOff, str));
    }

    // COMPUTE TOP-LEFT PIXEL FOR I4X4 SUBBLOCK, MATCHING LIBWEBP BORDER INIT
    private static int subTl(final int mbX, final int mbY, final int i, final int j, final byte[] pln, final int sOff, final int str) {
        final boolean hasLeft = (mbX > 0 || i > 0);
        final boolean hasAbove = (mbY > 0 || j > 0);
        if (hasLeft && hasAbove) return pln[sOff - str - 1] & 0xFF;
        if (!hasAbove) return 127;  // TOP BORDER (mbY=0, j=0)
        return 129;                 // LEFT BORDER (mbX=0, i=0)
    }

    // THE 4 SAMPLES ABOVE A SUBBLOCK AND THE 4 ABOVE-RIGHT. THE RIGHT COLUMN OF SUBBLOCKS TAKES ITS ABOVE-RIGHT FROM THE
    // MACROBLOCK ROW ABOVE (127 ON THE FIRST ROW, PIXEL 15 REPEATED ON THE LAST COLUMN)
    private static void getAbove8Sub(final byte[] pln, final int off, final int str, final boolean rightEdgeMB, final int mbY, final int sbCol, final int yOff, final byte[] out) {
        System.arraycopy(pln, off - str, out, 0, 4);

        if (sbCol == 3) {
            if (mbY == 0) {
                out[4] = out[5] = out[6] = out[7] = 127;
            } else if (!rightEdgeMB) {
                System.arraycopy(pln, yOff - str + 16, out, 4, 4);
            } else {
                final byte val = pln[yOff - str + 15];
                out[4] = out[5] = out[6] = out[7] = val;
            }
        } else {
            System.arraycopy(pln, off - str + 4, out, 4, 4);
        }
    }

    private static void getLeft(final byte[] pln, final int off, final int str, final int sz, final byte[] out) {
        for (int i = 0; i < sz; i++) out[i] = pln[off + i * str - 1];
    }

    private static void predict4(final SubMode mode, final byte[] dst, final int off, final int str, final byte[] above, final byte[] left, final int tl) {
        switch (mode) {
            case B_DC -> predDC4(dst, off, str, above, left);
            case B_TM -> predTM4(dst, off, str, above, left, tl);
            case B_VE -> predVE4(dst, off, str, above, tl);
            case B_HE -> predHE4(dst, off, str, left, tl);
            case B_LD -> predLD4(dst, off, str, above);
            case B_RD -> predRD4(dst, off, str, above, left, tl);
            case B_VR -> predVR4(dst, off, str, above, left, tl);
            case B_VL -> predVL4(dst, off, str, above);
            case B_HD -> predHD4(dst, off, str, above, left, tl);
            case B_HU -> predHU4(dst, off, str, left);
        }
    }

    private static void predDC4(final byte[] dst, final int off, final int str, final byte[] above, final byte[] left) {
        int sum = 4;
        for (int i = 0; i < 4; i++) sum += (above[i] & 0xFF) + (left[i] & 0xFF);
        fill(dst, off, str, 4, (byte) (sum >> 3));
    }

    private static void predTM4(final byte[] dst, final int off, final int str, final byte[] above, final byte[] left, final int tl) {
        for (int y = 0; y < 4; y++)
            for (int x = 0; x < 4; x++)
                dst[off + y * str + x] = (byte) MathUtil.clip255((above[x] & 0xFF) + (left[y] & 0xFF) - tl);
    }

    private static void predVE4(final byte[] dst, final int off, final int str, final byte[] above, final int tl) {
        final byte s0 = (byte) avg3(tl, above[0] & 0xFF, above[1] & 0xFF);
        final byte s1 = (byte) avg3(above[0] & 0xFF, above[1] & 0xFF, above[2] & 0xFF);
        final byte s2 = (byte) avg3(above[1] & 0xFF, above[2] & 0xFF, above[3] & 0xFF);
        final byte s3 = (byte) avg3(above[2] & 0xFF, above[3] & 0xFF, above[4] & 0xFF);
        for (int y = 0; y < 4; y++) {
            final int row = off + y * str;
            dst[row] = s0;
            dst[row + 1] = s1;
            dst[row + 2] = s2;
            dst[row + 3] = s3;
        }
    }

    private static void predHE4(final byte[] dst, final int off, final int str, final byte[] left, final int tl) {
        final byte s0 = (byte) avg3(tl, left[0] & 0xFF, left[1] & 0xFF);
        final byte s1 = (byte) avg3(left[0] & 0xFF, left[1] & 0xFF, left[2] & 0xFF);
        final byte s2 = (byte) avg3(left[1] & 0xFF, left[2] & 0xFF, left[3] & 0xFF);
        final byte s3 = (byte) avg3(left[2] & 0xFF, left[3] & 0xFF, left[3] & 0xFF);
        Arrays.fill(dst, off, off + 4, s0);
        Arrays.fill(dst, off + str, off + str + 4, s1);
        Arrays.fill(dst, off + 2 * str, off + 2 * str + 4, s2);
        Arrays.fill(dst, off + 3 * str, off + 3 * str + 4, s3);
    }

    // THE DIAGONAL READS UP TO THREE SAMPLES PAST THE CORNER, CLAMPED TO THE LAST OF THE 8 ABOVE SAMPLES
    private static void predLD4(final byte[] dst, final int off, final int str, final byte[] above) {
        for (int y = 0; y < 4; y++)
            for (int x = 0; x < 4; x++) {
                final int idx = x + y;
                dst[off + y * str + x] = (byte) avg3(above[idx] & 0xFF, above[idx + 1] & 0xFF, above[Math.min(idx + 2, 7)] & 0xFF);
            }
    }

    private static void predRD4(final byte[] dst, final int off, final int str, final byte[] above, final byte[] left, final int tl) {
        final int l0 = left[0] & 0xFF;
        final int l1 = left[1] & 0xFF;
        final int l2 = left[2] & 0xFF;
        final int l3 = left[3] & 0xFF;
        final int a0 = above[0] & 0xFF;
        final int a1 = above[1] & 0xFF;
        final int a2 = above[2] & 0xFF;
        final int a3 = above[3] & 0xFF;
        for (int y = 0; y < 4; y++)
            for (int x = 0; x < 4; x++) {
                final int idx = 3 - y + x;
                dst[off + y * str + x] = (byte) avg3(
                        rdSample(idx, l0, l1, l2, l3, tl, a0, a1, a2, a3),
                        rdSample(idx + 1, l0, l1, l2, l3, tl, a0, a1, a2, a3),
                        rdSample(Math.min(idx + 2, 8), l0, l1, l2, l3, tl, a0, a1, a2, a3)
                );
            }
    }

    private static void predVR4(final byte[] dst, final int off, final int str, final byte[] above, final byte[] left, final int tl) {
        final int l0 = left[0] & 0xFF, l1 = left[1] & 0xFF, l2 = left[2] & 0xFF;
        final int a0 = above[0] & 0xFF, a1 = above[1] & 0xFF, a2 = above[2] & 0xFF, a3 = above[3] & 0xFF;
        dst[off] = (byte) avg2(tl, a0);
        dst[off + 1] = (byte) avg2(a0, a1);
        dst[off + 2] = (byte) avg2(a1, a2);
        dst[off + 3] = (byte) avg2(a2, a3);
        dst[off + str] = (byte) avg3(l0, tl, a0);
        dst[off + str + 1] = (byte) avg3(tl, a0, a1);
        dst[off + str + 2] = (byte) avg3(a0, a1, a2);
        dst[off + str + 3] = (byte) avg3(a1, a2, a3);
        dst[off + 2 * str] = (byte) avg3(l1, l0, tl);
        dst[off + 2 * str + 1] = (byte) avg2(tl, a0);
        dst[off + 2 * str + 2] = (byte) avg2(a0, a1);
        dst[off + 2 * str + 3] = (byte) avg2(a1, a2);
        dst[off + 3 * str] = (byte) avg3(l2, l1, l0);
        dst[off + 3 * str + 1] = (byte) avg3(l0, tl, a0);
        dst[off + 3 * str + 2] = (byte) avg3(tl, a0, a1);
        dst[off + 3 * str + 3] = (byte) avg3(a0, a1, a2);
    }

    private static void predVL4(final byte[] dst, final int off, final int str, final byte[] above) {
        final int a0 = above[0] & 0xFF, a1 = above[1] & 0xFF, a2 = above[2] & 0xFF, a3 = above[3] & 0xFF;
        final int a4 = above[4] & 0xFF, a5 = above[5] & 0xFF, a6 = above[6] & 0xFF, a7 = above[7] & 0xFF;
        dst[off] = (byte) avg2(a0, a1);
        dst[off + 1] = (byte) avg2(a1, a2);
        dst[off + 2] = (byte) avg2(a2, a3);
        dst[off + 3] = (byte) avg2(a3, a4);
        dst[off + str] = (byte) avg3(a0, a1, a2);
        dst[off + str + 1] = (byte) avg3(a1, a2, a3);
        dst[off + str + 2] = (byte) avg3(a2, a3, a4);
        dst[off + str + 3] = (byte) avg3(a3, a4, a5);
        dst[off + 2 * str] = (byte) avg2(a1, a2);
        dst[off + 2 * str + 1] = (byte) avg2(a2, a3);
        dst[off + 2 * str + 2] = (byte) avg2(a3, a4);
        dst[off + 2 * str + 3] = (byte) avg3(a4, a5, a6);
        dst[off + 3 * str] = (byte) avg3(a1, a2, a3);
        dst[off + 3 * str + 1] = (byte) avg3(a2, a3, a4);
        dst[off + 3 * str + 2] = (byte) avg3(a3, a4, a5);
        dst[off + 3 * str + 3] = (byte) avg3(a5, a6, a7);
    }

    private static void predHD4(final byte[] dst, final int off, final int str, final byte[] above, final byte[] left, final int tl) {
        final int l0 = left[0] & 0xFF, l1 = left[1] & 0xFF, l2 = left[2] & 0xFF, l3 = left[3] & 0xFF;
        final int a0 = above[0] & 0xFF, a1 = above[1] & 0xFF, a2 = above[2] & 0xFF;
        dst[off] = (byte) avg2(tl, l0);
        dst[off + 1] = (byte) avg3(a0, tl, l0);
        dst[off + 2] = (byte) avg3(tl, a0, a1);
        dst[off + 3] = (byte) avg3(a0, a1, a2);
        dst[off + str] = (byte) avg2(l0, l1);
        dst[off + str + 1] = (byte) avg3(tl, l0, l1);
        dst[off + str + 2] = (byte) avg2(tl, l0);
        dst[off + str + 3] = (byte) avg3(a0, tl, l0);
        dst[off + 2 * str] = (byte) avg2(l1, l2);
        dst[off + 2 * str + 1] = (byte) avg3(l0, l1, l2);
        dst[off + 2 * str + 2] = (byte) avg2(l0, l1);
        dst[off + 2 * str + 3] = (byte) avg3(tl, l0, l1);
        dst[off + 3 * str] = (byte) avg2(l2, l3);
        dst[off + 3 * str + 1] = (byte) avg3(l1, l2, l3);
        dst[off + 3 * str + 2] = (byte) avg2(l1, l2);
        dst[off + 3 * str + 3] = (byte) avg3(l0, l1, l2);
    }

    private static void predHU4(final byte[] dst, final int off, final int str, final byte[] left) {
        final int l0 = left[0] & 0xFF, l1 = left[1] & 0xFF, l2 = left[2] & 0xFF, l3 = left[3] & 0xFF;
        dst[off] = (byte) avg2(l0, l1);
        dst[off + 1] = (byte) avg3(l0, l1, l2);
        dst[off + 2] = (byte) avg2(l1, l2);
        dst[off + 3] = (byte) avg3(l1, l2, l3);
        dst[off + str] = (byte) avg2(l1, l2);
        dst[off + str + 1] = (byte) avg3(l1, l2, l3);
        dst[off + str + 2] = (byte) avg2(l2, l3);
        dst[off + str + 3] = (byte) avg3(l2, l3, l3);
        dst[off + 2 * str] = (byte) avg2(l2, l3);
        dst[off + 2 * str + 1] = (byte) avg3(l2, l3, l3);
        dst[off + 2 * str + 2] = (byte) l3;
        dst[off + 2 * str + 3] = (byte) l3;
        dst[off + 3 * str] = (byte) l3;
        dst[off + 3 * str + 1] = (byte) l3;
        dst[off + 3 * str + 2] = (byte) l3;
        dst[off + 3 * str + 3] = (byte) l3;
    }

    // RFC6386 SECTION 15: FILTERS ONE MACROBLOCK ROW IN RASTER ORDER. EACH MACROBLOCK RUNS ITS LEFT EDGE, INNER VERTICAL
    // EDGES, TOP EDGE AND INNER HORIZONTAL EDGES IN THAT ORDER. LUMA AND CHROMA ARE INDEPENDENT PLANES
    private void filterRow(final State st, final int mbY, final int mbW, final int yStr, final int uvStr) {
        final byte[] yPln = this.yPln;
        final byte[] uPln = this.uPln;
        final byte[] vPln = this.vPln;
        final int row = (mbY & 1) * mbW;
        for (int mbX = 0; mbX < mbW; mbX++) {
            final int info = this.mbFilter[row + mbX];
            final boolean isI4x4 = (info & 2) != 0;
            final boolean inner = (info & 1) != 0;

            // PER-SEGMENT FILTER LEVEL (MATCHING LIBWEBP PrecomputeFilterStrengths)
            int level;
            if (st.segEnabled) {
                level = st.segLoop[info >> 2];
                if (!st.segAbsMode) level += st.loopLvl;
            } else {
                level = st.loopLvl;
            }
            if (st.useLfDelta) {
                level += st.refLfDelta[0]; // refLfDelta[0] FOR INTRA FRAME
                if (isI4x4) level += st.modeLfDelta[0];
            }
            level = MathUtil.clamp(level, 0, 63);
            if (level == 0) continue;

            int iLim = level;
            final int shrp = st.sharpLvl;
            if (shrp > 0) {
                iLim >>= (shrp > 4) ? 2 : 1;
                if (iLim > 9 - shrp) iLim = 9 - shrp;
            }
            if (iLim < 1) iLim = 1;

            final int limit = 2 * level + iLim;
            final int mbLim = limit + 4;
            // KEY FRAME HIGH EDGE VARIANCE THRESHOLD
            final int hevThr = (level >= 40) ? 2 : (level >= 15) ? 1 : 0;

            final int yOff = mbY * 16 * yStr + mbX * 16;
            final int uvOff = mbY * 8 * uvStr + mbX * 8;

            // A VERTICAL EDGE STEPS 1 ACROSS AND THE STRIDE ALONG, A HORIZONTAL EDGE THE OTHER WAY ROUND
            if (st.filterSimple) {
                if (mbX > 0) filterSimple(yPln, yOff, 1, yStr, mbLim);
                if (inner) for (int k = 4; k < 16; k += 4) filterSimple(yPln, yOff + k, 1, yStr, limit);
                if (mbY > 0) filterSimple(yPln, yOff, yStr, 1, mbLim);
                if (inner) for (int k = 4; k < 16; k += 4) filterSimple(yPln, yOff + k * yStr, yStr, 1, limit);
            } else {
                if (mbX > 0) filterEdge(yPln, yOff, 1, yStr, 16, iLim, mbLim, hevThr);
                if (inner) for (int k = 4; k < 16; k += 4) filterInner(yPln, yOff + k, 1, yStr, 16, iLim, limit, hevThr);
                if (mbY > 0) filterEdge(yPln, yOff, yStr, 1, 16, iLim, mbLim, hevThr);
                if (inner) for (int k = 4; k < 16; k += 4) filterInner(yPln, yOff + k * yStr, yStr, 1, 16, iLim, limit, hevThr);

                if (mbX > 0) {
                    filterEdge(uPln, uvOff, 1, uvStr, 8, iLim, mbLim, hevThr);
                    filterEdge(vPln, uvOff, 1, uvStr, 8, iLim, mbLim, hevThr);
                }
                if (inner) {
                    filterInner(uPln, uvOff + 4, 1, uvStr, 8, iLim, limit, hevThr);
                    filterInner(vPln, uvOff + 4, 1, uvStr, 8, iLim, limit, hevThr);
                }
                if (mbY > 0) {
                    filterEdge(uPln, uvOff, uvStr, 1, 8, iLim, mbLim, hevThr);
                    filterEdge(vPln, uvOff, uvStr, 1, 8, iLim, mbLim, hevThr);
                }
                if (inner) {
                    filterInner(uPln, uvOff + 4 * uvStr, uvStr, 1, 8, iLim, limit, hevThr);
                    filterInner(vPln, uvOff + 4 * uvStr, uvStr, 1, 8, iLim, limit, hevThr);
                }
            }
        }
    }

    // RFC6386 SECTION 15.2: SIMPLE FILTER OF THE 16 LUMA PIXELS ALONG AN EDGE, WHERE step CROSSES THE EDGE AND along WALKS IT
    private static void filterSimple(final byte[] p, final int off, final int step, final int along, final int lim) {
        for (int i = 0, idx = off; i < 16; i++, idx += along) {
            final int p1 = p[idx - 2 * step] & 0xFF, p0 = p[idx - step] & 0xFF;
            final int q0 = p[idx] & 0xFF, q1 = p[idx + step] & 0xFF;
            if (Math.abs(p0 - q0) * 2 + Math.abs(p1 - q1) / 2 <= lim) commonAdjust(p, idx, step, p1, p0, q0, q1, true);
        }
    }

    // RFC6386 SECTION 15.3: NORMAL FILTER ACROSS A SUBBLOCK EDGE INSIDE A MACROBLOCK
    private static void filterInner(final byte[] p, final int off, final int step, final int along, final int len,
                                    final int iLim, final int eLim, final int hevThr) {
        for (int i = 0, idx = off; i < len; i++, idx += along) {
            final int p3 = p[idx - 4 * step] & 0xFF, p2 = p[idx - 3 * step] & 0xFF, p1 = p[idx - 2 * step] & 0xFF, p0 = p[idx - step] & 0xFF;
            final int q0 = p[idx] & 0xFF, q1 = p[idx + step] & 0xFF, q2 = p[idx + 2 * step] & 0xFF, q3 = p[idx + 3 * step] & 0xFF;
            if (!filterYes(iLim, eLim, p3, p2, p1, p0, q0, q1, q2, q3)) continue;
            final boolean hv = hev(hevThr, p1, p0, q0, q1);
            final int a = (commonAdjust(p, idx, step, p1, p0, q0, q1, hv) + 1) >> 1;
            if (!hv) {
                p[idx - 2 * step] = (byte) MathUtil.clip255(p1 + a);
                p[idx + step] = (byte) MathUtil.clip255(q1 - a);
            }
        }
    }

    // RFC6386 SECTION 15.3: NORMAL FILTER ACROSS A MACROBLOCK EDGE, SIX TAPS UNLESS THE EDGE VARIANCE IS HIGH
    private static void filterEdge(final byte[] p, final int off, final int step, final int along, final int len,
                                   final int iLim, final int eLim, final int hevThr) {
        for (int i = 0, idx = off; i < len; i++, idx += along) {
            final int p3 = p[idx - 4 * step] & 0xFF, p2 = p[idx - 3 * step] & 0xFF, p1 = p[idx - 2 * step] & 0xFF, p0 = p[idx - step] & 0xFF;
            final int q0 = p[idx] & 0xFF, q1 = p[idx + step] & 0xFF, q2 = p[idx + 2 * step] & 0xFF, q3 = p[idx + 3 * step] & 0xFF;
            if (!filterYes(iLim, eLim, p3, p2, p1, p0, q0, q1, q2, q3)) continue;
            if (hev(hevThr, p1, p0, q0, q1)) {
                commonAdjust(p, idx, step, p1, p0, q0, q1, true);
                continue;
            }
            // w IS ABOUT TWICE THE EDGE STEP, AND THE THREE PIXEL PAIRS MOVE BY ABOUT 3/7, 2/7 AND 1/7 OF IT
            final int w = clampS8(clampS8(p1 - q1) + 3 * (q0 - p0));
            final int a0 = (27 * w + 63) >> 7;
            final int a1 = (18 * w + 63) >> 7;
            final int a2 = (9 * w + 63) >> 7;
            p[idx - 3 * step] = (byte) MathUtil.clip255(p2 + a2);
            p[idx - 2 * step] = (byte) MathUtil.clip255(p1 + a1);
            p[idx - step] = (byte) MathUtil.clip255(p0 + a0);
            p[idx] = (byte) MathUtil.clip255(q0 - a0);
            p[idx + step] = (byte) MathUtil.clip255(q1 - a1);
            p[idx + 2 * step] = (byte) MathUtil.clip255(q2 - a2);
        }
    }

    // RFC6386 common_adjust: MOVES p0 AND q0 TOWARDS EACH OTHER (USING THE OUTER TAPS p1 - q1 WHEN outer) AND RETURNS THE
    // q0 STEP. THE STEPS ARE CLAMPED TO A SIGNED BYTE BEFORE THE DIVISION BY 8, SO THEY STAY IN [-16, 15] (LIBWEBP VP8ksclip2)
    private static int commonAdjust(final byte[] p, final int idx, final int step, final int p1, final int p0, final int q0, final int q1, final boolean outer) {
        final int a = (outer ? clampS8(p1 - q1) : 0) + 3 * (q0 - p0);
        final int a1 = MathUtil.clamp((a + 4) >> 3, -16, 15);
        final int a2 = MathUtil.clamp((a + 3) >> 3, -16, 15);
        p[idx - step] = (byte) MathUtil.clip255(p0 + a2);
        p[idx] = (byte) MathUtil.clip255(q0 - a1);
        return a1;
    }

    private static boolean filterYes(final int iLim, final int eLim, final int p3, final int p2, final int p1, final int p0, final int q0, final int q1, final int q2, final int q3) {
        return (Math.abs(p0 - q0) * 2 + Math.abs(p1 - q1) / 2) <= eLim
                && Math.abs(p3 - p2) <= iLim && Math.abs(p2 - p1) <= iLim && Math.abs(p1 - p0) <= iLim
                && Math.abs(q3 - q2) <= iLim && Math.abs(q2 - q1) <= iLim && Math.abs(q1 - q0) <= iLim;
    }

    private static boolean hev(final int thr, final int p1, final int p0, final int q0, final int q1) {
        return Math.abs(p1 - p0) > thr || Math.abs(q1 - q0) > thr;
    }

    // VP8 IS BT.601 LIMITED RANGE, CONVERTED HERE BECAUSE PICTURE DECODERS HAND OUT BGRA OR GRAY, NEVER PLANAR YUV, SO
    // EVERY ENGINE SHOWS THE SAME COLORS. CHROMA IS POINT-SAMPLED: ONE U/V PAIR AND ITS TERMS SERVE TWO PIXELS OF A ROW.
    // EACH TERM CARRIES CLIP_OFFSET << 8, SO (LUMA + TERM) >> 8 LANDS STRAIGHT ON ITS CLIP ENTRY
    private void convert(final int[] out, final int w, final int y0, final int y1, final int yStr, final int uvStr) {
        final byte[] yPln = this.yPln;
        final byte[] uPln = this.uPln;
        final byte[] vPln = this.vPln;
        final int even = w & ~1;
        final int bias = 128 + (CLIP_OFFSET << 8);
        for (int py = y0; py < y1; py++) {
            final int yRow = py * yStr;
            final int uvRow = (py >> 1) * uvStr;
            final int dst = py * w;
            for (int px = 0, c = uvRow; px < even; px += 2, c++) {
                final int d = (uPln[c] & 0xFF) - 128;
                final int e = (vPln[c] & 0xFF) - 128;
                final int rTerm = 409 * e + bias;
                final int gTerm = bias - 100 * d - 208 * e;
                final int bTerm = 516 * d + bias;
                out[dst + px] = argb(yPln[yRow + px], rTerm, gTerm, bTerm);
                out[dst + px + 1] = argb(yPln[yRow + px + 1], rTerm, gTerm, bTerm);
            }
            // AN ODD WIDTH LEAVES THE LAST PIXEL ALONE WITH ITS CHROMA PAIR
            if (even < w) {
                final int d = (uPln[uvRow + (even >> 1)] & 0xFF) - 128;
                final int e = (vPln[uvRow + (even >> 1)] & 0xFF) - 128;
                out[dst + even] = argb(yPln[yRow + even], 409 * e + bias, bias - 100 * d - 208 * e, 516 * d + bias);
            }
        }
    }

    // UTILITY
    // LAYS A [TYPE][BAND][CONTEXT][NODE] PROBABILITY TABLE OUT FLAT, IN ITS NESTED ORDER
    private static int[] flatten(final int[][][][] table) {
        final int[] flat = new int[4 * TYPE_PROBS];
        int k = 0;
        for (final int[][][] type: table)
            for (final int[][] band: type)
                for (final int[] ctx: band)
                    for (final int prob: ctx) flat[k++] = prob;
        return flat;
    }

    // ONE OPAQUE PIXEL: (298 * (Y - 16) + CHROMA TERM) >> 8 PER CHANNEL, THE TERMS CARRYING THE + 128 ROUNDING AND THE CLIP OFFSET
    private static int argb(final byte y, final int rTerm, final int gTerm, final int bTerm) {
        final int luma = 298 * ((y & 0xFF) - 16);
        return 0xFF00_0000 | CLIP[(luma + rTerm) >> 8] << 16 | CLIP[(luma + gTerm) >> 8] << 8 | CLIP[(luma + bTerm) >> 8];
    }

    private static int clampS8(final int v) {
        return v < -128 ? -128 : (Math.min(v, 127));
    }

    private static void fill(final byte[] dst, final int off, final int str, final int sz, final byte v) {
        for (int y = 0; y < sz; y++) Arrays.fill(dst, off + y * str, off + y * str + sz, v);
    }

    private static int avg2(final int a, final int b) {
        return (a + b + 1) >> 1;
    }

    private static int avg3(final int a, final int b, final int c) {
        return (a + 2 * b + c + 2) >> 2;
    }

    private static int rdSample(final int idx, final int l0, final int l1, final int l2, final int l3,
                                final int tl, final int a0, final int a1, final int a2, final int a3) {
        return switch (idx) {
            case 0 -> l3;
            case 1 -> l2;
            case 2 -> l1;
            case 3 -> l0;
            case 4 -> tl;
            case 5 -> a0;
            case 6 -> a1;
            case 7 -> a2;
            default -> a3;
        };
    }

    // NESTED TYPES
    // RFC6386 SECTION 12.1: 16X16 LUMA AND 8X8 CHROMA PREDICTION MODES
    enum MBMode {
        DC, V, H, TM;

        static final MBMode[] VALUES = values();
    }

    // RFC6386 SECTION 12.3: 4X4 SUBBLOCK MODES
    enum SubMode {
        B_DC, B_TM, B_VE, B_HE, B_LD, B_RD, B_VR, B_VL, B_HD, B_HU;

        static SubMode fromMBMode(final MBMode mode) {
            return switch (mode) {
                case DC -> B_DC;
                case V -> B_VE;
                case H -> B_HE;
                case TM -> B_TM;
            };
        }
    }

    // UNCOMPRESSED FRAME TAG AND KEY FRAME HEADER; p0Sz IS CLAMPED IN PLACE WHEN A BROKEN PARTITION 0 IS REPAIRED
    private static final class FrameInfo {
        boolean keyFrame;
        int p0Sz, w, h, hdrSz;
    }

    // COMPRESSED HEADER FIELDS OF ONE FRAME. segQ HOLDS THE Y1 DC/AC, Y2 DC/AC AND UV DC/AC STEPS PER SEGMENT
    private static final class State {
        int[][] segQ = new int[4][6];
        boolean segEnabled, segUpdMap, segAbsMode, useSkip;
        int[] segQuant = new int[4];
        int[] segLoop = new int[4];
        int[] segProbs = {255, 255, 255};
        int skipProb, numParts;
        boolean filterSimple, useLfDelta;
        int loopLvl, sharpLvl;
        int[] refLfDelta = new int[4];
        int[] modeLfDelta = new int[4];
    }
}
