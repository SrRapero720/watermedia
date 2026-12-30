package org.watermedia.api.codecs.readers.webp.lossless;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.readers.webp.AlphaDecoder;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.ImageBytes.Bits;
import org.watermedia.test.support.PamImage;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the VP8L decoder: color indexing with pixel bundling (the main image and every transform read after the
 * palette live at the packed width while the inverse unpacks to the full one, in place) in a WebP file, a bare
 * bitstream and a lossless ALPH plane; the output array reuse; the pixel feasibility bound counting output pixels and
 * adding the zero-bit fill allowance to the bit bound, and the filled pixels each decode reports; and Huffman groups
 * built only when a block names them, within one table entry budget per image. Streams are assembled by hand with
 * simple or uniform prefix codes.
 */
@DisplayName("VP8L decoder")
public class VP8LosslessDecoderTest {
    private static final int[] ZERO = { 0 };
    // CODE LENGTH CODE ORDER (RFC 9649 SECTION 3.7.2.1.2)
    private static final int[] CODE_LENGTH_ORDER = { 17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
    // GREEN ALPHABET WITH AN 11-BIT COLOR CACHE
    private static final int GREEN_CACHE_11 = 256 + 24 + 2_048;
    private static final long MAX_ALLOCATION_BYTES = 32L << 20;

    // UTILITY
    // ONE HUFFMAN GROUP OF SIMPLE PREFIX CODES (GREEN, RED, BLUE, ALPHA, THEN A ZERO-BIT DISTANCE CODE): ONE 8-BIT SYMBOL
    // COSTS ZERO BITS PER PIXEL, TWO COST ONE BIT AND A 0 PICKS THE FIRST
    private static void group(final Bits bits, final int[] green, final int[] red, final int[] blue, final int[] alpha) {
        for (final int[] symbols: new int[][] { green, red, blue, alpha, ZERO }) {
            bits.put(1, 1).put(symbols.length - 1, 1).put(1, 1).put(symbols[0], 8);
            if (symbols.length == 2) bits.put(symbols[1], 8);
        }
    }

    // A LENGTH-CODED TABLE OF AT MOST TWO DISTINCT CODE LENGTHS: ITS CODE LENGTH CODE SPENDS ONE BIT PER SYMBOL (1 FOR THE
    // LONGER LENGTH), OR NONE WHEN EVERY SYMBOL SHARES ONE LENGTH
    private static void lengths(final Bits bits, final int[] codeLengths) {
        final int low = Arrays.stream(codeLengths).min().orElseThrow();
        final int high = Arrays.stream(codeLengths).max().orElseThrow();
        final int[] codeLengthLengths = new int[19];
        codeLengthLengths[low] = 1;
        codeLengthLengths[high] = 1;
        int count = 4;
        for (int i = 0; i < 19; i++) if (codeLengthLengths[CODE_LENGTH_ORDER[i]] != 0) count = Math.max(count, i + 1);
        bits.put(0, 1).put(count - 4, 4);
        for (int i = 0; i < count; i++) bits.put(codeLengthLengths[CODE_LENGTH_ORDER[i]], 3);
        bits.put(0, 1);
        if (low != high) for (final int len: codeLengths) bits.put(len == high ? 1 : 0, 1);
    }

    // A TABLE WHOSE alphabet SYMBOLS ALL HAVE length BITS, WITH THE FIRST used SYMBOLS CODED AND THE REST ABSENT
    private static int[] uniform(final int alphabet, final int used, final int length) {
        final int[] codeLengths = new int[alphabet];
        Arrays.fill(codeLengths, 0, used, length);
        return codeLengths;
    }

    // APPENDS A PREFIX CODE AS SENT: ITS MOST SIGNIFICANT BIT FIRST
    private static void code(final Bits bits, final int code, final int length) {
        for (int i = length - 1; i >= 0; i--) bits.put(code >> i, 1);
    }

    // 256x256 WITH AN 11-BIT CACHE AND 4096 GROUPS OF LENGTH-CODED TABLES THAT ARE EVERY ONE LONG (~28 BYTES A GROUP). THE
    // 64x64 ENTROPY IMAGE NAMES ONLY GROUP 4095 OR, WITH everyGroup, EACH GROUP ONCE. EVERY PIXEL IS THE ALL-ZERO LITERAL
    private static ByteBuffer groupBomb(final boolean everyGroup) {
        final Bits bits = new Bits();
        bits.put(0, 1).put(1, 1).put(11, 4).put(1, 1).put(0, 3);
        bits.put(0, 1);
        if (everyGroup) {
            // GROUP g IS GREEN g & 0xFF (8 BITS, CANONICAL CODE g & 0xFF) AND RED g >> 8 (4 BITS)
            lengths(bits, uniform(280, 256, 8));
            lengths(bits, uniform(256, 16, 4));
            for (int t = 0; t < 3; t++) bits.put(1, 1).put(0, 1).put(0, 1).put(0, 1);
            for (int g = 0; g < 4_096; g++) {
                code(bits, g & 0xFF, 8);
                code(bits, g >> 8, 4);
            }
        } else {
            group(bits, new int[] { 0xFF }, new int[] { 0x0F }, ZERO, ZERO);
        }
        for (int g = 0; g < 4_096; g++) {
            lengths(bits, uniform(GREEN_CACHE_11, GREEN_CACHE_11, 12));
            for (int t = 0; t < 3; t++) lengths(bits, uniform(256, 256, 8));
            lengths(bits, uniform(40, 40, 8));
        }
        // 36 ZERO BITS A PIXEL: SYMBOL 0 IS THE ALL-ZERO CODE OF EVERY TABLE
        return ByteBuffer.wrap(new ImageBytes().raw(bits.bytes()).fill(0, 256 * 256 * 36 / 8 + 8).bytes());
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Bundled palette")
    class BundledPalette {

        @Test
        @DisplayName("Two colors unpack eight indexes per byte and the predictor read after them runs at the packed width")
        void twoColorsWithPackedPredictor() throws IOException {
            final Bits bits = new Bits();
            // COLOR INDEXING, 2 COLORS: OPAQUE BLACK THEN WHITE (DELTA-CODED SECOND ENTRY 0x00FFFFFF)
            bits.put(1, 1).put(3, 2).put(1, 8);
            group(bits.put(0, 1), new int[] { 0x00, 0xFF }, new int[] { 0x00, 0xFF }, new int[] { 0x00, 0xFF }, new int[] { 0xFF, 0x00 });
            bits.put(0b0000, 4).put(0b1111, 4);
            // PREDICTOR READ AT THE PACKED WIDTH (1): ITS BLOCK IMAGE IS ONE PIXEL AND SPENDS ONE BIT; AT THE
            // FULL WIDTH (8) IT WOULD BE TWO PIXELS AND DESYNCHRONIZE EVERYTHING AFTER IT
            bits.put(1, 1).put(0, 2).put(0, 3);
            group(bits.put(0, 1), new int[] { 1, 2 }, ZERO, ZERO, ZERO);
            bits.put(0, 1);
            bits.put(0, 1);
            // MAIN IMAGE 1x2: BOTH RESIDUALS ARE 0x55 IN GREEN (0xFF005500 OVER BLACK, THEN 0xFF00AA00 OVER THE TOP)
            group(bits.put(0, 1).put(0, 1), new int[] { 0x55 }, ZERO, ZERO, ZERO);

            // A SIMPLE-FORMAT 8x2 FILE: THE VP8L SIGNATURE AND THE MINUS-ONE 14-BIT SIZES PRECEDE THE STREAM
            final LegacyImageData image = CodecsAPI.decode(ImageBytes.riff(ImageBytes.webpChunk("VP8L",
                    new ImageBytes().u8(0x2F).le32(7 | (1 << 14)).raw(bits.bytes()).bytes())));
            assertEquals(8, image.width());
            assertEquals(2, image.height());
            // ROW 0 PACKS 0x55 (WHITE FIRST), ROW 1 PACKS 0xAA (BLACK FIRST), LOW BIT LEFTMOST
            final int[] expected = new int[16];
            for (int x = 0; x < 8; x++) {
                expected[x] = (x & 1) == 0 ? 0xFFFFFFFF : 0xFF000000;
                expected[8 + x] = (x & 1) == 0 ? 0xFF000000 : 0xFFFFFFFF;
            }
            assertArrayEquals(expected, PamImage.argb(image, 0));
        }

        @Test
        @DisplayName("Sixteen colors unpack two indexes per byte, the last byte of an odd row half used, into a reused array")
        void sixteenColorsOddWidth() throws IOException {
            final Bits bits = new Bits();
            bits.put(1, 1).put(3, 2).put(15, 8);
            // PALETTE ENTRY i IS 0xFF000000 + i * 0x101010: ONE OPAQUE BLACK, THEN FIFTEEN 0x00101010 DELTAS
            group(bits.put(0, 1), new int[] { 0x00, 0x10 }, new int[] { 0x00, 0x10 }, new int[] { 0x00, 0x10 }, new int[] { 0xFF, 0x00 });
            bits.put(0b0000, 4);
            for (int i = 1; i < 16; i++) bits.put(0b1111, 4);
            bits.put(0, 1);
            // MAIN IMAGE 2x2 (3x2 UNPACKED): 0xA5 PACKS INDEXES 5 AND 10, 0x0F HOLDS 15 IN ITS LOW NIBBLE AND 0 IN THE HIGH
            group(bits.put(0, 1).put(0, 1), new int[] { 0xA5, 0x0F }, ZERO, ZERO, ZERO);
            bits.put(0, 1).put(1, 1).put(1, 1).put(0, 1);

            // THE REUSED ARRAY IS LONGER THAN THE IMAGE AND HOLDS GARBAGE: THE IN-PLACE UNPACK MUST NOT READ ANY OF IT
            final int[] reuse = new int[8];
            Arrays.fill(reuse, 0x12345678);
            final int[] pixels = new VP8LosslessDecoder().decode(ByteBuffer.wrap(bits.bytes()), 3, 2, reuse);
            assertSame(reuse, pixels);
            assertArrayEquals(new int[] { 0xFF505050, 0xFFA0A0A0, 0xFFF0F0F0, 0xFFF0F0F0, 0xFF000000, 0xFF505050 }, Arrays.copyOf(pixels, 6));
        }

        @Test
        @DisplayName("Four levels in a lossless ALPH plane unpack four indexes per byte")
        void fourLevelAlphaPlane() throws IOException {
            final Bits bits = new Bits();
            bits.put(1, 1).put(3, 2).put(3, 8);
            // THE PALETTE CARRIES THE ALPHA LEVEL IN GREEN: 0, 85, 170, 255 (DELTA 0x55 EACH)
            group(bits.put(0, 1), new int[] { 0x00, 0x55 }, ZERO, ZERO, ZERO);
            bits.put(0b1110, 4);
            bits.put(0, 1);
            // MAIN IMAGE 2x2: 0xE4 PACKS 0, 1, 2, 3 (TWO BITS EACH), THE NEXT BYTE HOLDS THE FIFTH INDEX 0
            group(bits.put(0, 1).put(0, 1), new int[] { 0xE4, 0x00 }, ZERO, ZERO, ZERO);
            bits.put(0b1010, 4);

            // ALPH HEADER 0x01: NO FILTER, VP8L COMPRESSION
            final ByteBuffer alph = ByteBuffer.wrap(new ImageBytes().u8(0x01).raw(bits.bytes()).bytes());
            final byte[] alpha = new AlphaDecoder().decode(alph, 5, 2);
            assertArrayEquals(new byte[] { 0, 85, (byte) 170, (byte) 255, 0, 0, 85, (byte) 170, (byte) 255, 0 }, alpha);
        }
    }

    @Nested
    @DisplayName("Output array")
    class Output {

        // A 2x2 OPAQUE RED FILL: ONE GROUP OF ONE-SYMBOL CODES
        private static ByteBuffer redFill() {
            final Bits bits = new Bits();
            group(bits.put(0, 1).put(0, 1).put(0, 1), ZERO, new int[] { 0xFF }, ZERO, new int[] { 0xFF });
            return ByteBuffer.wrap(bits.bytes());
        }

        @Test
        @DisplayName("A long enough reused array holds the pixels, a short or missing one is replaced by an exact fresh array")
        void reuse() throws CodecException {
            final VP8LosslessDecoder decoder = new VP8LosslessDecoder();
            final int[] longer = new int[5];
            assertSame(longer, decoder.decode(redFill(), 2, 2, longer));
            assertArrayEquals(new int[] { 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0 }, longer, "only width * height pixels are written");
            final int[] shorter = new int[3];
            final int[] fresh = decoder.decode(redFill(), 2, 2, shorter);
            assertNotSame(shorter, fresh);
            assertEquals(4, fresh.length);
            assertEquals(4, decoder.decode(redFill(), 2, 2, null).length);
        }
    }

    @Nested
    @DisplayName("Feasibility bound")
    class Feasibility {

        @Test
        @DisplayName("A palette cannot multiply the zero-bit fill allowance: 16 bytes declaring 67 million pixels are refused unallocated")
        void paletteFill() {
            // 2 COLORS PACK 8 PIXELS PER CODED PIXEL, SO THE ZERO-BIT FILL CODES 1024x8192 = 8.4 MILLION PIXELS: UNDER THE
            // 16.7 MILLION ALLOWANCE IF IT COUNTED CODED PIXELS, BUT 64 MILLION ONCE UNPACKED
            final Bits bits = new Bits();
            bits.put(1, 1).put(3, 2).put(1, 8);
            group(bits.put(0, 1), ZERO, ZERO, ZERO, new int[] { 0xFF });
            bits.put(0, 1).put(0, 1).put(0, 1);
            group(bits, ZERO, ZERO, ZERO, ZERO);
            final ByteBuffer stream = ByteBuffer.wrap(bits.bytes());

            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            final CodecException e = assertThrows(CodecException.class, () -> new VP8LosslessDecoder().decode(stream, 8_192, 8_192, null));
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertEquals("(wm_err:5173) Failed to decode the VP8L image due to too many pixels: declared 8388608, bitstream can encode at most 2098792", e.getMessage());
            assertTrue(allocated < MAX_ALLOCATION_BYTES, () -> "the refusal allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("A zero-bit group adds its fill allowance to the bit bound instead of replacing it")
        void fillAddsToBits() throws CodecException {
            // 4097x4096 (OVER THE 16.7 MILLION FILL ALLOWANCE): THE FIRST 512x512 BLOCK USES THE ZERO-BIT GROUP 0, EVERY
            // OTHER BLOCK THE ONE-BIT GROUP 1, SO THE STREAM CARRIES ONE BIT FOR EACH OF ITS ~16.5 MILLION PIXELS
            final int width = 4_097;
            final int height = 4_096;
            final Bits bits = new Bits();
            bits.put(0, 1).put(0, 1).put(1, 1).put(7, 3);
            // ENTROPY IMAGE 9x8: ONE BIT PER BLOCK, 0 FOR GROUP 0 AND 1 FOR GROUP 1
            group(bits.put(0, 1), new int[] { 0, 1 }, ZERO, ZERO, ZERO);
            bits.put(0, 1);
            for (int i = 1; i < 72; i++) bits.put(1, 1);
            group(bits, ZERO, ZERO, ZERO, ZERO);
            group(bits, new int[] { 0, 1 }, ZERO, ZERO, new int[] { 0xFF });
            final int codedBits = width * height - 512 * 512;
            final ByteBuffer stream = ByteBuffer.wrap(new ImageBytes().raw(bits.bytes()).fill(0, codedBits / 8 + 8).bytes());

            final VP8LosslessDecoder decoder = new VP8LosslessDecoder();
            final int[] pixels = decoder.decode(stream, width, height, null);
            assertEquals(0x00000000, pixels[0], "group 0 fills its block with transparent black");
            assertEquals(0x00000000, pixels[511 * width + 511]);
            assertEquals(0xFF000000, pixels[512], "group 1 reads one bit per pixel, all opaque black");
            assertEquals(0xFF000000, pixels[pixels.length - 1]);
            assertEquals(0L, decoder.fill(), "the bits bound every pixel, so none counts as filled");
        }

        @Test
        @DisplayName("fill() reports the output pixels past the bit bound, palette unpacking included, and restarts on every decode")
        void fillReported() throws CodecException {
            final VP8LosslessDecoder decoder = new VP8LosslessDecoder();
            // NO TRANSFORM, CACHE OR META CODES, FIVE ONE-SYMBOL CODES: 23 BITS, SO THE BITS BOUND (1 + 1) * 410 = 820 PIXELS
            decoder.decode(ByteBuffer.wrap(new byte[] { (byte) 0x88, (byte) 0x88, 0x08 }), 1_024, 1_024, null);
            assertEquals(1_024 * 1_024 - 820, decoder.fill(), "a zero-bit fill");

            // TWO COLORS PACK 8 PIXELS PER CODED ONE: 125 BITS LEAVE 3 OF 16 BYTES, SO THE BITS BOUND (3 + 1) * 410 = 1640
            // CODED PIXELS OF 128x1024, AND EACH OF THE OTHER 129432 UNPACKS TO 8 OUTPUT PIXELS
            final Bits bits = new Bits();
            bits.put(1, 1).put(3, 2).put(1, 8);
            group(bits.put(0, 1), ZERO, ZERO, ZERO, new int[] { 0xFF });
            bits.put(0, 1).put(0, 1).put(0, 1);
            group(bits, ZERO, ZERO, ZERO, ZERO);
            decoder.decode(ByteBuffer.wrap(bits.bytes()), 1_024, 1_024, null);
            assertEquals((128L * 1_024 - 1_640) * 8, decoder.fill(), "a palette fill counted in output pixels");

            decoder.decode(Output.redFill(), 2, 2, null);
            assertEquals(0L, decoder.fill(), "a decode the bits bound reports nothing filled");
        }
    }

    @Nested
    @DisplayName("Huffman groups")
    class Groups {

        @Test
        @DisplayName("Groups no block names are parsed but never built")
        void unusedGroupsDropped() throws CodecException {
            // 4095 GROUPS OF LONG TABLES ONLY BLOCK-LESS: BUILT, THEY ALLOCATED ~300 MB FROM ~400 KB
            final ByteBuffer stream = groupBomb(false);
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            final int[] pixels = new VP8LosslessDecoder().decode(stream, 256, 256, null);
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertArrayEquals(new int[256 * 256], pixels);
            assertTrue(allocated < MAX_ALLOCATION_BYTES, () -> "decoding one used group of 4096 allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("The tables one image keeps are capped in entries, refused before the table that would pass the cap is built")
        void tableEntriesCapped() {
            // EVERY ONE OF THE 4096 GROUPS IS NAMED: ~3600 ENTRIES EACH WOULD KEEP ~60 MB OF TABLES
            final ByteBuffer stream = groupBomb(true);
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            final CodecException e = assertThrows(CodecException.class, () -> new VP8LosslessDecoder().decode(stream, 256, 256, null));
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertEquals("(wm_err:5163) Failed to build the huffman table due to entries over the image budget: 256 needed, 240 left", e.getMessage());
            assertTrue(allocated < 2 * MAX_ALLOCATION_BYTES, () -> "the refusal allocated " + allocated + " bytes");
        }
    }
}
