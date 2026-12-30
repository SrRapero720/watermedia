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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link Demuxer#frame(Frame)} over real image decoders: frames written over old ones of any age, in every
 * layout and across rewinds, come out identical to fresh ones, one a frame old receives only what changed, and a buffer
 * that cannot hold the picture is refused.
 */
@DisplayName("Frames written over old ones")
public class FrameReuseTest {

    // AGES OF THE FRAMES GIVEN BACK: ONE BEHIND, A FEW, AND PAST THE HISTORY OF THE DECODER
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
    @DisplayName("Frames of every age")
    class Ages {

        @ParameterizedTest(name = "{displayName}: {0}")
        @ValueSource(strings = { "gif/1.gif", "gif/3.gif", "png/1.png", "webp/animated/1.webp" })
        @DisplayName("Frames one to twenty old come out identical to fresh ones, in BGRA, RGBA and GRAY, over two passes")
        void everyAgeMatches(final String name) throws IOException {
            final byte[] bytes = Fixtures.readAll(Fixtures.RESOURCES.resolve(name));
            for (final PixelFormat format: new PixelFormat[] { PixelFormat.BGRA, PixelFormat.RGBA, PixelFormat.GRAY }) {
                final List<Integer> fresh = new ArrayList<>();
                try (final Demuxer demuxer = CodecsAPI.demuxer(bytes)) {
                    demuxer.resample(Resampler.frames(format));
                    final MediaInfo.Track track = demuxer.info().video();
                    final ByteBuffer into = ByteBuffer.allocateDirect((int) format.frameBytes(track.width(), track.height(), 8));
                    for (Frame frame; (frame = demuxer.frame(into)) != null;) fresh.add(hash(frame.pixels()));
                }
                assertTrue(fresh.size() > 1, name + " is an animation");
                for (final int age: AGES) {
                    try (final Demuxer demuxer = CodecsAPI.demuxer(bytes)) {
                        demuxer.resample(Resampler.frames(format));
                        final ArrayDeque<Frame> held = new ArrayDeque<>();
                        for (int pass = 0; pass < 2; pass++) {
                            for (int n = 0; n < fresh.size(); n++) {
                                final Frame frame = held.size() < age ? demuxer.frame() : demuxer.frame(held.remove());
                                assertEquals(fresh.get(n), hash(frame.pixels()), name + " " + format + " pass " + pass + " frame " + n + " age " + age);
                                held.add(frame);
                            }
                            assertTrue(demuxer.seek(0L), name + " rewinds");
                        }
                    }
                }
            }
        }

        private static int hash(final ByteBuffer pixels) {
            final CRC32C crc = new CRC32C();
            crc.update(pixels.duplicate());
            return (int) crc.getValue();
        }
    }

    @Nested
    @DisplayName("Partial writes and refusals")
    class Partial {

        @Test
        @DisplayName("A frame one old receives only the pixels that changed")
        void onlyTheChangeIsWritten() throws IOException {
            try (final Demuxer demuxer = CodecsAPI.demuxer(twoFrameGif())) {
                final Frame first = demuxer.frame();
                final ByteBuffer pixels = first.pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN);
                // A MARK FAR FROM THE CHANGED PIXEL SURVIVES ONLY IF THE SECOND FRAME WRITES JUST THAT PIXEL
                pixels.putInt(0, 0x12345678);
                final ByteBuffer second = demuxer.frame(first).pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(0x12345678, second.getInt(0), "the unchanged pixel was rewritten");
                assertEquals(BLACK, second.getInt(at(SIDE - 1, SIDE - 1)), "the changed pixel was not written");
            }
        }

        @Test
        @DisplayName("A frame one old also receives what the disposal of the previous one restored elsewhere")
        void disposalIsWrittenToo() throws IOException {
            try (final Demuxer demuxer = CodecsAPI.demuxer(restoringGif())) {
                demuxer.frame();
                final Frame second = demuxer.frame();
                assertEquals(BLACK, second.pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(at(0, 0)), "the second frame paints (0, 0) black");
                final ByteBuffer third = demuxer.frame(second).pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN);
                for (int y = 0; y < SIDE; y++) for (int x = 0; x < SIDE; x++)
                    assertEquals(x == SIDE - 1 && y == SIDE - 1 ? BLACK : RED, third.getInt(at(x, y)), "pixel " + x + "," + y);
            }
        }

        @Test
        @DisplayName("A buffer smaller than the picture is refused, and the memory of an old frame of the size is reused")
        void smallBuffer() throws IOException {
            try (final Demuxer demuxer = CodecsAPI.demuxer(twoFrameGif())) {
                assertThrows(IllegalArgumentException.class, () -> demuxer.frame(ByteBuffer.allocateDirect(SIDE * SIDE * 4 - 1)));
            }
            try (final Demuxer demuxer = CodecsAPI.demuxer(twoFrameGif())) {
                final Frame first = demuxer.frame();
                final ByteBuffer pixels = first.pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(RED, pixels.getInt(at(SIDE - 1, SIDE - 1)));
                demuxer.frame(first);
                assertEquals(BLACK, pixels.getInt(at(SIDE - 1, SIDE - 1)), "the second frame landed on the memory of the first");
            }
        }
    }
}
