package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ImageReader#copyTo(ByteBuffer, long)}: copies of any age, in every layout and across {@code reset()}
 * replays, come out identical to the frame, a copy one frame old receives only what changed, and a destination that
 * cannot hold the frame or a reader with no frame yet is refused. Also verifies that a close() landing while next()
 * locates the frame fails as a state error.
 */
@DisplayName("ImageReader frame copies and closing")
public class ImageReaderTest {

    // AGES OF THE COPIES KEPT BESIDE THE STREAM: ONE FRAME BEHIND, A FEW, AND PAST THE READER'S HISTORY
    private static final int[] AGES = { 1, 2, 5, 9, 20 };

    // THE TEST CANVAS: LARGE ENOUGH THAT A ONE-PIXEL CHANGE IS CHEAPER TO COPY THAN THE WHOLE FRAME
    private static final int SIDE = 64;
    private static final int RED = 0xFFFF0000;
    private static final int BLACK = 0xFF000000;

    // UTILITY
    // A SIDE x SIDE GIF: A RED FRAME, THEN A 1x1 BLACK FRAME IN THE LAST CORNER THAT CHANGES ONE PIXEL
    private static byte[] twoFrameGif() {
        final ByteBuffer out = gif();
        frame(out, 0, 0, SIDE, SIDE, 1);
        frame(out, SIDE - 1, SIDE - 1, 1, 1, 0);
        return bytes(out.put((byte) 0x3B));
    }

    // A SIDE x SIDE GIF: A RED FRAME, A 1x1 BLACK FRAME AT (0, 0) ASKING FOR DISPOSAL 3, THEN A 1x1 BLACK FRAME IN THE LAST
    // CORNER. THE THIRD FRAME CHANGES TWO DISTANT PIXELS: (0, 0) RESTORED TO RED BY THE DISPOSAL AND THE CORNER PAINTED BLACK
    private static byte[] restoringGif() {
        final ByteBuffer out = gif();
        frame(out, 0, 0, SIDE, SIDE, 1);
        out.put(new byte[] { 0x21, (byte) 0xF9, 4, 3 << 2, 10, 0, 0, 0 }); // GCE: DISPOSAL 3, 100 MS
        frame(out, 0, 0, 1, 1, 0);
        frame(out, SIDE - 1, SIDE - 1, 1, 1, 0);
        return bytes(out.put((byte) 0x3B));
    }

    // THE HEADER AND A GLOBAL TABLE OF BLACK AND RED
    private static ByteBuffer gif() {
        return ByteBuffer.allocate(16_384).order(ByteOrder.LITTLE_ENDIAN).put("GIF89a".getBytes(StandardCharsets.US_ASCII))
                .putShort((short) SIDE).putShort((short) SIDE).put((byte) 0x80).put((byte) 0).put((byte) 0)
                .put(new byte[] { 0, 0, 0, (byte) 255, 0, 0 });
    }

    // ONE FRAME FILLED WITH A PALETTE INDEX: A CLEAR CODE BEFORE EVERY 3-BIT LITERAL KEEPS THE CODE SIZE FIXED, THEN END OF
    // INFORMATION, IN SUB-BLOCKS OF AT MOST 255 BYTES
    private static void frame(final ByteBuffer out, final int x, final int y, final int w, final int h, final int index) {
        out.put((byte) 0x2C).putShort((short) x).putShort((short) y).putShort((short) w).putShort((short) h).put((byte) 0).put((byte) 2);
        final int codes = w * h * 2 + 1;
        final byte[] lzw = new byte[(codes * 3 + 7) / 8];
        long acc = 0L;
        int bits = 0;
        int at = 0;
        for (int i = 0; i < codes; i++) {
            acc |= (long) (i == codes - 1 ? 5 : (i & 1) == 0 ? 4 : index) << bits;
            bits += 3;
            while (bits >= 8) {
                lzw[at++] = (byte) acc;
                acc >>>= 8;
                bits -= 8;
            }
        }
        if (bits > 0) lzw[at++] = (byte) acc;
        for (int from = 0; from < at; from += 255) out.put((byte) Math.min(255, at - from)).put(lzw, from, Math.min(255, at - from));
        out.put((byte) 0);
    }

    private static byte[] bytes(final ByteBuffer out) {
        final byte[] bytes = new byte[out.position()];
        out.flip().get(bytes);
        return bytes;
    }

    // BYTE OFFSET OF PIXEL (x, y) IN A BGRA FRAME OF THE TEST CANVAS
    private static int at(final int x, final int y) {
        return (y * SIDE + x) * 4;
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Copies of every age")
    class Ages {

        @ParameterizedTest(name = "{displayName}: {0}")
        @ValueSource(strings = { "gif/1.gif", "gif/3.gif", "png/1.png", "webp/animated/1.webp" })
        @DisplayName("Copies one to twenty frames old come out identical to every frame, in BGRA, RGBA and GRAY, over two passes")
        void everyAgeMatches(final String name) throws IOException {
            final byte[] bytes = Fixtures.readAll(Fixtures.RESOURCES.resolve(name));
            for (final PixelFormat format: new PixelFormat[] { PixelFormat.BGRA, PixelFormat.RGBA, PixelFormat.GRAY }) {
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(bytes), format)) {
                    final int frameBytes = reader.width() * reader.height() * (format == PixelFormat.GRAY ? 1 : 4);
                    // ONE RING OF COPIES PER AGE: FRAME n LANDS IN SLOT n % age, WHICH HELD FRAME n - age
                    final ByteBuffer[][] rings = new ByteBuffer[AGES.length][];
                    final long[][] held = new long[AGES.length][];
                    for (int a = 0; a < AGES.length; a++) {
                        rings[a] = new ByteBuffer[AGES[a]];
                        held[a] = new long[AGES[a]];
                        for (int s = 0; s < AGES[a]; s++) {
                            rings[a][s] = ByteBuffer.allocateDirect(frameBytes);
                            held[a][s] = -1L;
                        }
                    }
                    int n = 0;
                    for (int pass = 0; pass < 2; pass++) {
                        while (reader.hasNext()) {
                            final ByteBuffer frame = reader.next();
                            for (int a = 0; a < AGES.length; a++) {
                                final int slot = n % AGES[a];
                                held[a][slot] = reader.copyTo(rings[a][slot], held[a][slot]);
                                assertEquals(frame.duplicate(), rings[a][slot].duplicate(), name + " " + format + " frame " + n + " age " + AGES[a]);
                            }
                            n++;
                        }
                        assertTrue(reader.reset(), name + " rewinds");
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("Partial copies and refusals")
    class Partial {

        @Test
        @DisplayName("A copy one frame old receives only the pixels that changed")
        void onlyTheChangeIsWritten() throws IOException {
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(twoFrameGif()))) {
                final ByteBuffer copy = ByteBuffer.allocateDirect(SIDE * SIDE * 4).order(ByteOrder.LITTLE_ENDIAN);
                reader.next();
                final long first = reader.copyTo(copy, -1L);
                // A MARK FAR FROM THE CHANGED PIXEL SURVIVES ONLY IF THE SECOND COPY WRITES JUST THAT PIXEL
                copy.putInt(0, 0x12345678);
                reader.next();
                reader.copyTo(copy, first);
                assertEquals(0x12345678, copy.getInt(0), "the unchanged pixel was rewritten");
                assertEquals(BLACK, copy.getInt(at(SIDE - 1, SIDE - 1)), "the changed pixel was not copied");
            }
        }

        @Test
        @DisplayName("A copy one frame old also receives what the previous frame's disposal restored elsewhere")
        void disposalIsCopiedToo() throws IOException {
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(restoringGif()))) {
                final ByteBuffer copy = ByteBuffer.allocateDirect(SIDE * SIDE * 4).order(ByteOrder.LITTLE_ENDIAN);
                reader.next();
                reader.next();
                final long second = reader.copyTo(copy, -1L);
                assertEquals(BLACK, copy.getInt(at(0, 0)), "the second frame paints (0, 0) black");
                final ByteBuffer third = reader.next();
                reader.copyTo(copy, second);
                assertEquals(RED, copy.getInt(at(0, 0)), "the restored pixel (0, 0) was not copied");
                assertEquals(BLACK, copy.getInt(at(SIDE - 1, SIDE - 1)), "the painted corner was not copied");
                assertEquals(third.duplicate(), copy.duplicate(), "the copy differs from the third frame");
            }
        }

        @Test
        @DisplayName("A destination smaller than the frame and a reader without a frame are refused")
        void refusals() throws IOException {
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(twoFrameGif()))) {
                assertEquals("(wm_err:4157) Failed to copy the frame due to no frame read yet",
                        assertThrows(IllegalStateException.class, () -> reader.copyTo(ByteBuffer.allocateDirect(SIDE * SIDE * 4), -1L)).getMessage());
                reader.next();
                assertEquals("(wm_err:4158) Failed to copy the frame due to a destination smaller than the frame: 16383 of 16384 bytes",
                        assertThrows(IllegalArgumentException.class, () -> reader.copyTo(ByteBuffer.allocateDirect(SIDE * SIDE * 4 - 1), -1L)).getMessage());
            }
        }
    }

    @Nested
    @DisplayName("Closing")
    class Closing {

        @Test
        @DisplayName("A close() landing while next() locates the frame fails as a state error, whatever the locator answered")
        void closedWhileLocating() {
            // THE LOCATOR OF A READER WITH FRAMES AHEAD MAY ANSWER FALSE OR THROW A STORED ERROR ONCE ITS FRAMES ARE DROPPED
            for (final boolean failing: new boolean[] {false, true}) {
                final ImageReader reader = new ImageReader(ByteBuffer.allocate(0)) {
                    @Override public int width() { return 1; }
                    @Override public int height() { return 1; }
                    @Override public LegacyImageData.Scan scan() { return LegacyImageData.Scan.EMPTY; }
                    @Override protected PixelFormat decodedFormat() { return PixelFormat.BGRA; }
                    @Override protected ByteBuffer decode() { return ByteBuffer.allocateDirect(4); }

                    @Override
                    protected boolean hasMore() throws IOException {
                        this.close();
                        if (failing) throw new UnsupportedFormatException("a stored walk error");
                        return false;
                    }
                };
                final IllegalStateException refusal = assertThrows(IllegalStateException.class, reader::next, "failing locator " + failing);
                assertEquals("(wm_err:4159) Failed to read the next frame, the " + reader.name() + " reader was closed while locating it", refusal.getMessage());
                assertEquals(failing, refusal.getCause() instanceof UnsupportedFormatException, "the locator's error is the cause");
            }
        }
    }
}
