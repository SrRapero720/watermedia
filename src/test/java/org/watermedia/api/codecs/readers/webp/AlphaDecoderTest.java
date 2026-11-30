package org.watermedia.api.codecs.readers.webp;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.test.support.ImageBytes;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link AlphaDecoder}: the ALPH header layout {@code [RESERVED:2][PREPROC:2][FILTER:2][COMPRESSION:2]}
 * (most significant bits first), the four inverse filters with their RFC 9649 edge predictions, alpha application
 * onto ARGB pixels, the plane reused across decodes, the zero-bit fill a compressed plane reports, and the refusal paths.
 */
@DisplayName("AlphaDecoder")
public class AlphaDecoderTest {
    // A VP8L PLANE WITHOUT ITS HEADER FROM THREE BYTES: FIVE ONE-SYMBOL CODES IN 23 BITS, SO EVERY ALPHA IS 0 AND THE BITS
    // BOUND (1 + 1) * 410 = 820 PIXELS
    private static final int[] ZERO_BIT_PLANE = { 0x88, 0x88, 0x08 };

    // UTILITY
    // ONE HEADER BYTE FOLLOWED BY THE PLANE BYTES
    private static ByteBuffer alph(final int header, final int... plane) {
        return ByteBuffer.wrap(new ImageBytes().u8(header).raw(plane).bytes());
    }

    // THE PLANE ONE FRESH DECODER HANDS BACK, CUT TO w * h
    private static byte[] decode(final ByteBuffer data, final int w, final int h) throws CodecException {
        return Arrays.copyOf(new AlphaDecoder().decode(data, w, h), w * h);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Uncompressed filter modes")
    class Filters {

        @Test
        @DisplayName("No filter passes raw values through")
        void noFilter() throws CodecException {
            assertArrayEquals(new byte[] { (byte) 128, 1, 2, 3 }, decode(alph(0x00, 128, 1, 2, 3), 2, 2));
        }

        @Test
        @DisplayName("Pre-processing bits are a hint that never selects a filter")
        void preprocessingIsNotAFilter() throws CodecException {
            // 0x10 SETS ONLY THE LEVEL-REDUCTION HINT: THE PLANE MUST STAY RAW
            assertArrayEquals(new byte[] { 10, 5, 5, 5 }, decode(alph(0x10, 10, 5, 5, 5), 4, 1));
        }

        @Test
        @DisplayName("Horizontal filter adds the left neighbour and the first column adds the pixel above")
        void horizontal() throws CodecException {
            final byte[] result = decode(alph(0x04, 10, 5, 5, 5, 20, 10, 10, 10), 4, 2);
            assertArrayEquals(new byte[] { 10, 15, 20, 25, 30, 40, 50, 60 }, result);
        }

        @Test
        @DisplayName("Vertical filter adds the pixel above and the first row adds the left neighbour")
        void vertical() throws CodecException {
            final byte[] result = decode(alph(0x08, 10, 20, 5, 10, 5, 10, 5, 10), 2, 4);
            assertArrayEquals(new byte[] { 10, 30, 15, 40, 20, 50, 25, 60 }, result);
        }

        @Test
        @DisplayName("Gradient filter adds clamp(left + top - top-left)")
        void gradient() throws CodecException {
            // [1,1] PREDICTS 110 + 120 - 100 = 130 AND ADDS 0
            assertArrayEquals(new byte[] { 100, 110, 120, (byte) 130 }, decode(alph(0x0C, 100, 10, 20, 0), 2, 2));
        }

        @Test
        @DisplayName("Filtered sums wrap modulo 256")
        void wraps() throws CodecException {
            assertArrayEquals(new byte[] { (byte) 200, (byte) 144 }, decode(alph(0x04, 200, 200), 2, 1));
        }
    }

    @Nested
    @DisplayName("Reuse and fill")
    class Reuse {

        @Test
        @DisplayName("One decoder hands back the same plane for every plane it holds, rewriting all of it without a new allocation")
        void planeReused() throws CodecException {
            final AlphaDecoder decoder = new AlphaDecoder();
            final byte[] sevens = new byte[256 * 256];
            Arrays.fill(sevens, (byte) 7);
            final ByteBuffer raw = ByteBuffer.wrap(new ImageBytes().u8(0x00).raw(sevens).bytes());
            final ByteBuffer again = raw.duplicate();
            final byte[] plane = decoder.decode(raw, 256, 256);
            // THE FIRST CALLS WARM THE PATH, SO THE MEASURED DECODE COUNTS ONLY WHAT IT ALLOCATES ITSELF (ITS DEBUG LINE INCLUDED)
            decoder.decode(alph(0x04, 10, 5, 5, 5), 4, 1);
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long before = threads.getCurrentThreadAllocatedBytes();
            final byte[] reused = decoder.decode(again, 256, 256);
            final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
            assertSame(plane, reused, "a plane the decoder holds is reused");
            assertTrue(allocated < sevens.length, () -> "decoding a plane the decoder holds allocated " + allocated + " bytes");
            assertArrayEquals(sevens, Arrays.copyOf(reused, 256 * 256));

            // A SMALLER FILTERED PLANE AND A COMPRESSED ONE LAND IN THE SAME ARRAY AND REWRITE WHAT THEY COVER
            assertSame(plane, decoder.decode(alph(0x04, 10, 5, 5, 5), 4, 1), "a smaller plane reuses it");
            assertArrayEquals(new byte[] { 10, 15, 20, 25 }, Arrays.copyOf(plane, 4));
            assertSame(plane, decoder.decode(alph(0x01, ZERO_BIT_PLANE), 256, 256), "a compressed plane reuses it too");
            assertArrayEquals(new byte[256 * 256], Arrays.copyOf(plane, 256 * 256), "the zero-bit plane rewrote every byte");
        }

        @Test
        @DisplayName("fill() reports the pixels a compressed plane decodes past its bit bound, and 0 for a raw plane")
        void fillReported() throws CodecException {
            final AlphaDecoder decoder = new AlphaDecoder();
            decoder.decode(alph(0x01, ZERO_BIT_PLANE), 64, 64);
            assertEquals(64 * 64 - 820, decoder.fill(), "4096 pixels from 23 bits");
            decoder.decode(alph(0x00, 1, 2, 3, 4), 2, 2);
            assertEquals(0L, decoder.fill(), "a raw plane spends a byte per pixel");
        }
    }

    @Nested
    @DisplayName("Alpha application")
    class Application {

        @Test
        @DisplayName("applyAlpha replaces the high byte of the first count ARGB pixels and leaves the rest alone")
        void firstPixelsOnly() {
            final int[] argb = { 0xFF_FF_00_00, 0xFF_00_FF_00, 0xFF_00_00_FF, 0xFF_FF_FF_00, 0xFF_00_FF_FF };
            AlphaDecoder.applyAlpha(argb, new byte[] { (byte) 100, (byte) 150, (byte) 200, 0, 0 }, 3);
            assertArrayEquals(new int[] { 0x64_FF_00_00, 0x96_00_FF_00, 0xC8_00_00_FF, 0xFF_FF_FF_00, 0xFF_00_FF_FF }, argb);
        }
    }

    @Nested
    @DisplayName("Refusals")
    class Refusals {

        @Test
        @DisplayName("A truncated raw plane is malformed")
        void truncated() {
            final CodecException e = assertThrows(CodecException.class, () -> new AlphaDecoder().decode(alph(0x00), 4, 4));
            assertFalse(e instanceof UnsupportedFormatException, "malformed input reported as unsupported: " + e.getMessage());
            assertEquals("(wm_err:5111) Failed to decode ALPH due to truncated data: declared 16 bytes, 0 available", e.getMessage());
        }

        @Test
        @DisplayName("An empty chunk is malformed")
        void empty() {
            final CodecException e = assertThrows(CodecException.class, () -> new AlphaDecoder().decode(ByteBuffer.allocate(0), 4, 4));
            assertFalse(e instanceof UnsupportedFormatException, "malformed input reported as unsupported: " + e.getMessage());
            assertEquals("(wm_err:5110) Failed to decode ALPH due to small chunk", e.getMessage());
        }

        @Test
        @DisplayName("An unknown compression method is unsupported, not malformed")
        void unknownCompression() {
            final ByteBuffer buffer = ByteBuffer.allocate(100).put((byte) 0x02).position(0);
            final UnsupportedFormatException e = assertThrows(UnsupportedFormatException.class, () -> new AlphaDecoder().decode(buffer, 4, 4));
            assertEquals("(wm_err:5112) Failed to decode ALPH due to unsupported compression method: 2", e.getMessage());
        }
    }
}
