package org.watermedia.api.codecs.readers.webp.lossy;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.Vp8BoolEncoder;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the RFC 6386 VP8 key-frame decoder: the lossy fixtures decode to the planes of FFmpeg's libvpx-exact VP8
 * decoder (pinned by hash), the loop filter clamps its steps and stays off at frame level 0, block contexts follow the
 * token position, a partition 0 too small for its macroblocks is refused before any plane exists, a cut, mis-started or
 * overrun header is refused at its own check, token partitions are sliced, refused and repaired as configured, and one
 * instance decodes frames of any size in turn.
 *
 * <p>Crafted frames are mosaics: every macroblock is I4x4 with its sixteen subblocks B_DC predicted and one DC token
 * that turns the prediction into the subblock's target luma, so every 4x4 subblock is flat and the pixels before and
 * after the loop filter can be worked out by hand. Chroma stays 128, so each luma maps to one gray.
 */
@DisplayName("VP8 lossy decoder")
public class VP8LossyDecoderTest {
    // A REFUSAL BEFORE THE PLANES MAY ALLOCATE HEADER SCRATCH, NEVER A PLANE (THE 8192x8192 PLANES ARE 96 MiB)
    private static final long MAX_REFUSAL_BYTES = 1L << 20;
    // A REUSED INSTANCE ALLOCATES ONLY THE PER-FRAME HEADER OBJECTS AND BOOL DECODERS
    private static final long MAX_REUSE_BYTES = 64L << 10;
    private static final int VP8_FOURCC = 0x20385056; // 'VP8 '
    // SHA-256 OF EACH FIXTURE'S ARGB WRITTEN LITTLE-ENDIAN, WHOSE Y, U AND V PLANES MATCH FFMPEG'S VP8 DECODER BYTE FOR BYTE
    private static final Map<String, String> REFERENCE = new TreeMap<>(Map.of(
            "0.webp", "32dde9dd4dc327d9466d9230a9cbbb26c24f14ad86c22ffd3e77f5a55570bed2",
            "1.webp", "5b743902ee1e359a6068478323ef843b2bd7aa4cc4ab4af569d4ea305da25763",
            "2.webp", "cc0a58679036643796245abc4e38ad27f515673acd4e811d4a9ee0872214f55a",
            "3.webp", "b301ba1c3d03a6cb633d963abce172ac3388e23a1d6fb0adeda9d20ea1199446",
            "4.webp", "ace28b6063dbf0e1f15532a9e1d44caace1903e69bdadb7d7770e1e3dcb0e585",
            "5.webp", "237f14a4cfdc7f887c9b9cc8dffa23f2b5d3d46bff0e6cb7f644f2b03c9f9ad2",
            "6.webp", "9246282efe2580200247e52ce2e95a3b491bf17e17b108c48e93facb9a9af79f",
            "7.webp", "57c378a2193b829e2d52235ddf1c0d637d6458a6c3ff464b87c326fc52085de5"));

    // UTILITY
    // THE 'VP8 ' CHUNK BODY OF A SIMPLE OR EXTENDED WEBP FILE
    private static byte[] vp8(final byte[] webp) {
        final ByteBuffer in = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        int at = 12;
        while (in.getInt(at) != VP8_FOURCC) at += 8 + ((in.getInt(at + 4) + 1) & ~1);
        return Arrays.copyOfRange(webp, at + 8, at + 8 + in.getInt(at + 4));
    }

    private static byte[] fixture(final String name) {
        return vp8(Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve(name)));
    }

    private static int width(final byte[] frame) { return ((frame[6] & 0xFF) | (frame[7] & 0xFF) << 8) & 0x3FFF; }
    private static int height(final byte[] frame) { return ((frame[8] & 0xFF) | (frame[9] & 0xFF) << 8) & 0x3FFF; }

    private static int[] decode(final byte[] frame) throws CodecException {
        return new VP8LossyDecoder().decode(ByteBuffer.wrap(frame), width(frame), height(frame), new boolean[1], null);
    }

    // DECODES WITH codecs.vp8.brokenTokens SET AS GIVEN, RESTORING THE SETTING AFTERWARDS
    private static int[] decode(final byte[] frame, final boolean repair, final boolean[] warned) throws CodecException {
        final boolean saved = WaterMediaConfig.codecs.vp8.brokenTokens;
        WaterMediaConfig.codecs.vp8.brokenTokens = repair;
        try {
            return new VP8LossyDecoder().decode(ByteBuffer.wrap(frame), width(frame), height(frame), warned, null);
        } finally {
            WaterMediaConfig.codecs.vp8.brokenTokens = saved;
        }
    }

    private static String sha256(final int[] argb) throws NoSuchAlgorithmException {
        final ByteBuffer bytes = ByteBuffer.allocate(argb.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asIntBuffer().put(argb);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.array()));
    }

    // THE OPAQUE GRAY OF A LUMA WITH NEUTRAL CHROMA (BT.601 LIMITED RANGE)
    private static int gray(final int luma) {
        final int v = Math.max(0, Math.min(255, (298 * (luma - 16) + 128) >> 8));
        return 0xFF00_0000 | v << 16 | v << 8 | v;
    }

    // THE UNFILTERED PICTURE OF A MOSAIC: EVERY 4X4 SUBBLOCK AT ITS TARGET LUMA
    private static int[] picture(final int[][] targets) {
        final int w = targets[0].length * 4, h = targets.length * 4;
        final int[] argb = new int[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) argb[y * w + x] = gray(targets[y / 4][x / 4]);
        return argb;
    }

    // A MOSAIC WHOSE TARGETS ARE THE B_DC PREDICTIONS THEMSELVES, SO EVERY BLOCK CODES AN EMPTY RESIDUAL
    private static int[][] predicted(final int rows, final int cols) {
        final int[][] targets = new int[rows][cols];
        for (int r = 0; r < rows; r++)
            for (int c = 0; c < cols; c++)
                targets[r][c] = (4 * (r > 0 ? targets[r - 1][c] : 127) + 4 * (c > 0 ? targets[r][c - 1] : 129) + 4) >> 3;
        return targets;
    }

    // A MOSAIC OF COLUMN BANDS (OR ROW BANDS WHEN rowsBand) OF low THEN high LUMA, SPLIT AT SUBBLOCK split
    private static int[][] bands(final int rows, final int cols, final int split, final boolean rowsBand, final int low, final int high) {
        final int[][] targets = new int[rows][cols];
        for (int r = 0; r < rows; r++)
            for (int c = 0; c < cols; c++) targets[r][c] = (rowsBand ? r : c) < split ? low : high;
        return targets;
    }

    // A KEY FRAME OF B_DC MOSAIC MACROBLOCKS AT QUANTIZER INDEX 0 WITH DEFAULT PROBABILITIES. targets[row][col] IS THE
    // LUMA OF EACH 4X4 SUBBLOCK (WHOLE MACROBLOCKS) AND zeroRuns MARKS EMPTY RESIDUALS CODED AS SIXTEEN ZERO TOKENS
    private static byte[] mosaic(final int[][] targets, final Header header, final boolean[][] zeroRuns) {
        final int rows = targets.length, cols = targets[0].length;
        final Vp8BoolEncoder p0 = new Vp8BoolEncoder();
        final Vp8BoolEncoder[] parts = new Vp8BoolEncoder[1 << header.partitionsLog2()];
        for (int i = 0; i < parts.length; i++) parts[i] = new Vp8BoolEncoder();

        // RFC6386 SECTIONS 9.2-9.11: COLOR SPACE AND CLAMPING, SEGMENTATION, FILTER, PARTITIONS, QUANTIZERS, PROBABILITIES
        p0.flag(false).flag(false).flag(header.segmentLevel() >= 0);
        if (header.segmentLevel() >= 0) {
            // EVERY MACROBLOCK STAYS SEGMENT 0 (NO MAP), WHOSE ABSOLUTE LOOP LEVEL IS THE ONLY SEGMENT DATA
            p0.flag(false).flag(true).flag(true);
            for (int i = 0; i < 4; i++) p0.flag(false);
            p0.flag(true).signed(6, header.segmentLevel());
            for (int i = 1; i < 4; i++) p0.flag(false);
        }
        p0.flag(header.simple()).literal(6, header.level()).literal(3, 0).flag(false);
        p0.literal(2, header.partitionsLog2()).literal(7, 0);
        for (int i = 0; i < 6; i++) p0.flag(false);
        for (final int[][][] type: VP8Tables.COEFF_UPDATE_PROBS)
            for (final int[][] band: type)
                for (final int[] ctx: band)
                    for (final int prob: ctx) p0.bool(prob, false);
        p0.flag(false);

        // MACROBLOCKS: I4X4 WITH SIXTEEN B_DC SUBBLOCKS AND DC CHROMA. THE TOKENS OF MACROBLOCK ROW y GO TO PARTITION y % COUNT
        final int[][] nz = new int[rows][cols];
        for (int mbY = 0; mbY < rows / 4; mbY++)
            for (int mbX = 0; mbX < cols / 4; mbX++) {
                p0.bool(145, false);
                for (int k = 0; k < 16; k++) p0.bool(VP8Tables.KF_BMODE_PROB[0][0][0], false);
                p0.bool(142, false);
                final Vp8BoolEncoder tokens = parts[mbY % parts.length];
                for (int j = 0; j < 4; j++)
                    for (int i = 0; i < 4; i++) {
                        final int r = mbY * 4 + j, c = mbX * 4 + i;
                        final int above = r > 0 ? targets[r - 1][c] : 127;
                        final int left = c > 0 ? targets[r][c - 1] : 129;
                        final int ctx = (r > 0 ? nz[r - 1][c] : 0) + (c > 0 ? nz[r][c - 1] : 0);
                        nz[r][c] = dcBlock(tokens, ctx, targets[r][c] - ((4 * above + 4 * left + 4) >> 3), zeroRuns != null && zeroRuns[r][c]);
                    }
                // EIGHT EMPTY CHROMA BLOCKS: END OF BLOCK IN CONTEXT 0
                for (int k = 0; k < 8; k++) tokens.bool(VP8Tables.DEFAULT_COEFF_PROBS[2][0][0][0], false);
            }

        // FRAME TAG (KEY FRAME, VERSION 0, SHOWN, PARTITION 0 SIZE), START CODE, 14-BIT SIZES, PARTITIONS AND SIZE TABLE
        final byte[] first = p0.finish();
        final ImageBytes out = new ImageBytes().le24(0x10 | first.length << 5).raw(0x9D, 0x01, 0x2A).le16(cols * 4).le16(rows * 4).raw(first);
        final List<byte[]> bodies = new ArrayList<>();
        for (final Vp8BoolEncoder part: parts) bodies.add(part.finish());
        for (int i = 0; i < bodies.size() - 1; i++) out.le24(bodies.get(i).length);
        for (final byte[] body: bodies) out.raw(body);
        return out.bytes();
    }

    // ONE I4X4 LUMA BLOCK CARRYING ONLY A DC OF dc LEVELS: TOKEN 2 * dc AT DC STEP 4 ADDS (8 * dc + 4) >> 3 = dc TO EVERY
    // PIXEL. RETURNS THE CONTEXT FLAG OF THE BLOCK: WHETHER ITS TOKENS RAN PAST POSITION 0
    private static int dcBlock(final Vp8BoolEncoder e, final int ctx, final int dc, final boolean zeroRun) {
        final int[][][] probs = VP8Tables.DEFAULT_COEFF_PROBS[3];
        if (dc == 0 && !zeroRun) {
            e.bool(probs[0][ctx][0], false);
            return 0;
        }
        e.bool(probs[0][ctx][0], true);
        if (dc == 0) {
            // AFTER A ZERO TOKEN ONLY THE ZERO/NON-ZERO NODE IS CODED, IN CONTEXT 0, UP TO THE LAST POSITION
            e.bool(probs[0][ctx][1], false);
            for (int n = 1; n < 16; n++) e.bool(probs[VP8Tables.COEFF_BANDS[n]][0][1], false);
            return 1;
        }
        final int[] p = probs[0][ctx];
        e.bool(p[1], true);
        magnitude(e, p, 2 * Math.abs(dc));
        e.flag(dc < 0);
        // END OF BLOCK AT POSITION 1, IN CONTEXT 2 AFTER A TOKEN ABOVE ONE
        e.bool(probs[VP8Tables.COEFF_BANDS[1]][2][0], false);
        return 1;
    }

    // RFC6386 SECTION 13.2: THE TOKEN TREE BELOW THE NON-ZERO NODE FOR A VALUE OF 2 OR MORE, THEN ITS EXTRA BITS
    private static void magnitude(final Vp8BoolEncoder e, final int[] p, final int v) {
        e.bool(p[2], true);
        if (v <= 4) {
            e.bool(p[3], false).bool(p[4], v != 2);
            if (v != 2) e.bool(p[5], v == 4);
            return;
        }
        e.bool(p[3], true);
        if (v <= 10) {
            e.bool(p[6], false).bool(p[7], v > 6);
            extra(e, v > 6 ? VP8Tables.PCAT2 : VP8Tables.PCAT1, v - (v > 6 ? 7 : 5));
            return;
        }
        final int cat = v < 19 ? 2 : v < 35 ? 3 : v < 67 ? 4 : 5;
        e.bool(p[6], true).bool(p[8], cat >= 4).bool(p[cat >= 4 ? 10 : 9], (cat & 1) != 0);
        extra(e, VP8Tables.CATEGORY_PROBS[cat], v - VP8Tables.CATEGORY_BASE[cat]);
    }

    private static void extra(final Vp8BoolEncoder e, final int[] probs, final int x) {
        for (int i = 0; i < probs.length; i++) e.bool(probs[i], ((x >> (probs.length - 1 - i)) & 1) != 0);
    }

    // OFFSET OF THE PARTITION SIZE TABLE: PAST THE 10-BYTE KEY FRAME HEADER AND PARTITION 0
    private static int sizeTable(final byte[] frame) {
        return 10 + (((frame[0] & 0xFF) >> 5) | (frame[1] & 0xFF) << 3 | (frame[2] & 0xFF) << 11);
    }

    private static void putLe24(final byte[] frame, final int at, final int value) {
        frame[at] = (byte) value;
        frame[at + 1] = (byte) (value >> 8);
        frame[at + 2] = (byte) (value >> 16);
    }

    // NESTED TYPES
    // FRAME SETTINGS OF A MOSAIC, WHERE segmentLevel BELOW 0 LEAVES SEGMENTATION OFF
    private record Header(boolean simple, int level, int segmentLevel, int partitionsLog2) {
        static Header unfiltered() { return new Header(false, 0, -1, 0); }
    }

    @Nested
    @DisplayName("Reference output")
    class Reference {

        @TestFactory
        @DisplayName("Every lossy fixture decodes to the pixels of its FFmpeg-exact planes")
        Iterable<DynamicTest> fixtures() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Map.Entry<String, String> entry: REFERENCE.entrySet())
                tests.add(dynamicTest("VP8 reference [" + entry.getKey() + "]", () ->
                        assertEquals(entry.getValue(), sha256(decode(fixture(entry.getKey()))), entry.getKey() + " decodes to other pixels")));
            return tests;
        }

        @Test
        @DisplayName("A mosaic without loop filter decodes to its targets exactly")
        void mosaicRoundTrip() throws CodecException {
            final int[][] targets = { {10, 240, 128, 17, 200, 5, 90, 160}, {255, 0, 64, 192, 33, 99, 180, 1},
                    {128, 128, 30, 220, 75, 150, 225, 50}, {16, 235, 100, 172, 0, 255, 60, 190} };
            assertArrayEquals(picture(targets), decode(mosaic(targets, Header.unfiltered(), null)));
        }
    }

    @Nested
    @DisplayName("Loop filter")
    class LoopFilter {

        @Test
        @DisplayName("The simple filter moves a 72-level macroblock edge by 15 per side, the RFC 6386 clamp")
        void simpleEdgeClamp() throws CodecException {
            // LEFT MACROBLOCK 100, RIGHT 172: common_adjust CLAMPS a = -72 + 216 TO 127, SO BOTH STEPS ARE 127 >> 3 = 15
            final int[] vertical = picture(bands(4, 8, 4, false, 100, 172));
            for (int y = 0; y < 16; y++) {
                vertical[y * 32 + 15] = gray(115);
                vertical[y * 32 + 16] = gray(157);
            }
            assertArrayEquals(vertical, decode(mosaic(bands(4, 8, 4, false, 100, 172), new Header(true, 63, -1, 0), null)), "vertical edge");

            final int[] horizontal = picture(bands(8, 4, 4, true, 100, 172));
            for (int x = 0; x < 16; x++) {
                horizontal[15 * 16 + x] = gray(115);
                horizontal[16 * 16 + x] = gray(157);
            }
            assertArrayEquals(horizontal, decode(mosaic(bands(8, 4, 4, true, 100, 172), new Header(true, 63, -1, 0), null)), "horizontal edge");
        }

        @Test
        @DisplayName("The normal filter moves a flat 72-level subblock edge by 15 and its outer pixels by 8, the RFC 6386 clamp")
        void innerEdgeClamp() throws CodecException {
            // SUBBLOCK EDGE AT 8 INSIDE ONE MACROBLOCK: p1, p0, q0, q1 = 108, 115, 157, 164 (UNCLAMPED: 114, 127, 145, 158)
            final int[] ramp = {108, 115, 157, 164};
            final int[] vertical = picture(bands(4, 4, 2, false, 100, 172));
            final int[] horizontal = picture(bands(4, 4, 2, true, 100, 172));
            for (int k = 0; k < 16; k++)
                for (int d = 0; d < 4; d++) {
                    vertical[k * 16 + 6 + d] = gray(ramp[d]);
                    horizontal[(6 + d) * 16 + k] = gray(ramp[d]);
                }
            assertArrayEquals(vertical, decode(mosaic(bands(4, 4, 2, false, 100, 172), new Header(false, 63, -1, 0), null)), "vertical edge");
            assertArrayEquals(horizontal, decode(mosaic(bands(4, 4, 2, true, 100, 172), new Header(false, 63, -1, 0), null)), "horizontal edge");
        }

        @Test
        @DisplayName("A frame loop level of 0 disables the filter even when a segment sets its own level")
        void frameLevelZero() throws CodecException {
            final int[][] targets = bands(4, 8, 2, false, 100, 172);
            assertArrayEquals(picture(targets), decode(mosaic(targets, new Header(false, 0, 63, 0), null)), "segment level 63 under frame level 0");
            assertArrayEquals(picture(targets), decode(mosaic(targets, new Header(true, 0, 63, 0), null)), "simple filter, same levels");
            // THE ABSOLUTE SEGMENT LEVEL STILL RULES A FILTERED FRAME: LEVEL 0 FOR SEGMENT 0 LEAVES IT UNTOUCHED
            assertArrayEquals(picture(targets), decode(mosaic(targets, new Header(false, 63, 0, 0), null)), "segment level 0 under frame level 63");
        }
    }

    @Nested
    @DisplayName("Token contexts")
    class Contexts {

        @Test
        @DisplayName("A block of sixteen zero tokens counts as coded for the context of its neighbours")
        void zeroRunContext() throws CodecException {
            // SUBBLOCK (1, 1) PREDICTS ITS OWN TARGET, AND ITS RIGHT AND LOWER NEIGHBOURS CODE TOKENS IN A CONTEXT IT RAISES
            final int[][] targets = bands(4, 4, 2, false, 100, 150);
            final boolean[][] zeroRuns = new boolean[4][4];
            zeroRuns[1][1] = true;
            zeroRuns[2][1] = true;
            assertArrayEquals(picture(targets), decode(mosaic(targets, Header.unfiltered(), zeroRuns)));
        }
    }

    @Nested
    @DisplayName("Token partitions")
    class Partitions {

        @Test
        @DisplayName("Each macroblock row reads the token partition of its index modulo the count")
        void multiplePartitions() throws CodecException {
            final int[][] targets = new int[16][8];
            for (int r = 0; r < 16; r++)
                for (int c = 0; c < 8; c++) targets[r][c] = (r * 37 + c * 91) % 256;
            for (int log2 = 1; log2 <= 3; log2++)
                assertArrayEquals(picture(targets), decode(mosaic(targets, new Header(false, 0, -1, log2), null)), (1 << log2) + " partitions");
        }

        @Test
        @DisplayName("Strict mode refuses a truncated size table, an overlong partition and an empty one")
        void strictRefusals() {
            final byte[] four = mosaic(predicted(16, 4), new Header(false, 0, -1, 2), null);
            final byte[] truncated = Arrays.copyOf(four, sizeTable(four));
            assertEquals("(wm_err:5205) Failed to read the VP8 partition size table due to truncated data: 0 of 9 bytes",
                    assertThrows(CodecException.class, () -> decode(truncated, false, new boolean[1])).getMessage());

            final byte[] two = mosaic(predicted(8, 4), new Header(false, 0, -1, 1), null);
            final byte[] overlong = two.clone();
            putLe24(overlong, sizeTable(two), 0xFF_FFFF);
            assertEquals("(wm_err:5206) Failed to read the VP8 token partition 0 due to broken size: declared 16777215 bytes, only " + (two.length - sizeTable(two) - 3) + " available",
                    assertThrows(CodecException.class, () -> decode(overlong, false, new boolean[1])).getMessage());

            final byte[] empty = two.clone();
            putLe24(empty, sizeTable(two), two.length - sizeTable(two) - 3);
            assertEquals("(wm_err:5207) Failed to read the VP8 token partition 1 due to broken size: only 0 bytes",
                    assertThrows(CodecException.class, () -> decode(empty, false, new boolean[1])).getMessage());
        }

        @Test
        @DisplayName("Repair mode stands in the previous partition, or zeroed data, for an unusable one and warns once")
        void repairs() throws CodecException {
            // EMPTY RESIDUALS CODE THE SAME END-OF-BLOCK STREAM IN EVERY MACROBLOCK, SO A STAND-IN DECODES THE SAME PICTURE
            final int[][] targets = predicted(8, 4);
            final byte[] two = mosaic(targets, new Header(false, 0, -1, 1), null);
            final byte[] empty = two.clone();
            putLe24(empty, sizeTable(two), two.length - sizeTable(two) - 3);
            final boolean[] warned = new boolean[1];
            assertArrayEquals(picture(targets), decode(empty, true, warned), "partition 1 duplicates partition 0");
            assertTrue(warned[0], "the repair is reported");

            final byte[] one = mosaic(predicted(4, 4), Header.unfiltered(), null);
            final byte[] missing = Arrays.copyOf(one, sizeTable(one));
            assertEquals("(wm_err:5207) Failed to read the VP8 token partition 0 due to broken size: only 0 bytes",
                    assertThrows(CodecException.class, () -> decode(missing, false, new boolean[1])).getMessage());
            final boolean[] once = { true };
            assertArrayEquals(picture(predicted(4, 4)), decode(missing, true, once), "zeroed data codes only ends of block");
        }

        @Test
        @DisplayName("A token partition that runs dry fails at the macroblock that ran past it")
        void exhaustedPartition() {
            // PAST ITS 2 BYTES THE PARTITION READS ZEROS, WHICH DECODE AS ENDS OF BLOCK AT ABOUT 6 BITS PER MACROBLOCK: 64
            // MACROBLOCKS OUTRUN THE 16-BYTE FLUSH TOLERANCE, A HANDFUL WOULD NOT
            final int[][] targets = new int[32][32];
            for (int r = 0; r < 32; r++)
                for (int c = 0; c < 32; c++) targets[r][c] = ((r + c) & 1) == 0 ? 20 : 235;
            final byte[] frame = mosaic(targets, Header.unfiltered(), null);
            final byte[] dry = Arrays.copyOf(frame, sizeTable(frame) + 2);
            final String message = assertThrows(CodecException.class, () -> decode(dry)).getMessage();
            assertTrue(message.startsWith("(wm_err:5210) Failed to decode the VP8 frame due to truncated bitstream, bool decoder ran past partition end at macroblock "), message);
        }
    }

    @Nested
    @DisplayName("Partition 0 floor")
    class Floor {

        // A KEY FRAME HEADER OF THE GIVEN SIZE FOLLOWED BY A ZEROED PARTITION 0 OF p0 BYTES AND NOTHING ELSE
        private static byte[] header(final int width, final int height, final int p0) {
            return new ImageBytes().le24(0x10 | p0 << 5).raw(0x9D, 0x01, 0x2A).le16(width).le16(height).fill(0, p0).bytes();
        }

        @Test
        @DisplayName("The 52-byte pentest frame is refused before its 96 MiB of planes exist")
        void pentestFrame() {
            final byte[] frame = vp8(Fixtures.readAll(Fixtures.PENTEST_DIR.resolve("webp/vp8-booldecoder-eof.webp")));
            // A FIRST REFUSAL LOADS AND INITIALIZES THE CLASSES ON THIS THREAD, WHICH IS NOT WHAT THE BOUND MEASURES
            assertThrows(CodecException.class, () -> decode(frame));
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            final CodecException refusal = assertThrows(CodecException.class, () -> decode(frame));
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertEquals("(wm_err:5211) Failed to decode the VP8 frame due to partition 0 too small for its macroblocks: 2 bytes for 512x512 macroblocks", refusal.getMessage());
            assertTrue(allocated < MAX_REFUSAL_BYTES, () -> "refusing a 2-byte partition 0 allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("Partition 0 needs one byte per four macroblocks: one byte less is refused, the floor passes on")
        void floorBoundary() {
            // 1024x1024 IS 4096 MACROBLOCKS: 1023 BYTES ARE REFUSED, 1024 REACH THE MISSING TOKEN PARTITION
            final byte[] below = header(1_024, 1_024, 1_023);
            final byte[] floor = header(1_024, 1_024, 1_024);
            assertThrows(CodecException.class, () -> decode(floor, false, new boolean[1]));
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            assertEquals("(wm_err:5211) Failed to decode the VP8 frame due to partition 0 too small for its macroblocks: 1023 bytes for 64x64 macroblocks",
                    assertThrows(CodecException.class, () -> decode(below)).getMessage());
            assertEquals("(wm_err:5207) Failed to read the VP8 token partition 0 due to broken size: only 0 bytes",
                    assertThrows(CodecException.class, () -> decode(floor, false, new boolean[1])).getMessage());
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertTrue(allocated < MAX_REFUSAL_BYTES, () -> "both refusals allocated " + allocated + " bytes");
        }
    }

    @Nested
    @DisplayName("Header refusals")
    class Refusals {

        @Test
        @DisplayName("A frame shorter than the 10-byte key frame header is refused, the bare header passes on")
        void shortFrame() {
            // A CUT FRAME HAS NO SIZE FIELDS, SO THE CONTAINER SIZE IS PASSED STRAIGHT TO THE DECODER
            final byte[] bare = Floor.header(16, 16, 0);
            for (final int length: new int[] {0, 9})
                assertEquals("(wm_err:5208) Failed to read the VP8 frame header due to small frame",
                        assertThrows(CodecException.class, () -> new VP8LossyDecoder().decode(ByteBuffer.wrap(Arrays.copyOf(bare, length)), 16, 16, new boolean[1], null)).getMessage(), length + " bytes");
            assertEquals("(wm_err:5211) Failed to decode the VP8 frame due to partition 0 too small for its macroblocks: 0 bytes for 1x1 macroblocks",
                    assertThrows(CodecException.class, () -> decode(bare)).getMessage(), "10 bytes");
        }

        @Test
        @DisplayName("A key frame whose start code differs from 9D 01 2A in any of its three bytes is refused")
        void startCode() {
            for (int i = 0; i < 3; i++) {
                final byte[] frame = Floor.header(16, 16, 2);
                frame[3 + i] ^= 1;
                assertEquals("(wm_err:5209) Failed to read the VP8 frame header due to invalid start code",
                        assertThrows(CodecException.class, () -> decode(frame)).getMessage(), "start code byte " + i);
            }
        }

        @Test
        @DisplayName("Strict mode refuses a partition 0 declared past the chunk end, an exact fit passes on")
        void partition0Overrun() {
            final byte[] exact = Floor.header(16, 16, 2);
            final byte[] cut = Arrays.copyOf(exact, exact.length - 1);
            assertEquals("(wm_err:5203) Failed to decode the VP8 frame due to broken partition 0: declared 2 bytes, chunk has 1",
                    assertThrows(CodecException.class, () -> decode(cut, false, new boolean[1])).getMessage());
            // A ZEROED PARTITION 0 CODES ONE TOKEN PARTITION, WHICH THE FRAME LACKS
            assertEquals("(wm_err:5207) Failed to read the VP8 token partition 0 due to broken size: only 0 bytes",
                    assertThrows(CodecException.class, () -> decode(exact, false, new boolean[1])).getMessage());
        }

        @Test
        @DisplayName("A partition 0 of one byte is refused by its bool decoder, also when repair mode clamps a longer one to it")
        void onePartition0Byte() {
            // ONE MACROBLOCK NEEDS A QUARTER BYTE, SO THE FLOOR LETS A 1-BYTE PARTITION 0 REACH THE BOOL DECODER
            assertEquals("(wm_err:5190) Failed to create the VP8 bool decoder due to small buffer",
                    assertThrows(CodecException.class, () -> decode(Floor.header(16, 16, 1), false, new boolean[1])).getMessage(), "declared 1 byte");
            final byte[] cut = Arrays.copyOf(Floor.header(16, 16, 2), 11);
            final boolean[] warned = new boolean[1];
            assertEquals("(wm_err:5190) Failed to create the VP8 bool decoder due to small buffer",
                    assertThrows(CodecException.class, () -> decode(cut, true, warned)).getMessage(), "declared 2 bytes, clamped to 1");
            assertTrue(warned[0], "the clamp is reported");
        }

        @Test
        @DisplayName("A partition 0 whose bools all decode true runs out inside the compressed header and is refused")
        void headerEof() {
            // 0xFF00 SITS AT THE UPPER END OF THE INITIAL RANGE: EVERY TRUE KEEPS THAT END AND THE ZERO PADDING NEVER LEAVES IT,
            // SO ALL 1056 PROBABILITY UPDATES READ THEIR 8-BIT VALUES, ABOUT 2 KB OUT OF A 2-BYTE PARTITION
            final byte[] frame = Floor.header(16, 16, 2);
            frame[10] = (byte) 0xFF;
            assertEquals("(wm_err:5204) Failed to decode the VP8 frame due to truncated bitstream, bool decoder ran past partition 0 end",
                    assertThrows(CodecException.class, () -> decode(frame)).getMessage());
        }
    }

    @Nested
    @DisplayName("Instance reuse")
    class Reuse {

        @Test
        @DisplayName("One instance decodes large and small frames in any order exactly as fresh instances do")
        void sizesInTurn() throws CodecException {
            final VP8LossyDecoder decoder = new VP8LossyDecoder();
            for (final String name: List.of("7.webp", "0.webp", "3.webp", "0.webp", "5.webp", "7.webp")) {
                final byte[] frame = fixture(name);
                assertArrayEquals(decode(frame), decoder.decode(ByteBuffer.wrap(frame), width(frame), height(frame), new boolean[1], null), name);
            }
        }

        @Test
        @DisplayName("The output lands in the given array when it fits, in a new array of the frame size otherwise")
        void outputArray() throws CodecException {
            final byte[] frame = fixture("1.webp");
            final int pixels = width(frame) * height(frame);
            final VP8LossyDecoder decoder = new VP8LossyDecoder();
            final int[] large = new int[pixels + 10];
            assertSame(large, decoder.decode(ByteBuffer.wrap(frame), width(frame), height(frame), new boolean[1], large));
            assertArrayEquals(decode(frame), Arrays.copyOf(large, pixels));
            final int[] small = new int[pixels - 1];
            final int[] fresh = decoder.decode(ByteBuffer.wrap(frame), width(frame), height(frame), new boolean[1], small);
            assertNotSame(small, fresh);
            assertEquals(pixels, fresh.length);
            assertFalse(Arrays.stream(small).anyMatch(v -> v != 0), "a short array is left untouched");
        }

        @Test
        @DisplayName("Decoding again into a reused output allocates no image-sized buffer")
        void noAllocation() throws CodecException {
            final byte[] frame = vp8(Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("3.webp")));
            final ByteBuffer direct = ByteBuffer.allocateDirect(frame.length).put(frame).flip();
            final VP8LossyDecoder decoder = new VP8LossyDecoder();
            final int[] out = decoder.decode(direct.duplicate(), width(frame), height(frame), new boolean[1], null);
            decoder.decode(ByteBuffer.wrap(frame), width(frame), height(frame), new boolean[1], out);
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            for (final ByteBuffer source: List.of(direct, ByteBuffer.wrap(frame))) {
                final long before = threads.getCurrentThreadAllocatedBytes();
                decoder.decode(source.duplicate(), width(frame), height(frame), new boolean[1], out);
                final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
                assertTrue(allocated < MAX_REUSE_BYTES, () -> "a reused decode from a " + (source.isDirect() ? "direct" : "heap") + " buffer allocated " + allocated + " bytes");
            }
        }
    }
}
