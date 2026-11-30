package org.watermedia.api.codecs.readers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.ImageBytes.Bits;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.watermedia.test.support.ImageBytes.vp8x;
import static org.watermedia.test.support.ImageBytes.webpChunk;

/**
 * Verifies crafted and corrupted WebP files: canvas and frame geometry that disagrees with the bitstream, an oversized
 * ANMF sub-chunk, the per-pass frame cap, the per-pass zero-bit fill budget and the pixel cap all fail as a clean, named
 * {@link CodecException}, never as an unchecked exception, an {@link OutOfMemoryError} or a hang, while valid features
 * the decoder lacks surface as {@link UnsupportedFormatException}. A frame that fails while it decodes ahead fails at
 * its own call, and a close racing the decoding thread ends it with an {@link IllegalStateException} only.
 */
@DisplayName("WebP malformed inputs")
public class WebpMalformedTest {
    // 1024x1024 OF TRANSPARENT BLACK FROM THREE BODY BYTES: NO TRANSFORM, CACHE OR META CODES AND FIVE ONE-SYMBOL CODES IN
    // 23 BITS, SO THE BITS BOUND (1 + 1) * 410 = 820 PIXELS AND THE FILL ALLOWANCE ADMITS THE OTHER 1047756
    private static final byte[] ZERO_BIT_FILL = new ImageBytes().u8(0x2F).le32(1_023 | 1_023 << 14).raw(0x88, 0x88, 0x08).bytes();

    // UTILITY
    // A SQUARE ANIMATED VP8X CANVAS WITH ITS ANIM CHUNK, THEN ONE ANMF CHUNK REPEATED; THE CHUNKS ONLY, NO RIFF PREAMBLE
    private static byte[] animation(final byte[] frame, final int size, final int count) {
        final ImageBytes out = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x02, size, size))).raw(webpChunk("ANIM", new byte[6]));
        for (int i = 0; i < count; i++) out.raw(frame);
        return out.bytes();
    }

    // 16-BYTE ANMF HEADER FOR A FRAME AT THE ORIGIN: MINUS-ONE 24-BIT SIZES, A 10 MS DURATION AND BLEND WITHOUT DISPOSAL
    private static byte[] anmfHeader(final int width, final int height) {
        return new ImageBytes().le24(0).le24(0).le24(width - 1).le24(height - 1).le24(10).u8(0).bytes();
    }

    // A VP8L BITSTREAM OF ONE OPAQUE COLOR: NO TRANSFORM, CACHE OR META CODES, THEN GREEN, RED, BLUE AND ALPHA AS ONE 8-BIT
    // SYMBOL EACH AND A ONE-SYMBOL DISTANCE CODE
    private static byte[] solid(final int size, final int rgb) {
        final Bits bits = new Bits().put(0, 3);
        for (final int symbol: new int[] { (rgb >> 8) & 0xFF, (rgb >> 16) & 0xFF, rgb & 0xFF, 0xFF }) bits.put(1, 1).put(0, 1).put(1, 1).put(symbol, 8);
        bits.put(1, 1).put(0, 1).put(0, 1).put(0, 1);
        return new ImageBytes().u8(0x2F).le32((size - 1) | (size - 1) << 14).raw(bits.bytes()).bytes();
    }

    // THE ARGB OF THE FIRST PIXEL OF A DELIVERED BGRA FRAME
    private static int firstPixel(final ByteBuffer frame) {
        return frame.duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    }

    // BUSY WAIT, SO A CLOSE LANDS ANYWHERE IN THE DECODING THREAD'S PASS WITHOUT THE SCHEDULER'S SLEEP GRANULARITY
    private static void spin(final long nanos) {
        final long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }

    // CHUNK STREAM OF A REAL FIXTURE (EVERYTHING PAST THE 12-BYTE RIFF????WEBP PREAMBLE)
    private static byte[] fixtureChunks(final Path path) {
        final byte[] file = Fixtures.readAll(path);
        return Arrays.copyOfRange(file, 12, file.length);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Geometry")
    class Geometry {

        @Test
        @DisplayName("A VP8X canvas larger than its VP8 key frame fails the decode as a size mismatch")
        void vp8CanvasMismatch() throws IOException {
            // A VP8X CANVAS ONE PIXEL LARGER THAN THE SIMPLE VP8 KEY FRAME IT WRAPS: THE DECODER COMPARES THE CONTAINER SIZE
            // WITH THE FRAME HEADER'S BEFORE SIZING ANY PLANE
            final byte[] stream = fixtureChunks(Fixtures.WEBP_LOSSY_DIR.resolve("0.webp"));
            // THE KEY FRAME SIZES ARE BODY BYTES 6..9, 14 BITS EACH, PAST THE 8-BYTE "VP8 " CHUNK HEADER
            final int w = ((stream[8 + 6] & 0xFF) | ((stream[8 + 7] & 0xFF) << 8)) & 0x3FFF;
            final int h = ((stream[8 + 8] & 0xFF) | ((stream[8 + 9] & 0xFF) << 8)) & 0x3FFF;
            final byte[] forged = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x00, w + 1, h + 1))).raw(stream).bytes();
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(forged))) {
                assertEquals("(wm_err:5202) Failed to decode the VP8 frame due to size mismatch with the container: frame is " + w + "x" + h
                        + ", container declares " + (w + 1) + "x" + (h + 1), assertThrows(CodecException.class, reader::next).getMessage());
            }
        }

        @Test
        @DisplayName("A VP8X canvas larger than its VP8L bitstream fails the decode as a size mismatch")
        void vp8lCanvasMismatch() throws IOException {
            // THE SAME MISMATCH ON THE LOSSLESS PATH: THE VP8L HEADER SIZE MUST MATCH THE CONTAINER BEFORE ANY BUFFER IS SIZED
            final byte[] stream = fixtureChunks(Fixtures.WEBP_LOSSLESS);
            // THE VP8L SIZES ARE BODY BYTES 1..4, 14 BITS EACH, MINUS-ONE CODED
            final int bits = (stream[8 + 1] & 0xFF) | ((stream[8 + 2] & 0xFF) << 8) | ((stream[8 + 3] & 0xFF) << 16) | ((stream[8 + 4] & 0xFF) << 24);
            final int w = (bits & 0x3FFF) + 1;
            final int h = ((bits >> 14) & 0x3FFF) + 1;
            final byte[] forged = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x00, w + 1, h + 1))).raw(stream).bytes();
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(forged))) {
                assertEquals("(wm_err:5016) Failed to read the VP8L bitstream due to size mismatch with the container: bitstream is " + w + "x" + h
                        + ", container declares " + (w + 1) + "x" + (h + 1), assertThrows(CodecException.class, reader::next).getMessage());
            }
        }

        @Test
        @DisplayName("An ANMF frame outside the canvas fails before its bitstream is looked for")
        void anmfFrameOutsideCanvas() throws IOException {
            // A 32x32 FRAME ON A 16x16 CANVAS, AND NO SUB-CHUNK: ONLY THE BOUNDS CHECK NAMES THE CANVAS
            final byte[] forged = animation(webpChunk("ANMF", anmfHeader(32, 32)), 16, 1);
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(forged))) {
                assertEquals("(wm_err:5009) Failed to read ANMF due to frame outside canvas: 32x32 at (0,0) on 16x16",
                        assertThrows(CodecException.class, reader::next).getMessage());
            }
        }

        @Test
        @DisplayName("A canvas above the total-pixel cap is refused at construction")
        void canvasPixelBomb() {
            // 16384x16384 PASSES EACH AXIS, BUT Limits.fits REFUSES THE PRODUCT BEFORE ABOUT 2 GiB OF CANVAS AND OUTPUT EXIST
            final byte[] forged = webpChunk("VP8X", vp8x(0x02, 16_384, 16_384));
            assertEquals("(wm_err:5005) Failed to read the WEBP header due to invalid dimensions: 16384x16384 (max 16384 per axis, 67108864 pixels)",
                    assertThrows(CodecException.class, () -> new WebPReader(ByteBuffer.wrap(forged))).getMessage());
        }
    }

    @Nested
    @DisplayName("Chunk structure")
    class ChunkStructure {

        @Test
        @Timeout(10)
        @DisplayName("An ANMF sub-chunk size of 0xFFFFFFF8 ends the sub-chunk walk and the frame fails for lack of a bitstream")
        void anmfNegativeSubChunkSize() throws IOException {
            // SUB-CHUNK SIZES ARE READ UNSIGNED, SO 0xFFFFFFF8 RUNS PAST THE ANMF BODY AND ENDS THE WALK INSTEAD OF LOOPING
            final byte[] anmf = new ImageBytes().raw(anmfHeader(16, 16)).ascii("VP8 ").le32(-8).bytes();
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(animation(webpChunk("ANMF", anmf), 16, 1)))) {
                assertEquals("(wm_err:5010) Failed to read ANMF due to missing VP8/VP8L sub-chunk", assertThrows(CodecException.class, reader::next).getMessage());
            }
        }

        @Test
        @DisplayName("Frames are capped at 4096 per pass and reset() starts a new pass")
        void frameCap() throws IOException {
            // A 1x1 VP8L FRAME: NO TRANSFORM, NO CACHE, ONE GROUP OF FIVE ONE-SYMBOL CODES, SO THE PIXEL COSTS NO BITS
            final byte[] vp8l = { 0x2F, 0, 0, 0, 0, (byte) 0x88, (byte) 0x88, 0x08 };
            final byte[] frame = webpChunk("ANMF", new ImageBytes().raw(anmfHeader(1, 1)).raw(webpChunk("VP8L", vp8l)).bytes());
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(animation(frame, 1, 4_096)))) {
                assertEquals(4_096, reader.frameCount(), "frames scanned");
                assertEquals(4_096, reader.readAll().frames().length, "frames of the first pass");
                assertTrue(reader.reset(), "an animation rewinds");
                assertEquals(4_096, reader.readAll().frames().length, "frames of the second pass");
            }
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(animation(frame, 1, 4_097)))) {
                assertEquals("(wm_err:5007) Failed to read the WEBP animation due to frame count over the limit: 4097 (max 4096)",
                        assertThrows(CodecException.class, reader::readAll).getMessage());
            }
        }
    }

    @Nested
    @DisplayName("Frames decoded ahead")
    class Ahead {

        // THE OPAQUE COLOR OF FRAME f
        private static int color(final int f) {
            return 0xFF_00_00_00 | 0x10_20_30 * (f + 1);
        }

        // A 4x4 ANMF FRAME OF THE COLOR OF FRAME f
        private static byte[] colorFrame(final int f) {
            return webpChunk("ANMF", new ImageBytes().raw(anmfHeader(4, 4)).raw(webpChunk("VP8L", solid(4, color(f)))).bytes());
        }

        // FIVE 4x4 FRAMES OF OPAQUE COLORS WITH THE THIRD REPLACED, AS CHUNKS WITHOUT THE RIFF PREAMBLE
        private static byte[] fiveFrames(final byte[] third) {
            final ImageBytes out = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x02, 4, 4))).raw(webpChunk("ANIM", new byte[6]));
            for (int f = 0; f < 5; f++) out.raw(f == 2 ? third : colorFrame(f));
            return out.bytes();
        }

        // READS THE FIRST TWO FRAMES, THEN EXPECTS next() TO THROW message, AND THE TWO FRAMES AFTER IT TO DELIVER AS BEFORE
        private static void failsAtThird(final byte[] chunks, final String message) throws IOException {
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(chunks))) {
                for (int f = 0; f < 2; f++) {
                    assertTrue(reader.hasNext(), "frame " + f + " is there");
                    assertEquals(color(f), firstPixel(reader.next()), "frame " + f);
                }
                assertTrue(reader.hasNext(), "the broken frame is there");
                assertEquals(message, assertThrows(CodecException.class, reader::next).getMessage());
                for (int f = 3; f < 5; f++) assertEquals(color(f), firstPixel(reader.next()), "frame " + f);
                assertFalse(reader.hasNext(), "five frames");
            }
        }

        @Test
        @DisplayName("A broken bitstream in frame 3 of 5 delivers frames 1 and 2 and throws from the next() of frame 3")
        void bitstreamFailsInPlace() throws IOException {
            final byte[] bad = solid(4, 0);
            bad[0] = 0x2E;
            failsAtThird(fiveFrames(webpChunk("ANMF", new ImageBytes().raw(anmfHeader(4, 4)).raw(webpChunk("VP8L", bad)).bytes())),
                    "(wm_err:5014) Failed to read the VP8L header due to invalid signature");
        }

        @Test
        @DisplayName("A broken ANMF header in frame 3 of 5 delivers frames 1 and 2 and throws from the next() of frame 3")
        void headerFailsInPlace() throws IOException {
            failsAtThird(fiveFrames(webpChunk("ANMF", new ImageBytes().raw(anmfHeader(8, 8)).raw(webpChunk("VP8L", solid(8, 0))).bytes())),
                    "(wm_err:5009) Failed to read ANMF due to frame outside canvas: 8x8 at (0,0) on 4x4");
        }

        @Test
        @DisplayName("A truncated chunk after frame 2 delivers frames 1 and 2 and throws from the hasNext() that reaches it")
        void walkFailsInPlace() throws IOException {
            // TWO FRAMES, THEN AN ANMF DECLARING 1000 BYTES WHERE 20 REMAIN, WHICH ENDS THE CHUNKS
            final ImageBytes chunks = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x02, 4, 4))).raw(webpChunk("ANIM", new byte[6]));
            chunks.raw(colorFrame(0)).raw(colorFrame(1)).ascii("ANMF").le32(1_000).fill(0, 20);
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(chunks.bytes()))) {
                for (int f = 0; f < 2; f++) {
                    assertTrue(reader.hasNext(), "frame " + f + " is there");
                    assertEquals(color(f), firstPixel(reader.next()), "frame " + f);
                }
                assertEquals("(wm_err:5012) Failed to read the WEBP chunk due to truncated data: ANMF declared 1000 bytes, 20 available",
                        assertThrows(CodecException.class, reader::hasNext).getMessage());
            }
        }

        @Test
        @Timeout(60)
        @DisplayName("close() while frames decode ahead ends the decoding thread with an IllegalStateException and nothing else")
        void closeWhileDecodingAhead() throws Exception {
            final byte[] file = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
            final Random random = new Random(42);
            for (int round = 0; round < 300; round++) {
                final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(file));
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                // THE DECODING THREAD LOOPS THE ANIMATION UNTIL THE CLOSE STOPS IT
                final Thread decoder = new Thread(() -> {
                    try {
                        while (true) {
                            while (reader.hasNext()) reader.next();
                            reader.reset();
                        }
                    } catch (final Throwable t) {
                        failure.set(t);
                    }
                }, "WebpCloseRace");
                decoder.start();
                spin(random.nextInt(4_000_000));
                reader.close();
                decoder.join();
                final Throwable thrown = failure.get();
                final int at = round;
                assertTrue(thrown instanceof IllegalStateException, () -> "round " + at + " ended with " + thrown);
            }
        }
    }

    @Nested
    @DisplayName("Fill budget")
    class FillBudget {

        @Test
        @DisplayName("Zero-bit fills are capped at 64 megapixels per pass, refused at the frame past the budget, and reset() starts a new budget")
        void zeroBitFills() throws IOException {
            final byte[] frame = webpChunk("ANMF", new ImageBytes().raw(anmfHeader(1_024, 1_024)).raw(webpChunk("VP8L", ZERO_BIT_FILL)).bytes());
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(animation(frame, 1_024, 65)))) {
                for (int pass = 0; pass < 2; pass++) {
                    // 64 FILLS OF 1047756 PIXELS ARE 67056384, THE 65TH TAKES THE PASS TO 68104140
                    for (int f = 0; f < 64; f++) reader.next();
                    assertTrue(reader.hasNext(), "pass " + pass + " has a 65th frame");
                    assertEquals("(wm_err:5017) Failed to decode the WEBP animation due to solid frames over the per-pass budget: 68104140 pixels (max 67108864), lower the resolution of the animation",
                            assertThrows(CodecException.class, reader::next).getMessage(), "pass " + pass);
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
            }
        }

        @Test
        @DisplayName("A VP8L-compressed ALPH plane that fills from zero bits counts against the same budget")
        void alphaPlaneFills() throws IOException {
            // A 2500x1500 KEY FRAME UNDER A 4-BYTE ALPH (HEADER 0x01: VP8L, NO FILTER) FILLING 3750000 - 820 = 3749180 PIXELS
            final byte[] still = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("7.webp"));
            final byte[] vp8 = Arrays.copyOfRange(still, 12, still.length);
            final byte[] alph = webpChunk("ALPH", new byte[] { 0x01, (byte) 0x88, (byte) 0x88, 0x08 });
            final byte[] frame = webpChunk("ANMF", new ImageBytes().raw(anmfHeader(2_500, 1_500)).raw(alph).raw(vp8).bytes());
            final ImageBytes chunks = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x12, 2_500, 1_500))).raw(webpChunk("ANIM", new byte[6]));
            for (int f = 0; f < 18; f++) chunks.raw(frame);
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(chunks.bytes()))) {
                // 17 PLANES ARE 63736060 PIXELS, THE 18TH TAKES THE PASS TO 67485240
                for (int f = 0; f < 17; f++) assertEquals(0, firstPixel(reader.next()) >>> 24, "frame " + f + " is transparent");
                assertEquals("(wm_err:5017) Failed to decode the WEBP animation due to solid frames over the per-pass budget: 67485240 pixels (max 67108864), lower the resolution of the animation",
                        assertThrows(CodecException.class, reader::next).getMessage());
            }
        }
    }

    @Nested
    @DisplayName("Unsupported features")
    class Unsupported {

        @Test
        @DisplayName("A VP8 interframe is unsupported, not malformed")
        void vp8Interframe() {
            // FRAME TAG BIT 0 SET MARKS AN INTERFRAME; THE REST IS A WELL-FORMED 1x1 KEY FRAME HEADER
            final byte[] body = { 0x01, 0, 0, (byte) 0x9D, 0x01, 0x2A, 1, 0, 1, 0 };
            assertEquals("(wm_err:5001) Failed to read the VP8 chunk due to unsupported interframes, only key frames are supported",
                    assertThrows(UnsupportedFormatException.class, () -> new WebPReader(ByteBuffer.wrap(webpChunk("VP8 ", body)))).getMessage());
        }

        @Test
        @DisplayName("A VP8L bitstream of an unknown version is unsupported, while a wrong signature is malformed")
        void vp8lVersion() {
            // THE TOP THREE BITS OF THE 32-BIT SIZE FIELD CARRY THE VERSION: 0x20 IN ITS LAST BYTE IS VERSION 1
            final byte[] version = { 0x2F, 0, 0, 0, 0x20 };
            assertEquals("(wm_err:5015) Failed to read the VP8L header due to unsupported version: 1",
                    assertThrows(UnsupportedFormatException.class, () -> new WebPReader(ByteBuffer.wrap(webpChunk("VP8L", version)))).getMessage());
            final byte[] signature = { 0x2E, 0, 0, 0, 0 };
            final CodecException e = assertThrows(CodecException.class, () -> new WebPReader(ByteBuffer.wrap(webpChunk("VP8L", signature))));
            assertFalse(e instanceof UnsupportedFormatException, "malformed input reported as unsupported: " + e.getMessage());
            assertEquals("(wm_err:5014) Failed to read the VP8L header due to invalid signature", e.getMessage());
        }
    }
}
