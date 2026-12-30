package org.watermedia.api.codecs.readers;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.ImageMetadata;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.FrameReplay;
import org.watermedia.test.support.PamImage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the GIF decoder: the three bundled animations (scanned shape, tightly packed frames and byte-identical
 * reset() replays with stable metadata), plus hand-built streams for clipping, off-canvas disposal, frames that end
 * early, partial hand-offs, stray bytes,
 * still images, delays, loop counts and the metadata records with their cap, and the frames decoded ahead (same frames
 * through next() and readAll(), errors in place, a racing close() and the decode budget).
 */
@DisplayName("GIF decoder")
public class GifTest {

    // NESTED TYPES
    @Nested
    @DisplayName("Fixture files")
    class Corpus {

        @TestFactory
        @DisplayName("Every bundled animation scans the frames it decodes and replays them byte for byte through reset()")
        Iterable<DynamicTest> resetReplays() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final String name: List.of("1.gif", "2.gif", "3.gif")) {
                tests.add(dynamicTest("GIF reset replay [" + name + "]", () -> {
                    try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(Fixtures.readAll(Fixtures.GIF_DIR.resolve(name))))) {
                        final ImageMetadata metadata = reader.metadata();
                        assertTrue(reader.duration() > 0, name + " has a positive duration");
                        final List<byte[]> first = FrameReplay.verify(reader, name);
                        assertTrue(first.size() > 1, name + " is animated");
                        assertEquals(reader.frameCount(), first.size(), "scan() and the decoder disagree on " + name);
                        assertEquals(metadata.comments(), reader.metadata().comments(), "comments changed after the replays of " + name);
                        assertEquals(metadata.values().keySet(), reader.metadata().values().keySet(), "metadata keys changed after the replays of " + name);
                    }
                }));
            }
            return tests;
        }
    }

    @Nested
    @DisplayName("Composition")
    class Composition {

        @Test
        @DisplayName("A frame hanging past the logical screen is clipped, not sheared")
        void frameOutsideCanvasIsClipped() throws IOException {
            // 4x4 SCREEN AND ONE 4x4 RED FRAME AT (2,2): ONLY ITS TOP-LEFT QUARTER LIES INSIDE THE SCREEN
            final LegacyImageData image = LegacyImageData.decode(new Gif(4, 4).frame(2, 2, 4, 4).bytes());
            assertEquals(1, image.frames().length);
            final int[] expected = new int[16];
            for (int y = 0; y < 4; y++)
                for (int x = 0; x < 4; x++) expected[y * 4 + x] = x >= 2 && y >= 2 ? 0xFFFF0000 : 0xFF000000;
            assertArrayEquals(expected, PamImage.argb(image, 0));
        }

        @Test
        @DisplayName("Disposing a frame that lies entirely outside the canvas leaves the canvas untouched")
        void offCanvasDisposal() throws IOException {
            for (final int disposal: new int[] { 2, 3 }) {
                final LegacyImageData image = LegacyImageData.decode(new Gif(2, 2).frame(0, 0, 2, 2)
                        .gce(0, disposal).frame(5, 0, 1, 1).frame(0, 0, 1, 1).bytes());
                assertEquals(3, image.frames().length, "disposal " + disposal);
                assertArrayEquals(PamImage.argb(image, 0), PamImage.argb(image, 2), "disposal " + disposal);
            }
        }

        @Test
        @DisplayName("A frame whose LZW data ends early paints only the pixels it decoded, like browsers")
        void truncatedFrameKeepsCanvas() throws IOException {
            // A RED 2x2 FRAME, THEN A 2x2 FRAME WHOSE DATA STOPS AFTER ONE BLACK PIXEL: THE OTHER THREE KEEP THE RED
            final LegacyImageData image = LegacyImageData.decode(new Gif(2, 2).gce(5, 0).frame(0, 0, 2, 2).frame(0, 0, 2, 2, 0, 1).bytes());
            assertEquals(2, image.frames().length);
            assertArrayEquals(new int[] { 0xFF000000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000 }, PamImage.argb(image, 1));
        }

        @Test
        @DisplayName("Frames that change a few rows hand off the same canvas a full repaint would")
        void partialFramesMatchFullCanvas() throws IOException {
            // DISPOSALS 2 AND 3 TOUCH ROWS OUTSIDE THE NEXT FRAME, SO THE ROWS HANDED OFF MUST INCLUDE THEIRS
            final byte[] gif = new Gif(4, 6).frame(0, 0, 4, 6)
                    .gce(5, 2).frame(1, 1, 2, 1, 1, 2)
                    .gce(5, 3).frame(0, 4, 4, 1, 0, 4)
                    .gce(5, 0).frame(3, 0, 1, 1, 0, 1)
                    .bytes();
            final LegacyImageData image = LegacyImageData.decode(gif);
            final int red = 0xFFFF0000;
            final int black = 0xFF000000;
            final int[] third = new int[24];
            Arrays.fill(third, red);
            third[5] = black; // DISPOSAL 2 OF THE SECOND FRAME CLEARED (1,1) AND (2,1) TO THE BLACK BACKGROUND
            third[6] = black;
            for (int x = 0; x < 4; x++) third[16 + x] = black;
            assertArrayEquals(third, PamImage.argb(image, 2), "the third frame paints row 4 over the disposed second frame");
            final int[] fourth = third.clone();
            for (int x = 0; x < 4; x++) fourth[16 + x] = red; // DISPOSAL 3 RESTORED ROW 4
            fourth[3] = black;
            assertArrayEquals(fourth, PamImage.argb(image, 3), "the fourth frame sees row 4 restored by disposal 3");
        }
    }

    @Nested
    @DisplayName("Stream structure")
    class Structure {

        @Test
        @DisplayName("scan() skips stray bytes exactly like the decoder and counts the same frames")
        void strayBytesAreSkipped() throws IOException {
            final byte[] gif = new Gif(2, 2).frame(0, 0, 2, 2).raw(0x00, 0x99).frame(0, 0, 2, 2).raw(0x42).frame(0, 0, 2, 2).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                assertEquals(3, reader.frameCount(), "frames scanned");
                assertEquals(3, reader.readAll().frames().length, "frames decoded");
            }
        }

        @Test
        @DisplayName("A single frame is a still image whatever delay or loop count it declares")
        void singleFrameIsStill() throws IOException {
            final byte[] gif = new Gif(2, 2).netscape(3).gce(50, 0).frame(0, 0, 2, 2).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                assertArrayEquals(new long[] { 0L }, reader.delays());
                assertEquals(0L, reader.duration());
                assertEquals(1, reader.repeat());
                assertFalse(reader.variableFrameRate(), "a still has one frame rate");
                reader.next();
                assertEquals(0L, reader.delay(), "the streamed delay agrees with the scan");
            }
            final LegacyImageData image = LegacyImageData.decode(gif);
            assertArrayEquals(new long[] { 0L }, image.delays(), "readAll() agrees with the scan");
            assertEquals(1, image.repeat());
        }

        @Test
        @DisplayName("Delays come only from graphic control extensions, apply to the next frame alone and follow the browser floor")
        void delaysOnlyFromGce() throws IOException {
            // NO GCE, A ZERO DELAY AND A 1 CS DELAY ALL PLAY AT 100 MS LIKE EVERY BROWSER RENDERS THEM; 2 CS CLEARS THE FLOOR
            final byte[] gif = new Gif(1, 1).gce(30, 0).frame(0, 0, 1, 1).frame(0, 0, 1, 1).gce(0, 0).frame(0, 0, 1, 1)
                    .gce(1, 0).frame(0, 0, 1, 1).gce(2, 0).frame(0, 0, 1, 1).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                assertArrayEquals(new long[] { 300L, 100L, 100L, 100L, 20L }, reader.delays());
                assertTrue(reader.variableFrameRate(), "the delays differ");
                assertArrayEquals(reader.delays(), reader.readAll().delays(), "scan() and the decoder disagree on delays");
            }
        }

        @Test
        @DisplayName("NETSCAPE loop count N plays N + 1 times, 0 loops forever, and the raw value reaches the metadata")
        void loopCount() throws IOException {
            for (final int[] loop: new int[][] { { 0, LegacyImageData.REPEAT_FOREVER }, { 1, 2 }, { 65_535, 65_536 } }) {
                final byte[] gif = new Gif(1, 1).netscape(loop[0]).frame(0, 0, 1, 1).frame(0, 0, 1, 1).bytes();
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                    assertEquals(loop[1], reader.repeat(), "loop count " + loop[0]);
                    assertEquals(loop[0], reader.metadata().value(CodecsAPI.METAKEY_LOOP_COUNT), "metadata of loop count " + loop[0]);
                    assertEquals(loop[1], reader.readAll().repeat(), "decoded repeat of loop count " + loop[0]);
                }
            }
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(new Gif(1, 1).frame(0, 0, 1, 1).frame(0, 0, 1, 1).bytes()))) {
                assertEquals(1, reader.repeat(), "without a looping extension the animation plays once");
                assertNull(reader.metadata().value(CodecsAPI.METAKEY_LOOP_COUNT));
            }
        }
    }

    @Nested
    @DisplayName("Metadata")
    class Metadata {

        @Test
        @DisplayName("Every comment and application extension is kept once, wherever it sits and across replays")
        void keptOnce() throws IOException {
            final byte[] early = { 1, 2, 3 };
            final byte[] late = new byte[300];
            late[299] = 9;
            final byte[] gif = new Gif(1, 1).comment("first").frame(0, 0, 1, 1).comment("second")
                    .application("WATERMDA1.0", early).frame(0, 0, 1, 1).application("WATERMDA1.0", late).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                for (int pass = 0; pass < 3; pass++) {
                    while (reader.hasNext()) reader.next();
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
                final ImageMetadata metadata = reader.metadata();
                assertEquals(List.of("first", "second"), metadata.comments());
                final Map<?, ?> extensions = assertInstanceOf(Map.class, metadata.value(CodecsAPI.GIF_METAKEY_APPLICATION_EXTENSION));
                final List<?> payloads = assertInstanceOf(List.class, extensions.get("WATERMDA1.0"));
                assertEquals(2, payloads.size(), "payloads of WATERMDA1.0");
                assertArrayEquals(early, (byte[]) payloads.get(0));
                assertArrayEquals(late, (byte[]) payloads.get(1), "a payload split over sub-blocks is joined");
            }
        }

        @Test
        @DisplayName("Comments past the record cap of 1024 are skipped instead of failing the decode")
        void recordCap() throws IOException {
            final Gif gif = new Gif(1, 1);
            for (int i = 0; i < 1_100; i++) gif.comment("c" + i);
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif.frame(0, 0, 1, 1).bytes()))) {
                assertEquals(1_024, reader.metadata().comments().size(), "comments kept");
                assertEquals("c0", reader.metadata().comments().get(0));
                assertEquals(1, reader.readAll().frames().length);
            }
        }

        @Test
        @DisplayName("An application extension without its 11-byte header names nothing and is skipped")
        void headerlessApplicationExtension() throws IOException {
            final byte[] gif = new Gif(1, 1).raw(0x21, 0xFF, 0).frame(0, 0, 1, 1).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                assertNull(reader.metadata().value(CodecsAPI.GIF_METAKEY_APPLICATION_EXTENSION));
                assertEquals(1, reader.readAll().frames().length);
            }
        }
    }

    @Nested
    @DisplayName("Frames decoded ahead")
    class Ahead {

        @Test
        @DisplayName("next() and readAll() after a reset() in the middle of a pass deliver the same frames")
        void nextMatchesReadAllAfterReset() throws IOException {
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(Fixtures.readAll(Fixtures.GIF_DIR.resolve("2.gif"))))) {
                final List<byte[]> streamed = new ArrayList<>();
                while (reader.hasNext()) streamed.add(sha(reader.next()));
                assertTrue(reader.reset(), "the GIF reader rewinds");
                // THE RESET LANDS WHILE THE FRAMES AFTER THE ELEVENTH DECODE AHEAD: THEY ARE DROPPED AND THE PASS STARTS OVER
                for (int i = 0; i < 11; i++) assertArrayEquals(streamed.get(i), sha(reader.next()), "frame " + i + " before the reset");
                assertTrue(reader.reset(), "the GIF reader rewinds in the middle of a pass");
                final LegacyImageData all = reader.readAll();
                assertEquals(streamed.size(), all.frames().length, "frames of readAll()");
                for (int i = 0; i < streamed.size(); i++) assertArrayEquals(streamed.get(i), sha(all.frames()[i]), "frame " + i + " of readAll()");
            }
        }

        @Test
        @DisplayName("A third frame that fails to locate or decode ahead still delivers the first two and throws its own error at the third next()")
        void frameErrorsSurfaceInPlace() throws IOException {
            // MINIMUM CODE SIZE 9, THEN A FIRST CODE OF 6 THAT NAMES THE FIRST ENTRY A 2-BIT DICTIONARY WOULD ADD
            final int[] badMinCode = { 0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0, 9, 1, 0, 0 };
            final int[] badFirstCode = { 0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0, 2, 1, 6, 0 };
            final Map<String, int[]> cases = Map.of(
                    "(wm_err:4725) Failed to read the LZW minimum code size due to invalid value: 9", badMinCode,
                    "(wm_err:4726) Failed to decode LZW data due to first code referencing an undefined entry: 6", badFirstCode);
            for (final Map.Entry<String, int[]> broken: cases.entrySet()) {
                final byte[] gif = new Gif(2, 2).frame(0, 0, 2, 2).frame(0, 0, 2, 2).raw(broken.getValue()).frame(0, 0, 2, 2).frame(0, 0, 2, 2).bytes();
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                    for (int i = 0; i < 2; i++) {
                        assertTrue(reader.hasNext(), "frame " + i + " is there");
                        assertEquals(0xFFFF0000, reader.next().duplicate().order(ByteOrder.LITTLE_ENDIAN).getInt(0), "frame " + i + " is red");
                    }
                    assertTrue(reader.hasNext(), "the broken frame is there");
                    assertEquals(broken.getKey(), assertThrows(CodecException.class, reader::next).getMessage());
                }
            }
        }

        @Test
        @DisplayName("A broken block walk or the frame cap found ahead throws from the hasNext() that reaches it")
        void walkErrorsSurfaceInPlace() throws IOException {
            // A GRAPHIC CONTROL EXTENSION DECLARING BLOCK SIZE 5 IN FRONT OF THE THIRD FRAME
            final byte[] gce = new Gif(2, 2).frame(0, 0, 2, 2).frame(0, 0, 2, 2).raw(0x21, 0xF9, 5, 0, 0, 0, 0, 0, 0).frame(0, 0, 2, 2).bytes();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gce))) {
                for (int i = 0; i < 2; i++) {
                    assertTrue(reader.hasNext(), "frame " + i + " is there");
                    reader.next();
                }
                assertEquals("(wm_err:4221) Failed to read the GIF graphic control extension due to invalid block size: 5 (expected 4)",
                        assertThrows(CodecException.class, reader::hasNext).getMessage());
            }

            final Gif frames = new Gif(1, 1);
            for (int i = 0; i <= Limits.MAX_FRAMES; i++) frames.frame(0, 0, 1, 1);
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(frames.bytes()))) {
                int delivered = 0;
                for (; delivered < Limits.MAX_FRAMES; delivered++) {
                    assertTrue(reader.hasNext(), "frame " + delivered + " is there");
                    reader.next();
                }
                assertEquals("(wm_err:4721) Failed to read GIF due to frame count over the limit: 4097 (max 4096)",
                        assertThrows(CodecException.class, reader::hasNext).getMessage());
            }
        }

        @Test
        @DisplayName("close() from another thread while frames decode ahead ends the reading loop with an IllegalStateException at most")
        void closeWhileDecodingAhead() throws Exception {
            final byte[] gif = Fixtures.readAll(Fixtures.GIF_DIR.resolve("3.gif"));
            final Random random = new Random(7);
            for (int round = 0; round < 300; round++) {
                final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif));
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final Thread loop = new Thread(() -> {
                    try {
                        while (reader.hasNext()) reader.next();
                    } catch (final Throwable t) {
                        failure.set(t);
                    }
                }, "GifTest-close-race");
                loop.start();
                // A PASS TAKES TENS OF MILLISECONDS, SO THE CLOSE LANDS WHILE FRAMES ARE BEING LOCATED, DECODED AND COMPOSED
                final long end = System.nanoTime() + random.nextInt(3_000_000);
                while (System.nanoTime() < end) Thread.onSpinWait();
                reader.close();
                loop.join();
                final int at = round;
                final Throwable t = failure.get();
                assertTrue(t == null || t instanceof IllegalStateException, () -> "round " + at + " ended with " + t);
            }
        }

        @Test
        @DisplayName("A frame that could break the decode budget never decodes ahead")
        void budgetBoundsTheLookahead() throws IOException {
            // TWO FRAMES OF 2^26 INDICES ON A 1x8192 SCREEN AND THE SECOND BREAKS THE BUDGET: DECODED AHEAD, IT WOULD COST A
            // SECOND 64 MiB SCRATCH ON A SHARED THREAD INSTEAD OF REUSING THE FIRST FRAME'S
            final byte[] gif = Fixtures.readAll(Fixtures.PENTEST_DIR.resolve("gif/lzw-run-overhang.gif"));
            final Map<Long, Long> before = allocated();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(gif))) {
                assertEquals("(wm_err:4731) Failed to read the GIF frame due to frames far larger than the canvas: 134217728 indices over 2 frames on a 1x8192 canvas",
                        assertThrows(CodecException.class, reader::readAll).getMessage());
            }
            long allocated = 0L;
            for (final Map.Entry<Long, Long> thread: allocated().entrySet()) allocated += thread.getValue() - before.getOrDefault(thread.getKey(), 0L);
            final long total = allocated;
            assertTrue(total < 96L << 20, () -> "the refused pass allocated " + (total >> 20) + " MiB over every thread, a frame decoded past the budget ahead");
        }

        @Test
        @DisplayName("Frames wider than the canvas never decode ahead and share one scratch, as in a serial decode")
        void wideFramesShareOneScratch() throws IOException {
            // 40 FRAMES OF 65535x256 ON A 256x256 SCREEN: A CLEAR, AN END CODE AND 1785 PADDING BYTES ADMIT A 16 MiB SCRATCH EACH.
            // DECODED AHEAD, EVERY FRAME IN FLIGHT WOULD GROW ITS OWN
            final Gif gif = new Gif(256, 256);
            for (int i = 0; i < 40; i++) {
                gif.raw(0x2C, 0, 0, 0, 0, 0xFF, 0xFF, 0, 1, 0, 2, 255, 0x2C);
                for (int b = 1; b < 255; b++) gif.raw(0);
                for (int block = 0; block < 6; block++) {
                    gif.raw(255);
                    for (int b = 0; b < 255; b++) gif.raw(0);
                }
                gif.raw(0);
            }
            final byte[] bytes = gif.bytes();
            final Map<Long, Long> before = allocated();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(bytes))) {
                assertEquals(40, reader.readAll().frames().length, "every frame decodes");
            }
            long allocated = 0L;
            for (final Map.Entry<Long, Long> thread: allocated().entrySet()) allocated += thread.getValue() - before.getOrDefault(thread.getKey(), 0L);
            final long total = allocated;
            // ONE 16 MiB SCRATCH PLUS THE 40 FRAMES readAll() KEEPS (256 KiB EACH)
            assertTrue(total < 40L << 20, () -> "the pass allocated " + (total >> 20) + " MiB over every thread, wide frames grew more than one scratch");
        }

        // SHA-256 OF A FRAME, SO KEEPING A WHOLE PASS COSTS NO FRAME COPIES
        private static byte[] sha(final ByteBuffer frame) {
            try {
                final MessageDigest sha = MessageDigest.getInstance("SHA-256");
                sha.update(frame.duplicate());
                return sha.digest();
            } catch (final NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is unavailable", e);
            }
        }

        // HEAP BYTES EACH LIVE THREAD ALLOCATED SO FAR, BY THREAD ID: THE SHARED CODEC THREADS COUNT TOO
        private static Map<Long, Long> allocated() {
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            final long[] ids = threads.getAllThreadIds();
            final long[] bytes = threads.getThreadAllocatedBytes(ids);
            final Map<Long, Long> out = new HashMap<>();
            for (int i = 0; i < ids.length; i++) if (bytes[i] >= 0) out.put(ids[i], bytes[i]);
            return out;
        }
    }

    // BUILDS GIF89a STREAMS WITH A TWO-COLOUR GLOBAL PALETTE (BLACK, RED) WHOSE FRAMES ARE ALL INDEX 1
    private static final class Gif {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Gif(final int width, final int height) {
            this.out.writeBytes("GIF89a".getBytes(StandardCharsets.US_ASCII));
            this.raw(width & 0xFF, width >> 8, height & 0xFF, height >> 8, 0x80, 0, 0);
            this.raw(0, 0, 0, 255, 0, 0);
        }

        Gif raw(final int... bytes) {
            for (final int b: bytes) this.out.write(b);
            return this;
        }

        Gif gce(final int delayCs, final int disposal) {
            return this.raw(0x21, 0xF9, 4, disposal << 2, delayCs & 0xFF, delayCs >> 8, 0, 0);
        }

        Gif netscape(final int loops) {
            return this.application("NETSCAPE2.0", new byte[] { 1, (byte) loops, (byte) (loops >> 8) });
        }

        Gif comment(final String text) {
            this.raw(0x21, 0xFE);
            this.blocks(text.getBytes(StandardCharsets.ISO_8859_1));
            return this;
        }

        Gif application(final String identifier, final byte[] payload) {
            this.raw(0x21, 0xFF, identifier.length());
            this.out.writeBytes(identifier.getBytes(StandardCharsets.ISO_8859_1));
            this.blocks(payload);
            return this;
        }

        Gif frame(final int left, final int top, final int width, final int height) {
            return this.frame(left, top, width, height, 1, width * height);
        }

        // A CLEAR CODE BEFORE EVERY 3-BIT LITERAL KEEPS THE LZW CODE SIZE FIXED. END OF INFORMATION CLOSES THE DATA AFTER
        // painted PIXELS OF THE PALETTE INDEX, SO A COUNT BELOW THE FRAME AREA IS A STREAM THAT ENDS EARLY
        Gif frame(final int left, final int top, final int width, final int height, final int index, final int painted) {
            this.raw(0x2C, left & 0xFF, left >> 8, top & 0xFF, top >> 8, width & 0xFF, width >> 8, height & 0xFF, height >> 8, 0, 2);
            final ByteArrayOutputStream lzw = new ByteArrayOutputStream();
            final int codes = painted * 2 + 1;
            long acc = 0L;
            int bits = 0;
            for (int i = 0; i < codes; i++) {
                acc |= (long) (i == codes - 1 ? 5 : (i & 1) == 0 ? 4 : index) << bits;
                bits += 3;
                while (bits >= 8) {
                    lzw.write((int) acc & 0xFF);
                    acc >>>= 8;
                    bits -= 8;
                }
            }
            if (bits > 0) lzw.write((int) acc & 0xFF);
            this.blocks(lzw.toByteArray());
            return this;
        }

        byte[] bytes() {
            this.out.write(0x3B);
            return this.out.toByteArray();
        }

        // SPLITS A PAYLOAD INTO SUB-BLOCKS OF AT MOST 255 BYTES, THEN THE TERMINATOR
        private void blocks(final byte[] payload) {
            for (int off = 0; off < payload.length; off += 255) {
                final int size = Math.min(255, payload.length - off);
                this.out.write(size);
                this.out.write(payload, off, size);
            }
            this.out.write(0);
        }
    }
}
