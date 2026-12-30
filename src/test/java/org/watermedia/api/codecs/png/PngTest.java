package org.watermedia.api.codecs.png;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.PamImage;
import org.watermedia.test.support.PictureReader;
import org.watermedia.test.support.PixelDiff;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.watermedia.test.support.ImageBytes.deflate;
import static org.watermedia.test.support.ImageBytes.ihdr;
import static org.watermedia.test.support.ImageBytes.png;
import static org.watermedia.test.support.ImageBytes.pngChunk;

/**
 * Verifies the PNG decoder: every fixture under {@code src/test/resources/png} decodes into tightly packed BGRA frames
 * whose first frame equals its PAM reference under {@code png/raw} (PNG is lossless) and replays byte for byte through
 * {@link Demuxer#seek(long)}; synthetic streams cover the APNG default image and still animations, the per-pass frame
 * cap, the delay floor and the row-range hand-off, text metadata and every metadata budget, the ancillary chunk policy,
 * bKGD presentation, transparency keys, all filters with Adam7, 16-bit samples, the streaming inflate and its refusals,
 * frame data too short to inflate to its rows, the frame lookahead (order, failures ahead, close() while decoding
 * ahead), the buffers a closed reader releases and the requested layouts.
 */
@DisplayName("PNG decoder")
public class PngTest {
    private static final int RED = 0xFFFF0000;
    private static final int GREEN = 0xFF00FF00;
    private static final int BLUE = 0xFF0000FF;
    private static final int WHITE = 0xFFFFFFFF;
    // ADAM7 PASSES AS { X START, Y START, X STEP, Y STEP }
    private static final int[][] ADAM7 = { { 0, 0, 8, 8 }, { 4, 0, 8, 8 }, { 0, 4, 4, 8 }, { 2, 0, 4, 4 }, { 0, 2, 2, 4 }, { 1, 0, 2, 2 }, { 0, 1, 1, 2 } };

    // UTILITY
    // fcTL FOR A 1x1 FRAME AT THE ORIGIN WITH A 1/10 S DELAY, DISPOSE NONE AND BLEND SOURCE
    private static byte[] fctl(final int sequence) {
        return fctl(sequence, 1, 1, 0, 0, 1, 10, 0, 0);
    }

    // fcTL PAYLOAD FOR A w x h FRAME AT (x, y) WITH A num/den SECOND DELAY AND THE GIVEN DISPOSE AND BLEND OPERATIONS
    private static byte[] fctl(final int sequence, final int w, final int h, final int x, final int y, final int num, final int den,
                               final int dispose, final int blend) {
        return new ImageBytes().be32(sequence).be32(w).be32(h).be32(x).be32(y).be16(num).be16(den).u8(dispose).u8(blend).bytes();
    }

    private static byte[] actl(final int frames) {
        return pngChunk("acTL", new ImageBytes().be32(frames).be32(0).bytes());
    }

    // fdAT: THE SEQUENCE NUMBER, THEN THE DEFLATED FILTERED SCANLINES
    private static byte[] fdat(final int sequence, final int... scanlines) {
        return fdat(sequence, new ImageBytes().raw(scanlines).bytes());
    }

    private static byte[] fdat(final int sequence, final byte[] scanlines) {
        return pngChunk("fdAT", new ImageBytes().be32(sequence).raw(deflate(scanlines, 9)).bytes());
    }

    // IDAT CARRYING THE DEFLATED FILTERED SCANLINES
    private static byte[] idat(final int... scanlines) {
        return pngChunk("IDAT", deflate(new ImageBytes().raw(scanlines).bytes(), 9));
    }

    // IHDR OF AN RGBA IMAGE WITH ADAM7 INTERLACING
    private static byte[] interlacedIhdr(final int width, final int height, final int depth) {
        return pngChunk("IHDR", new ImageBytes().be32(width).be32(height).u8(depth).u8(6).raw(0, 0, 1).bytes());
    }

    // FILTER-0 SCANLINES OF A w x h RGBA8 RECTANGLE IN ONE ARGB COLOUR
    private static byte[] solidRows(final int w, final int h, final int argb) {
        final ImageBytes rows = new ImageBytes();
        for (int y = 0; y < h; y++) {
            rows.u8(0);
            for (int x = 0; x < w; x++) rows.raw(argb >> 16, argb >> 8, argb, argb >>> 24);
        }
        return rows.bytes();
    }

    // THE SCANLINES OF AN IMAGE OR OF EACH ADAM7 PASS, THE FILTER CYCLING NONE, SUB, UP, AVERAGE AND PAETH ROW BY ROW
    private static byte[] filtered(final byte[] pixels, final int w, final int h, final int bpp, final boolean adam7) {
        final ImageBytes out = new ImageBytes();
        int row = 0;
        for (final int[] pass: adam7 ? ADAM7 : new int[][] { { 0, 0, 1, 1 } }) {
            final int pw = pass[0] >= w ? 0 : (w - pass[0] + pass[2] - 1) / pass[2];
            final int ph = pass[1] >= h ? 0 : (h - pass[1] + pass[3] - 1) / pass[3];
            if (pw == 0 || ph == 0) continue;
            byte[] prior = new byte[pw * bpp];
            for (int py = 0; py < ph; py++, row++) {
                final byte[] line = new byte[pw * bpp];
                for (int px = 0; px < pw; px++)
                    System.arraycopy(pixels, ((pass[1] + py * pass[3]) * w + pass[0] + px * pass[2]) * bpp, line, px * bpp, bpp);
                final int type = row % 5;
                out.u8(type);
                for (int i = 0; i < line.length; i++) {
                    final int a = i >= bpp ? line[i - bpp] & 0xFF : 0;
                    final int b = prior[i] & 0xFF;
                    final int c = i >= bpp ? prior[i - bpp] & 0xFF : 0;
                    final int predictor = switch (type) {
                        case 1 -> a;
                        case 2 -> b;
                        case 3 -> (a + b) >> 1;
                        case 4 -> paeth(a, b, c);
                        default -> 0;
                    };
                    out.u8(line[i] - predictor);
                }
                prior = line;
            }
        }
        return out.bytes();
    }

    // THE PAETH PREDICTOR AS THE SPECIFICATION WRITES IT, TIES GOING TO a, THEN b
    private static int paeth(final int a, final int b, final int c) {
        final int p = a + b - c;
        final int pa = Math.abs(p - a);
        final int pb = Math.abs(p - b);
        final int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        return pb <= pc ? b : c;
    }

    // THE ARGB PIXELS OF A FRAME BUFFER IN BGRA
    private static int[] argb(final ByteBuffer frame) {
        final int[] out = new int[frame.remaining() / 4];
        frame.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(out);
        return out;
    }

    // iTXt CARRYING AN UNCOMPRESSED XMP PACKET
    private static byte[] xmp(final String packet) {
        return pngChunk("iTXt", new ImageBytes().ascii("XML:com.adobe.xmp").raw(0, 0, 0, 0, 0).raw(packet.getBytes(StandardCharsets.UTF_8)).bytes());
    }

    // HEAP BYTES THE CALLING THREAD AND THE ONES THAT DECODE AHEAD FOR IT ALLOCATE WHILE THE STEP RUNS
    private static long allocated(final Step step) throws IOException {
        final long before = allocated();
        step.run();
        return allocated() - before;
    }

    // HEAP BYTES THE CALLING THREAD AND EVERY Codec-Lookahead THREAD ALLOCATED SO FAR; THOSE THREADS NEVER END
    private static long allocated() {
        final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long total = threads.getCurrentThreadAllocatedBytes();
        for (final ThreadInfo thread: threads.getThreadInfo(threads.getAllThreadIds()))
            if (thread != null && thread.getThreadName().startsWith("Codec-Lookahead")) total += Math.max(0L, threads.getThreadAllocatedBytes(thread.getThreadId()));
        return total;
    }

    private static byte[] latin1(final String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    // NESTED TYPES
    // A DECODE STEP MEASURED BY allocated()
    @FunctionalInterface
    private interface Step {
        void run() throws IOException;
    }

    @Nested
    @DisplayName("Fixture files")
    class Corpus {

        @TestFactory
        @DisplayName("Every fixture decodes natively to tightly packed BGRA frames whose first one equals its PAM reference")
        Iterable<DynamicTest> referenceMatch() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Path imageFile: this.fixtures()) {
                final String name = imageFile.getFileName().toString();
                tests.add(dynamicTest("PNG decode and match [" + name + "]", () -> {
                    final ImageData decoded = CodecsAPI.decode(Fixtures.readAll(imageFile));
                    assertEquals(PixelFormat.BGRA, decoded.format(), name + " decodes natively to BGRA");
                    for (int i = 0; i < decoded.frames().size(); i++)
                        assertEquals(decoded.width() * decoded.height() * 4, decoded.frames().get(i).pixels().remaining(), "frame " + i + " bytes of " + name);

                    final Path pamPath = Fixtures.PNG_DIR.resolve("raw").resolve(name.replace(".png", ".pam"));
                    assertTrue(Files.exists(pamPath), "reference " + pamPath.toAbsolutePath() + " is missing: generate it with src/test/tools/GeneratePngReference.java");
                    final PamImage reference = PamImage.read(pamPath);
                    assertEquals(reference.width(), decoded.width(), name + " width");
                    assertEquals(reference.height(), decoded.height(), name + " height");
                    final PixelDiff diff = reference.diff(decoded.frames().get(0).pixels(), 0);
                    assertEquals(0, diff.maxDiff(), String.format(Locale.ROOT, "%s differs from its reference: max diff %d, %d values differ (%.2f%%)",
                            name, diff.maxDiff(), diff.valuesAboveSmall(), diff.percentAboveSmall()));
                }));
            }
            return tests;
        }

        @TestFactory
        @DisplayName("Every fixture, static or animated, replays byte for byte through reset()")
        Iterable<DynamicTest> resetReplays() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Path imageFile: this.fixtures()) {
                final String name = imageFile.getFileName().toString();
                tests.add(dynamicTest("PNG reset replay [" + name + "]", () -> {
                    try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(Fixtures.readAll(imageFile)))) {
                        PictureReader.verify(reader, name);
                    }
                }));
            }
            return tests;
        }

        private List<Path> fixtures() {
            try (final Stream<Path> entries = Files.list(Fixtures.PNG_DIR)) {
                final List<Path> images = entries.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png")).sorted().toList();
                assertFalse(images.isEmpty(), "no PNG fixtures under " + Fixtures.PNG_DIR);
                return images;
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to list the PNG fixtures", e);
            }
        }
    }

    @Nested
    @DisplayName("Animation")
    class Animation {

        @Test
        @DisplayName("An APNG default image ahead of the first fcTL is not a frame")
        void defaultImageIsNotAFrame() throws IOException {
            // 1x1 RGBA: A RED DEFAULT IMAGE, THEN TWO ANIMATION FRAMES, GREEN AND BLUE, OF 100 MS EACH
            final ImageData image = CodecsAPI.decode(png(ihdr(1, 1, 8, 6),
                    actl(2),
                    idat(0, 255, 0, 0, 255),
                    pngChunk("fcTL", fctl(0)), fdat(1, 0, 0, 255, 0, 255),
                    pngChunk("fcTL", fctl(2)), fdat(3, 0, 0, 0, 255, 255)));
            assertEquals(2, image.frames().size(), "the default image is not part of the animation");
            assertArrayEquals(new long[] { 100L, 100L }, PictureReader.delays(image));
            assertEquals(ImageData.REPEAT_FOREVER, image.repeat());
            assertEquals(0xFF00FF00, PamImage.argb(image, 0)[0], "the first frame is the green animation frame, not the red default image");
            assertEquals(0xFF0000FF, PamImage.argb(image, 1)[0], "the second frame is the blue one");
        }

        @Test
        @DisplayName("A one-frame animation is a still image whatever its fcTL delay or loop count declare")
        void singleFrameIsStill() throws IOException {
            final byte[] bytes = png(ihdr(1, 1, 8, 6),
                    pngChunk("acTL", new ImageBytes().be32(1).be32(3).bytes()),
                    pngChunk("fcTL", fctl(0)), idat(0, 255, 0, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                assertArrayEquals(new long[] { 0L }, reader.delays());
                assertEquals(0L, reader.duration());
                assertEquals(1, reader.repeat());
                reader.next();
                assertEquals(0L, reader.delay(), "the streamed delay agrees with the scan");
            }
            assertArrayEquals(new long[] { 0L }, PictureReader.delays(CodecsAPI.decode(bytes)), "readAll() agrees with the scan");
        }

        @Test
        @DisplayName("A one-frame animation still skips its default image, and compressed text obeys its 4 MiB budget")
        void singleFrameDefaultImageAndTextBudget() throws IOException {
            // THREE zTXt CHUNKS OF 2 MiB EACH: THE 4 MiB TEXT BUDGET KEEPS TWO AND SKIPS THE THIRD WITHOUT FAILING
            final byte[] ztxt = new ImageBytes().ascii("Comment").u8(0).u8(0).raw(deflate(new byte[2 << 20], 9)).bytes();
            final byte[] bytes = png(ihdr(1, 1, 8, 6),
                    pngChunk("acTL", new ImageBytes().be32(1).be32(0).bytes()),
                    pngChunk("zTXt", ztxt), pngChunk("zTXt", ztxt), pngChunk("zTXt", ztxt),
                    idat(0, 255, 0, 0, 255),
                    pngChunk("fcTL", fctl(0)), fdat(1, 0, 0, 255, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                assertEquals(1, reader.frameCount(), "frames scanned");
                final ImageData image = reader.readAll();
                assertEquals(1, image.frames().size(), "the default image is not a frame even with one fcTL");
                assertEquals(0xFF00FF00, PamImage.argb(image, 0)[0], "the frame is the green fdAT one");
                final Map<?, ?> texts = assertInstanceOf(Map.class, reader.metadata().value(MediaMetadata.PNG_METAKEY_COMPRESSED_TEXT));
                assertEquals(2, assertInstanceOf(List.class, texts.get("Comment")).size(), "the third 2 MiB text exceeds the budget and is skipped");
            }
        }

        @Test
        @DisplayName("An APNG pass decodes at most 4096 frames, refuses the next one and counts again after reset()")
        void frameCap() throws IOException {
            // 4100 FRAMES OF 64 BYTES EACH: FAR BELOW ANY BYTE BUDGET, SO ONLY THE FRAME CAP STOPS THEM
            final byte[] frame = fdat(1, 0, 0, 255, 0, 255);
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 6)).raw(actl(4_100)).raw(pngChunk("fcTL", fctl(0))).raw(idat(0, 255, 0, 0, 255));
            for (int i = 1; i < 4_100; i++) chunks.raw(pngChunk("fcTL", fctl(i))).raw(frame);
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.bytes())))) {
                assertEquals(4_097, reader.frameCount(), "the scan stops counting one frame past the cap");
                for (int pass = 0; pass < 2; pass++) {
                    for (int i = 0; i < 4_096; i++) reader.next();
                    final CodecException refusal = assertThrows(CodecException.class, reader::next, "frame 4097 of pass " + pass);
                    assertEquals("(wm_err:5606) Failed to decode the APNG frame due to frame count over the limit: 4097 (max 4096)", refusal.getMessage());
                    assertTrue(reader.reset(), "the cap bounds one pass, so a looping playback rewinds");
                }
            }
        }

        @Test
        @DisplayName("APNG delays of 10 ms or less play at the 100 ms browser floor, in the scan and per frame")
        void delayFloor() throws IOException {
            // DELAYS OF 0, 10 AND 20 MS
            final byte[] bytes = png(ihdr(1, 1, 8, 6), actl(3),
                    pngChunk("fcTL", fctl(0, 1, 1, 0, 0, 0, 100, 0, 0)), idat(0, 255, 0, 0, 255),
                    pngChunk("fcTL", fctl(1, 1, 1, 0, 0, 1, 100, 0, 0)), fdat(2, 0, 0, 255, 0, 255),
                    pngChunk("fcTL", fctl(3, 1, 1, 0, 0, 2, 100, 0, 0)), fdat(4, 0, 0, 0, 255, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                assertArrayEquals(new long[] { 100L, 100L, 20L }, reader.delays(), "scanned delays");
                assertEquals(220L, reader.duration());
                for (final long expected: new long[] { 100L, 100L, 20L }) {
                    reader.next();
                    assertEquals(expected, reader.delay(), "streamed delay");
                }
            }
        }

        @Test
        @DisplayName("Each hand-off refreshes the frame rows and the rows the previous disposal changed, and a replay all rows")
        void rowRangeHandOff() throws IOException {
            // 4x3 RED OVER A TRANSPARENT 4x4 CANVAS, A GREEN PIXEL DISPOSED TO BACKGROUND, A BLUE ONE RESTORED TO PREVIOUS
            // AND A WHITE ONE BLENDED OVER ON THE LAST ROW: THE BACKGROUND AT (1,1) SITS ON A ROW THE BLUE FRAME NEVER
            // DRAWS, AND THE WHITE PIXEL AT (2,3) LIES OUTSIDE THE FIRST FRAME, SO A REPLAY MUST HAND OFF EVERY ROW AGAIN
            final byte[] bytes = png(ihdr(4, 4, 8, 6), actl(4),
                    pngChunk("fcTL", fctl(0, 4, 3, 0, 0, 1, 10, 0, 0)), pngChunk("IDAT", deflate(solidRows(4, 3, RED), 9)),
                    pngChunk("fcTL", fctl(1, 1, 1, 1, 1, 1, 10, 1, 0)), fdat(2, solidRows(1, 1, GREEN)),
                    pngChunk("fcTL", fctl(3, 1, 1, 3, 3, 1, 10, 2, 0)), fdat(4, solidRows(1, 1, BLUE)),
                    pngChunk("fcTL", fctl(5, 1, 1, 2, 3, 1, 10, 0, 1)), fdat(6, solidRows(1, 1, WHITE)));
            final int[][] expected = new int[4][16];
            for (final int[] frame: expected) Arrays.fill(frame, 0, 12, RED);
            expected[1][5] = GREEN;
            expected[2][5] = 0;
            expected[2][15] = BLUE;
            expected[3][5] = 0;
            expected[3][14] = WHITE;
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                for (int pass = 0; pass < 2; pass++) {
                    for (int f = 0; f < 4; f++) assertArrayEquals(expected[f], argb(reader.next()), "pass " + pass + " frame " + f);
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
            }
        }

        @Test
        @DisplayName("Tiny frames on a large canvas decode without a canvas-sized frame buffer")
        void frameBufferFollowsTheFrame() throws IOException {
            // A 2048x2048 CANVAS COSTS 16 MiB OF HEAP, ALLOCATED BY THE FIRST FRAME: A CANVAS-SIZED FRAME BUFFER WOULD DOUBLE IT
            final long canvas = 2_048L * 2_048 * 4;
            final ImageBytes chunks = new ImageBytes().raw(ihdr(2_048, 2_048, 8, 6)).raw(actl(8)).raw(pngChunk("fcTL", fctl(0))).raw(idat(0, 255, 0, 0, 255));
            for (int i = 1; i < 8; i++) chunks.raw(pngChunk("fcTL", fctl(2 * i - 1, 1, 1, i, i, 1, 10, 1, 1))).raw(fdat(2 * i, 0, 0, 255, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.bytes())))) {
                final long bytes = allocated(() -> {
                    while (reader.hasNext()) reader.next();
                }) - canvas;
                assertTrue(bytes < 4L << 20, () -> "eight 1x1 frames allocated " + bytes + " bytes beyond the canvas");
            }
        }

        @Test
        @DisplayName("A tRNS met between APNG frames leaves the transparency of later frames alone")
        void lateTransparencyIgnored() throws IOException {
            // 16-BIT GREY 0x1200 IN BOTH FRAMES, WITH A tRNS KEYED ON IT ONLY AFTER THE FIRST IDAT
            final ImageData image = CodecsAPI.decode(png(ihdr(1, 1, 16, 0), actl(2),
                    pngChunk("fcTL", fctl(0)), idat(0, 0x12, 0x00),
                    pngChunk("tRNS", new byte[] { 0x12, 0x00 }),
                    pngChunk("fcTL", fctl(1)), fdat(2, 0, 0x12, 0x00)));
            assertEquals(0xFF121212, PamImage.argb(image, 0)[0], "the first frame is opaque");
            assertEquals(0xFF121212, PamImage.argb(image, 1)[0], "the misplaced tRNS keyed the second frame");
        }
    }

    @Nested
    @DisplayName("Metadata and chunks")
    class MetadataAndChunks {

        @Test
        @DisplayName("tEXt entries are normalized into the title and authors and kept in the generic map")
        void textNormalization() throws IOException {
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(ihdr(1, 1, 8, 0),
                    pngChunk("tEXt", latin1("Title\0WaterMedia")), pngChunk("tEXt", latin1("Author\0J-RAP")), idat(0, 0))))) {
                final MediaMetadata metadata = reader.metadata();
                assertEquals("WaterMedia", metadata.title());
                assertEquals(List.of("J-RAP"), metadata.authors());
                assertNull(metadata.description(), "no Description keyword");
                final Map<?, ?> text = assertInstanceOf(Map.class, metadata.value(MediaMetadata.PNG_METAKEY_TEXT));
                assertEquals(Map.of("Title", List.of("WaterMedia"), "Author", List.of("J-RAP")), text, "the raw tEXt entries");
            }
        }

        @Test
        @DisplayName("Metadata between frames is known from the start, once however many replays, and read-only")
        void metadataIsStableAcrossReplays() throws IOException {
            final byte[] bytes = png(ihdr(1, 1, 8, 6),
                    pngChunk("acTL", new ImageBytes().be32(2).be32(1).bytes()),
                    pngChunk("fcTL", fctl(0)), idat(0, 255, 0, 0, 255),
                    pngChunk("tEXt", latin1("Comment\0between frames")),
                    pngChunk("fcTL", fctl(1)), fdat(2, 0, 0, 255, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                final MediaMetadata early = reader.metadata();
                for (int pass = 0; pass < 3; pass++) {
                    while (reader.hasNext()) reader.next();
                    assertEquals(List.of("between frames"), reader.metadata().comments(), "pass " + pass);
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
                assertEquals(List.of("between frames"), early.comments(), "it is known from the start");
                assertEquals(1, reader.repeat(), "one declared play");
                assertThrows(UnsupportedOperationException.class, () -> reader.metadata().comment("x"), "snapshots are read-only");
            }
        }

        @Test
        @DisplayName("Malformed ancillary chunks are skipped and an unknown critical chunk is unsupported")
        void ancillaryPolicy() throws IOException {
            final byte[] bytes = png(ihdr(1, 1, 8, 6),
                    pngChunk("tEXt", new byte[] { 0, 'x' }), // EMPTY KEYWORD
                    pngChunk("gAMA", new byte[] { 0, 1, (byte) 0x86, (byte) 0xA0 }), // 100000 = GAMMA 1.0
                    pngChunk("tIME", new byte[] { 7, (byte) 0xE9, 10, 18, 12, 30, 45 }),
                    pngChunk("sRGB", new byte[] { 1 }),
                    idat(0, 255, 0, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                final MediaMetadata metadata = reader.metadata();
                assertNull(metadata.value(MediaMetadata.PNG_METAKEY_TEXT), "the malformed tEXt is skipped");
                assertEquals(1.0, metadata.value(MediaMetadata.PNG_METAKEY_GAMMA));
                assertEquals(LocalDateTime.of(2025, 10, 18, 12, 30, 45), metadata.value(MediaMetadata.PNG_METAKEY_LAST_MODIFIED_TIME));
                assertEquals(1, metadata.value(MediaMetadata.PNG_METAKEY_SRGB));
                assertTrue(reader.hasNext(), "a skipped chunk never fails the decode");
            }

            final ByteBuffer source = ByteBuffer.wrap(png(ihdr(1, 1, 8, 6), pngChunk("ZZZZ", new byte[] { 1 }), idat(0, 255, 0, 0, 255)));
            assertThrows(UnsupportedFormatException.class, () -> PictureReader.open(source));
            assertEquals(0, source.position(), "a refused body leaves the buffer where it was");
        }

        @Test
        @DisplayName("A chunk type outside A-Z and a-z is refused before it reaches a message, a log or a metadata key")
        void chunkTypeBytes() {
            // 0x0A READS AS A CRITICAL TYPE AND WOULD PUT A LINE BREAK IN THE UNSUPPORTED-CHUNK MESSAGE
            final ByteBuffer source = ByteBuffer.wrap(png(ihdr(1, 1, 8, 6), pngChunk("\nABC", new byte[] { 1 }), idat(0, 255, 0, 0, 255)));
            assertEquals("(wm_err:4449) Failed to read the chunk due to invalid type bytes: 0x0A414243",
                    assertThrows(CodecException.class, () -> PictureReader.open(source)).getMessage());
        }

        @Test
        @DisplayName("A tIME on a leap second keeps the timestamp at 59 seconds instead of dropping it")
        void leapSecond() throws IOException {
            // 2025-06-30 23:59:60 UTC
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(ihdr(1, 1, 8, 0),
                    pngChunk("tIME", new byte[] { 0x07, (byte) 0xE9, 6, 30, 23, 59, 60 }), idat(0, 0))))) {
                assertEquals(LocalDateTime.of(2025, 6, 30, 23, 59, 59), reader.metadata().value(MediaMetadata.PNG_METAKEY_LAST_MODIFIED_TIME));
            }
        }

        @Test
        @DisplayName("zTXt chunks past the 256-entry text cap are skipped, never retained as unknown chunks")
        void textEntryCap() throws IOException {
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 260; i++) chunks.raw(pngChunk("zTXt", new ImageBytes().ascii("Comment").u8(0).u8(0).raw(deflate(latin1("note " + i), 9)).bytes()));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.raw(idat(0, 0)).bytes())))) {
                final MediaMetadata metadata = reader.metadata();
                assertNull(metadata.value(MediaMetadata.PNG_METAKEY_ANCILLARY_CHUNK), "zTXt past the cap came back as unknown chunks");
                final Map<?, ?> texts = assertInstanceOf(Map.class, metadata.value(MediaMetadata.PNG_METAKEY_COMPRESSED_TEXT));
                assertEquals(256, assertInstanceOf(List.class, texts.get("Comment")).size());
            }
        }

        @Test
        @DisplayName("sPLT chunks are charged to the ancillary budget at their expanded size before they are parsed")
        void suggestedPaletteBudget() throws IOException {
            // 250 000 ENTRIES OF 6 BYTES EXPAND TO 5 MILLION BYTES OF INTS, PAST THE 4 MiB BUDGET
            final byte[] big = png(ihdr(1, 1, 8, 0), pngChunk("sPLT", new ImageBytes().ascii("big").u8(0).u8(8).fill(7, 6 * 250_000).bytes()), idat(0, 0));
            final PictureReader[] opened = new PictureReader[1];
            final long bytes = allocated(() -> opened[0] = PictureReader.open(ByteBuffer.wrap(big)));
            try (final PictureReader reader = opened[0]) {
                assertNull(reader.metadata().value(MediaMetadata.PNG_METAKEY_SUGGESTED_PALETTES), "the over-budget palette was kept");
                assertTrue(bytes < 6L << 20, () -> "skipping a 1.5 MB sPLT allocated " + bytes + " bytes");
            }

            // A HUNDRED TINY PALETTES: EACH ONE COUNTS AS A RETAINED CHUNK, SO ONLY 64 STAY
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 100; i++) chunks.raw(pngChunk("sPLT", new ImageBytes().ascii("p" + i).u8(0).u8(8).raw(1, 2, 3, 4, 0, 5).bytes()));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.raw(idat(0, 0)).bytes())))) {
                assertEquals(64, assertInstanceOf(Map.class, reader.metadata().value(MediaMetadata.PNG_METAKEY_SUGGESTED_PALETTES)).size());
            }
        }

        @Test
        @DisplayName("eXIf is charged to the ancillary budget, so it is skipped once unknown chunks spent it")
        void exifBudget() throws IOException {
            final byte[] exif = pngChunk("eXIf", new byte[] { 'M', 'M', 0, 42, 0, 0, 0, 8 });
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(ihdr(1, 1, 8, 0), exif, idat(0, 0))))) {
                assertArrayEquals(new byte[] { 'M', 'M', 0, 42, 0, 0, 0, 8 }, (byte[]) reader.metadata().value(MediaMetadata.METAKEY_EXIF));
            }
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 64; i++) chunks.raw(pngChunk("prVt", new byte[] { 1 }));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.raw(exif).raw(idat(0, 0)).bytes())))) {
                assertNull(reader.metadata().value(MediaMetadata.METAKEY_EXIF), "the eXIf past the 64 retained chunks was kept");
            }
        }

        @Test
        @DisplayName("Failed zTXt inflations spend the text budget, so a run of zlib bombs inflates only twice")
        void textBombsSpendTheBudget() throws IOException {
            // EACH CHUNK INFLATES PAST THE 2 MiB CEILING: THE FIRST TWO SPEND THE 4 MiB BUDGET, THE REST NEVER INFLATE
            final byte[] bomb = pngChunk("zTXt", new ImageBytes().ascii("Comment").u8(0).u8(0).raw(deflate(new byte[(2 << 20) + 4_096], 9)).bytes());
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 20; i++) chunks.raw(bomb);
            final byte[] bytes = png(chunks.raw(idat(0, 0)).bytes());
            final long allocated = allocated(() -> PictureReader.open(ByteBuffer.wrap(bytes)).close());
            assertTrue(allocated < 24L << 20, () -> "twenty zTXt bombs allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("Compressed text that inflates to blank is still charged, so it cannot inflate the budget over and over")
        void blankTextSpendsTheBudget() throws IOException {
            // EACH zTXt INFLATES TO 1 MiB OF SPACES, DROPPED AS BLANK: THE FIRST FOUR SPEND THE 4 MiB BUDGET, THE REST NEVER INFLATE
            final byte[] blank = pngChunk("zTXt", new ImageBytes().ascii("Comment").u8(0).u8(0).raw(deflate(latin1(" ".repeat(1 << 20)), 9)).bytes());
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 64; i++) chunks.raw(blank);
            final byte[] bytes = png(chunks.raw(idat(0, 0)).bytes());
            final long allocated = allocated(() -> PictureReader.open(ByteBuffer.wrap(bytes)).close());
            assertTrue(allocated < 48L << 20, () -> "sixty-four blank zTXt allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("Only the first iCCP inflates: later profiles are skipped, bombs included")
        void firstProfileOnly() throws IOException {
            final byte[] first = pngChunk("iCCP", new ImageBytes().ascii("one").u8(0).u8(0).raw(deflate(latin1("first"), 9)).bytes());
            final byte[] second = pngChunk("iCCP", new ImageBytes().ascii("two").u8(0).u8(0).raw(deflate(latin1("second"), 9)).bytes());
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(ihdr(1, 1, 8, 0), first, second, idat(0, 0))))) {
                assertArrayEquals(latin1("first"), (byte[]) reader.metadata().value(MediaMetadata.METAKEY_ICC_PROFILE));
            }

            // FOUR PROFILES PAST THE 16 MiB CEILING: ONE FAILED INFLATE GROWS ABOUT 64 MiB OF BUFFERS, AND ONLY THE FIRST RUNS
            final byte[] bomb = pngChunk("iCCP", new ImageBytes().ascii("bomb").u8(0).u8(0).raw(deflate(new byte[(16 << 20) + 1], 9)).bytes());
            final byte[] bombs = png(ihdr(1, 1, 8, 0), bomb, bomb, bomb, bomb, idat(0, 0));
            final long allocated = allocated(() -> PictureReader.open(ByteBuffer.wrap(bombs)).close());
            assertTrue(allocated < 100L << 20, () -> "four iCCP bombs allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("XMP packets count against the text entry and byte caps before they are parsed")
        void xmpCountsAsText() throws IOException {
            // 256 PACKETS SPEND EVERY TEXT ENTRY, SO A tEXt AFTER THEM IS SKIPPED
            final ImageBytes many = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 256; i++) many.raw(xmp("<x:xmpmeta/>"));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(many.raw(pngChunk("tEXt", latin1("Comment\0late"))).raw(idat(0, 0)).bytes())))) {
                assertInstanceOf(byte[].class, reader.metadata().value(MediaMetadata.METAKEY_XMP), "a packet within the budget is published");
                assertNull(reader.metadata().value(MediaMetadata.PNG_METAKEY_TEXT), "the packets did not count as text entries");
            }
            // FIVE PACKETS OF 1 MiB: THE 4 MiB TEXT BUDGET PUBLISHES THE FOURTH AND SKIPS THE FIFTH UNREAD
            final ImageBytes big = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 1; i <= 5; i++) big.raw(xmp(i + " ".repeat((1 << 20) - 1)));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(big.raw(idat(0, 0)).bytes())))) {
                assertEquals('4', ((byte[]) reader.metadata().value(MediaMetadata.METAKEY_XMP))[0], "the packet past the 4 MiB text budget was parsed");
            }
        }

        @Test
        @DisplayName("A bKGD after the image data is ignored instead of indexing past the palette")
        void lateBackgroundIgnored() throws IOException {
            // INDEXED 1x1 WITH A ONE-ENTRY RED PALETTE, THEN A bKGD NAMING INDEX 200 AFTER THE IDAT
            final byte[] bytes = png(ihdr(1, 1, 8, 3), pngChunk("PLTE", new byte[] { (byte) 255, 0, 0 }), idat(0, 0),
                    pngChunk("bKGD", new byte[] { (byte) 200 }));
            final boolean previous = WaterMediaConfig.codecs.png.useBKGDChunk;
            try {
                WaterMediaConfig.codecs.png.useBKGDChunk = true;
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                    assertEquals(RED, PamImage.argb(reader.readAll(), 0)[0]);
                    assertTrue(reader.reset(), "a replay repaints the canvas without the late bKGD");
                    assertEquals(RED, PamImage.argb(reader.readAll(), 0)[0]);
                }
            } finally {
                WaterMediaConfig.codecs.png.useBKGDChunk = previous;
            }
        }
    }

    @Nested
    @DisplayName("Streaming inflate")
    class Streaming {

        @Test
        @DisplayName("A still image inflates without frame-sized scratch: no payload copy, no whole filtered image")
        void noFrameSizedScratch() throws IOException {
            // 1024x1024 RGB NOISE: 3 MiB OF FILTERED DATA IN 64 KiB IDATs THAT BARELY COMPRESS
            final Random random = new Random(1_024);
            final byte[] rows = new byte[1_024 * (1 + 1_024 * 3)];
            random.nextBytes(rows);
            for (int y = 0; y < 1_024; y++) rows[y * (1 + 1_024 * 3)] = 0;
            final byte[] stream = deflate(rows, 1);
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1_024, 1_024, 8, 2));
            for (int i = 0; i < stream.length; i += 1 << 16) chunks.raw(pngChunk("IDAT", Arrays.copyOfRange(stream, i, Math.min(stream.length, i + (1 << 16)))));
            // THE 4 MiB CANVAS ITSELF IS ALLOCATED BY THE FIRST FRAME, SO IT IS NOT SCRATCH
            final long canvas = 1_024L * 1_024 * 4;
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.bytes())))) {
                final long bytes = allocated(reader::readAll) - canvas;
                assertTrue(bytes < 1L << 20, () -> "decoding 3 MiB of image data allocated " + bytes + " bytes beyond the canvas");
            }
        }

        @Test
        @DisplayName("The APNG default image is stepped over without copying or inflating it")
        void defaultImageNeverInflated() throws IOException {
            // 4 MiB OF NOISE AS THE DEFAULT IMAGE: INFLATING IT WOULD FAIL, COPYING IT WOULD SHOW IN THE ALLOCATIONS
            final byte[] noise = new byte[4 << 20];
            new Random(4).nextBytes(noise);
            final byte[] bytes = png(ihdr(1, 1, 8, 6), actl(1), pngChunk("IDAT", noise), pngChunk("fcTL", fctl(0)), fdat(1, 0, 0, 255, 0, 255));
            final PictureReader[] opened = new PictureReader[1];
            final long allocated = allocated(() -> opened[0] = PictureReader.open(ByteBuffer.wrap(bytes)));
            try (final PictureReader reader = opened[0]) {
                assertTrue(allocated < 1L << 20, () -> "skipping a 4 MiB default image allocated " + allocated + " bytes");
                assertEquals(GREEN, PamImage.argb(reader.readAll(), 0)[0], "the animation frame still decodes");
            }
        }

        @Test
        @DisplayName("A frame made only of empty IDAT chunks is refused as missing data without retaining them")
        void emptyDataChunks() throws IOException {
            final byte[] empty = pngChunk("IDAT", new byte[0]);
            final ImageBytes chunks = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 200_000; i++) chunks.raw(empty);
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(chunks.bytes())))) {
                final long bytes = allocated(() -> assertEquals("(wm_err:5608) Failed to decode the PNG frame due to missing compressed data",
                        assertThrows(CodecException.class, reader::readAll).getMessage()));
                assertTrue(bytes < 2L << 20, () -> "200 000 empty IDAT chunks allocated " + bytes + " bytes");
            }
        }

        @Test
        @DisplayName("A zlib stream split into one-byte IDAT chunks decodes like a single chunk")
        void oneByteChunks() throws IOException {
            final Random random = new Random(64);
            final byte[] pixels = new byte[64 * 64 * 4];
            random.nextBytes(pixels);
            final byte[] stream = deflate(filtered(pixels, 64, 64, 4, false), 6);
            final ImageBytes chunks = new ImageBytes().raw(ihdr(64, 64, 8, 6));
            for (final byte b: stream) chunks.raw(pngChunk("IDAT", new byte[] { b }));
            final int[] decoded = PamImage.argb(CodecsAPI.decode(png(chunks.bytes())), 0);
            for (int i = 0; i < decoded.length; i++)
                assertEquals(((pixels[i * 4 + 3] & 0xFF) << 24) | ((pixels[i * 4] & 0xFF) << 16) | ((pixels[i * 4 + 1] & 0xFF) << 8) | (pixels[i * 4 + 2] & 0xFF), decoded[i], "pixel " + i);
        }

        @Test
        @DisplayName("A corrupted CRC on a later IDAT fails the decode unless corrupted data is tolerated")
        void laterChunkCrc() throws IOException {
            final byte[] stream = deflate(solidRows(8, 8, RED), 9);
            final byte[] tail = pngChunk("IDAT", Arrays.copyOfRange(stream, stream.length / 2, stream.length));
            tail[tail.length - 1] ^= 1;
            final byte[] bytes = png(ihdr(8, 8, 8, 6), pngChunk("IDAT", Arrays.copyOf(stream, stream.length / 2)), tail);
            assertEquals("(wm_err:5624) Failed to read the chunk due to CRC mismatch, data corrupted: IDAT",
                    assertThrows(CodecException.class, () -> CodecsAPI.decode(bytes)).getMessage());
            final boolean previous = WaterMediaConfig.codecs.png.failOnCorruptedData;
            try {
                WaterMediaConfig.codecs.png.failOnCorruptedData = false;
                assertEquals(RED, PamImage.argb(CodecsAPI.decode(bytes), 0)[63], "the data itself is intact");
            } finally {
                WaterMediaConfig.codecs.png.failOnCorruptedData = previous;
            }
        }

        @Test
        @DisplayName("Image data past the last row is refused as oversized, and a stream cut before its end as incomplete")
        void streamEnds() {
            // 1x1 RGBA TAKES 5 FILTERED BYTES: ONE MORE IS OVERSIZED
            final byte[] oversized = png(ihdr(1, 1, 8, 6), pngChunk("IDAT", deflate(new byte[] { 0, 1, 2, 3, 4, 5 }, 9)));
            assertEquals("(wm_err:5652) Failed to inflate the PNG image data due to size over the expected (5 bytes)",
                    assertThrows(CodecException.class, () -> CodecsAPI.decode(oversized)).getMessage());
            // THE ROWS ARE COMPLETE BUT THE ADLER-32 TRAILER IS MISSING
            final byte[] stream = deflate(new byte[] { 0, 1, 2, 3, 4 }, 9);
            final byte[] cut = png(ihdr(1, 1, 8, 6), pngChunk("IDAT", Arrays.copyOf(stream, stream.length - 4)));
            assertEquals("(wm_err:5656) Failed to inflate the PNG image data due to incomplete compressed data",
                    assertThrows(CodecException.class, () -> CodecsAPI.decode(cut)).getMessage());
            // A STREAM THAT ENDS BEFORE THE ROWS DO
            final byte[] shortRows = png(ihdr(1, 2, 8, 6), pngChunk("IDAT", deflate(new byte[] { 0, 1, 2, 3, 4, 0, 1 }, 9)));
            assertEquals("(wm_err:5654) Failed to unfilter the PNG image due to unexpected end of image data",
                    assertThrows(CodecException.class, () -> CodecsAPI.decode(shortRows)).getMessage());
        }
    }

    @Nested
    @DisplayName("Data feasibility")
    class Feasibility {

        @Test
        @DisplayName("A still image whose data cannot inflate to its rows is refused as corrupted before its canvas exists")
        void stillRefusedBeforeCanvas() throws IOException {
            // 8193x4097 GREY-ALPHA TAKES 67 137 539 FILTERED BYTES, WHILE A DEFLATE BYTE INFLATES TO 1032 AT MOST: THE 128 MiB
            // CANVAS AND ITS 128 MiB DIRECT BUFFER MUST NEVER BE PAID FOR A FEW BYTES OF DATA
            final byte[] stream = deflate(new byte[] { 0, 0, 0 }, 9);
            final byte[] bytes = png(ihdr(8_193, 4_097, 8, 4), pngChunk("tEXt", latin1("Comment\0x")), pngChunk("IDAT", stream));
            final long allocated = allocated(() -> {
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                    assertEquals("(wm_err:5609) Failed to decode the PNG frame due to corrupted data: " + stream.length + " compressed bytes cannot inflate to 67137539 bytes",
                            assertThrows(CodecException.class, reader::next).getMessage());
                    assertFalse(reader.hasNext(), "the refused frame ends the stream");
                }
            });
            assertTrue(allocated < 16L << 20, () -> "the refusal allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("An APNG frame whose data cannot inflate to its rows is refused at its own call, after the frames before it")
        void animationFrameRefusedInPlace() throws IOException {
            // A 1x1 FRAME, THEN A 512x512 ONE WHOSE FEW DEFLATE BYTES CANNOT COVER ITS 1 049 088 FILTERED BYTES
            final byte[] stream = deflate(new byte[] { 0, 0, 0, 0, 0 }, 9);
            final byte[] bytes = png(ihdr(512, 512, 8, 6), actl(3),
                    pngChunk("fcTL", fctl(0)), idat(0, 255, 0, 0, 255),
                    pngChunk("fcTL", fctl(1, 512, 512, 0, 0, 1, 10, 0, 0)), pngChunk("fdAT", new ImageBytes().be32(2).raw(stream).bytes()),
                    pngChunk("fcTL", fctl(3)), fdat(4, 0, 0, 255, 0, 255));
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                for (int pass = 0; pass < 2; pass++) {
                    assertEquals(RED, argb(reader.next())[0], "pass " + pass + " delivers the first frame");
                    assertTrue(reader.hasNext(), "the refused frame is still due");
                    assertEquals("(wm_err:5609) Failed to decode the PNG frame due to corrupted data: " + stream.length + " compressed bytes cannot inflate to 1049088 bytes",
                            assertThrows(CodecException.class, reader::next).getMessage());
                    assertFalse(reader.hasNext(), "the refused frame ends the pass");
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
            }
        }

        @Test
        @DisplayName("The densest stream zlib writes still decodes: 2048x2048 transparent pixels at level 9")
        void densestStreamDecodes() throws IOException {
            // ZERO ROWS COMPRESS CLOSE TO DEFLATE'S 1032:1 CEILING, SO A BOUND LOOSER THAN THE FORMAT ALLOWS WOULD REFUSE THEM
            final byte[] rows = new byte[2_048 * (1 + 2_048 * 4)];
            final byte[] stream = deflate(rows, 9);
            assertTrue(rows.length > 1_000L * stream.length, () -> "zlib compressed the zero rows only " + rows.length / stream.length + ":1");
            final int[] pixels = PamImage.argb(CodecsAPI.decode(png(ihdr(2_048, 2_048, 8, 6), pngChunk("IDAT", stream))), 0);
            assertEquals(0L, Arrays.stream(pixels).filter(pixel -> pixel != 0).count(), "every pixel is transparent black");
        }
    }

    @Nested
    @DisplayName("Frame lookahead")
    class FrameLookahead {

        // FIVE 64x64 FRAMES (RED, GREEN, THE GIVEN THIRD ONE, BLUE, WHITE): LARGE ENOUGH FOR THE SHARED THREADS TO PICK UP THE
        // FRAMES BEHIND THE ONE DUE NOW
        private static byte[] fiveFrames(final byte[] thirdControl, final byte[] thirdData) {
            return png(ihdr(64, 64, 8, 6), actl(5),
                    pngChunk("fcTL", fctl(0, 64, 64, 0, 0, 1, 10, 0, 0)), pngChunk("IDAT", deflate(solidRows(64, 64, RED), 9)),
                    pngChunk("fcTL", fctl(1, 64, 64, 0, 0, 1, 10, 0, 0)), fdat(2, solidRows(64, 64, GREEN)),
                    pngChunk("fcTL", thirdControl), thirdData,
                    pngChunk("fcTL", fctl(5, 64, 64, 0, 0, 1, 10, 0, 0)), fdat(6, solidRows(64, 64, BLUE)),
                    pngChunk("fcTL", fctl(7, 64, 64, 0, 0, 1, 10, 0, 0)), fdat(8, solidRows(64, 64, WHITE)));
        }

        @Test
        @DisplayName("Frames read through next() and through readAll() after a reset() in the middle of a pass are identical")
        void nextAndReadAllAgree() throws IOException {
            try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(Fixtures.readAll(Fixtures.PNG_ANIMATED)))) {
                final List<int[]> streamed = new ArrayList<>();
                while (reader.hasNext()) streamed.add(argb(reader.next()));
                assertTrue(reader.reset(), "the first rewind");
                // THE FRAMES BEHIND THE SEVENTH ARE STILL DECODING AHEAD WHEN THE READER REWINDS AGAIN
                for (int i = 0; i < 7; i++) assertArrayEquals(streamed.get(i), argb(reader.next()), "frame " + i + " of the cut pass");
                assertTrue(reader.reset(), "the rewind in the middle of a pass");
                final ImageData all = reader.readAll();
                assertEquals(streamed.size(), all.frames().size(), "frames read by readAll()");
                for (int i = 0; i < streamed.size(); i++) assertArrayEquals(streamed.get(i), argb(all.frames().get(i).pixels()), "frame " + i + " of readAll()");
            }
        }

        @Test
        @DisplayName("Malformed data in frame 3 of 5 delivers frames 1 and 2, then throws the serial error at frame 3")
        void failureAheadInPlace() throws IOException {
            // A DECODE ERROR: A ZLIB STREAM OPENING WITH THE RESERVED BLOCK TYPE 3, PADDED SO THE FRAME PASSES THE FEASIBILITY BOUND
            final byte[] invalidBlock = pngChunk("fdAT", new ImageBytes().be32(4).raw(0x78, 0x9C, 0x07).fill(0, 29).bytes());
            // A LOCATE ERROR: AN fcTL ONE PIXEL PAST THE RIGHT EDGE OF THE CANVAS
            final byte[] outOfBounds = fctl(3, 64, 64, 1, 0, 1, 10, 0, 0);
            final byte[][] streams = {
                    fiveFrames(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), invalidBlock),
                    fiveFrames(outOfBounds, fdat(4, solidRows(64, 64, BLUE))) };
            final String[] errors = {
                    "(wm_err:5658) Failed to inflate the PNG image data due to invalid compressed data: invalid block type",
                    "(wm_err:4325) Failed to read fcTL, the frame extends beyond canvas bounds" };
            for (int s = 0; s < streams.length; s++) {
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(streams[s]))) {
                    for (int pass = 0; pass < 2; pass++) {
                        assertEquals(RED, argb(reader.next())[0], "stream " + s + " pass " + pass + " frame 1");
                        assertEquals(GREEN, argb(reader.next())[0], "stream " + s + " pass " + pass + " frame 2");
                        assertTrue(reader.hasNext(), "stream " + s + ": frame 3 is still due");
                        assertEquals(errors[s], assertThrows(CodecException.class, reader::next).getMessage(), "stream " + s + " pass " + pass);
                        assertFalse(reader.hasNext(), "stream " + s + ": the failure ends the pass as a serial decode does");
                        assertTrue(reader.reset(), "stream " + s + " rewinds");
                    }
                }
            }
        }

        @Test
        @DisplayName("close() while frames decode ahead, on the reading thread or on another one, fails with IllegalStateException only")
        void closeWhileAhead() throws IOException, InterruptedException {
            final byte[] bytes = Fixtures.readAll(Fixtures.PNG_DIR.resolve("2.png"));
            final List<Throwable> unexpected = new CopyOnWriteArrayList<>();
            final Random random = new Random(300);
            for (int i = 0; i < 300; i++) {
                final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes));
                if (i % 2 == 0) {
                    // TWO FRAMES OUT, WHILE THE ONES BEHIND THEM DECODE ON THE SHARED THREADS
                    reader.next();
                    reader.next();
                    reader.close();
                    assertThrows(IllegalStateException.class, reader::next, "round " + i + ": the closed reader stays closed");
                    continue;
                }
                final Thread decoder = new Thread(() -> {
                    try {
                        while (reader.hasNext()) reader.next();
                    } catch (final IllegalStateException expected) {
                        // A close() RACING next() ENDS THE PASS THIS WAY
                    } catch (final Throwable failure) {
                        unexpected.add(failure);
                    }
                }, "PngTest-decoder");
                decoder.start();
                LockSupport.parkNanos(random.nextInt(1_200_000));
                try { reader.close(); } catch (final Throwable failure) { unexpected.add(failure); }
                decoder.join();
            }
            assertEquals(List.of(), unexpected, "failures other than IllegalStateException");
        }
    }

    @Nested
    @DisplayName("Pixels")
    class Pixels {

        @Test
        @DisplayName("useBKGDChunk presents the picture against its bKGD colour, and transparency stays without it")
        void bkgdPresentation() throws IOException {
            // 2x1 RGBA: A HALF-COVERING RED PIXEL AND A FULLY TRANSPARENT GREEN ONE, OVER A BLUE bKGD
            final byte[] bytes = png(ihdr(2, 1, 8, 6), pngChunk("bKGD", new byte[] { 0, 0, 0, 0, 0, (byte) 255 }),
                    idat(0, 255, 0, 0, 128, 0, 255, 0, 0));
            final boolean previous = WaterMediaConfig.codecs.png.useBKGDChunk;
            try {
                WaterMediaConfig.codecs.png.useBKGDChunk = false;
                assertArrayEquals(new int[] { 0x80FF0000, 0x0000FF00 }, PamImage.argb(CodecsAPI.decode(bytes), 0), "transparency kept");
                WaterMediaConfig.codecs.png.useBKGDChunk = true;
                assertArrayEquals(new int[] { 0xFF80007F, 0xFF0000FF }, PamImage.argb(CodecsAPI.decode(bytes), 0), "flattened onto bKGD");
            } finally {
                WaterMediaConfig.codecs.png.useBKGDChunk = previous;
            }
        }

        @Test
        @DisplayName("A grayscale tRNS key matches the raw sample at 4 and 16 bits, before scaling to 8")
        void grayscaleTransparencyKey() throws IOException {
            // 4-BIT SAMPLES 0, 5, 10, 15 KEYED ON 5: ONLY THE SECOND PIXEL IS TRANSPARENT, ITS 8-BIT GRAY 85 NEVER COMPARED
            final byte[] four = png(ihdr(4, 1, 4, 0), pngChunk("tRNS", new byte[] { 0, 5 }), idat(0, 0x05, 0xAF));
            assertArrayEquals(new int[] { 0xFF000000, 0x00555555, 0xFFAAAAAA, 0xFFFFFFFF }, PamImage.argb(CodecsAPI.decode(four), 0));
            // 16-BIT SAMPLES 0x0012, 0x1200, 0xFFFF KEYED ON 0x0012: THE KEY IS THE FIRST PIXEL, WHILE THE SECOND ONLY
            // SHARES ITS 8-BIT SCALED VALUE 0x12 AND STAYS OPAQUE
            final byte[] sixteen = png(ihdr(3, 1, 16, 0), pngChunk("tRNS", new byte[] { 0x00, 0x12 }), idat(0, 0x00, 0x12, 0x12, 0x00, 0xFF, 0xFF));
            assertArrayEquals(new int[] { 0x00000000, 0xFF121212, 0xFFFFFFFF }, PamImage.argb(CodecsAPI.decode(sixteen), 0));
        }

        @Test
        @DisplayName("Every filter type, with and without Adam7, restores rows rich in Paeth ties to the original pixels")
        void filtersAndInterlace() throws IOException {
            // HALF THE SAMPLES FROM A SMALL ALPHABET MAKE THE PAETH DISTANCES TIE OFTEN (THE SPEC BREAKS TIES TOWARDS a,
            // THEN b), THE OTHER HALF SPANS THE FULL RANGE. ODD SIDES LEAVE PARTIAL ADAM7 BLOCKS
            final int[] alphabet = { 0, 1, 2, 128, 254, 255 };
            final Random random = new Random(13);
            final byte[] pixels = new byte[61 * 37 * 4];
            for (int i = 0; i < pixels.length; i++) pixels[i] = (byte) (random.nextBoolean() ? alphabet[random.nextInt(alphabet.length)] : random.nextInt(256));
            final int[] expected = new int[61 * 37];
            for (int i = 0; i < expected.length; i++)
                expected[i] = ((pixels[i * 4 + 3] & 0xFF) << 24) | ((pixels[i * 4] & 0xFF) << 16) | ((pixels[i * 4 + 1] & 0xFF) << 8) | (pixels[i * 4 + 2] & 0xFF);
            assertArrayEquals(expected, PamImage.argb(CodecsAPI.decode(png(ihdr(61, 37, 8, 6),
                    pngChunk("IDAT", deflate(filtered(pixels, 61, 37, 4, false), 9)))), 0), "progressive");
            assertArrayEquals(expected, PamImage.argb(CodecsAPI.decode(png(interlacedIhdr(61, 37, 8),
                    pngChunk("IDAT", deflate(filtered(pixels, 61, 37, 4, true), 9)))), 0), "Adam7");
        }

        @Test
        @DisplayName("16-bit samples keep their high byte, and a truecolor tRNS key matches all 16 bits")
        void sixteenBitSamples() throws IOException {
            // RGBA 0x12AB 0x34CD 0x56EF 0x7F01 AND GREY-ALPHA 0xAB01 0x7F00, PROGRESSIVE AND ADAM7
            final byte[] rgba = { 0x12, (byte) 0xAB, 0x34, (byte) 0xCD, 0x56, (byte) 0xEF, 0x7F, 0x01 };
            final byte[] rgbaPixels = new byte[3 * 2 * 8];
            for (int i = 0; i < 6; i++) System.arraycopy(rgba, 0, rgbaPixels, i * 8, 8);
            for (final boolean adam7: new boolean[] { false, true }) {
                final byte[] header = adam7 ? interlacedIhdr(3, 2, 16) : ihdr(3, 2, 16, 6);
                final int[] decoded = PamImage.argb(CodecsAPI.decode(png(header, pngChunk("IDAT", deflate(filtered(rgbaPixels, 3, 2, 8, adam7), 9)))), 0);
                for (final int pixel: decoded) assertEquals(0x7F123456, pixel, "RGBA16, Adam7 " + adam7);
            }
            assertArrayEquals(new int[] { 0x7FABABAB, 0xFF000000 }, PamImage.argb(CodecsAPI.decode(png(ihdr(2, 1, 16, 4),
                    idat(0, 0xAB, 0x01, 0x7F, 0x00, 0x00, 0x01, 0xFF, 0xFF))), 0), "grey-alpha 16");
            // THE KEY IS THE FIRST PIXEL, WHILE THE SECOND SHARES ITS HIGH BYTES AND STAYS OPAQUE
            final byte[] keyed = png(ihdr(3, 1, 16, 2), pngChunk("tRNS", new byte[] { 0x12, 0x34, 0x56, 0x78, (byte) 0x9A, (byte) 0xBC }),
                    idat(0, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0x12, 0xFF, 0x56, 0x78, 0x9A, 0xBC, 0xFF, 0xFF, 0x00, 0x00, 0x00, 0x00));
            assertArrayEquals(new int[] { 0x0012569A, 0xFF12569A, 0xFFFF0000 }, PamImage.argb(CodecsAPI.decode(keyed), 0), "RGB16 tRNS");
        }

        @Test
        @DisplayName("A gAMA far from 2.2 maps every colour channel through the rounded table and leaves alpha alone")
        void gammaTable() throws IOException {
            // GAMMA 1.0 SHOWN ON A 2.2 DISPLAY: 64 -> 136, 128 -> 186, 1 -> 21, 0 AND 255 STAY, ALPHA 0 STAYS TRANSPARENT
            final byte[] bytes = png(ihdr(2, 1, 8, 6), pngChunk("gAMA", new byte[] { 0, 1, (byte) 0x86, (byte) 0xA0 }),
                    idat(0, 64, 128, 1, 0, 0, 255, 0, 255));
            assertArrayEquals(new int[] { 0x0088BA15, 0xFF00FF00 }, PamImage.argb(CodecsAPI.decode(bytes), 0));
        }

        @Test
        @DisplayName("The requested RGBA and GRAY layouts are honoured")
        void requestedLayout() throws IOException {
            final byte[] bytes = png(ihdr(1, 1, 8, 6), idat(0, 255, 0, 0, 255));
            final ImageData rgba = CodecsAPI.decode(bytes, PixelFormat.RGBA);
            assertEquals(PixelFormat.RGBA, rgba.format());
            assertEquals(0xFF0000FF, PamImage.argb(rgba, 0)[0], "red lands in the first byte under RGBA");
            final ImageData gray = CodecsAPI.decode(bytes, PixelFormat.GRAY);
            assertEquals(PixelFormat.GRAY, gray.format());
            assertEquals(1, gray.frames().get(0).pixels().remaining(), "one byte per pixel");
            assertEquals(77, gray.frames().get(0).pixels().get(0) & 0xFF, "BT.601 luma of pure red");
        }
    }

    @Nested
    @DisplayName("Lifecycle")
    class Lifecycle {

        @Test
        @DisplayName("A closed reader releases its canvas and output buffers while the caller still holds it")
        void closeReleasesBuffers() throws IOException, InterruptedException {
            final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png(ihdr(64, 64, 8, 6), pngChunk("IDAT", deflate(solidRows(64, 64, RED), 9)))));
            // WITHOUT A REQUESTED LAYOUT OR FILTER, next() HANDS BACK THE READER'S OWN OUTPUT BUFFER
            final WeakReference<ByteBuffer> output = new WeakReference<>(reader.next());
            reader.close();
            for (int i = 0; i < 50 && output.get() != null; i++) {
                System.gc();
                Thread.sleep(10);
            }
            assertNull(output.get(), "the closed reader still holds its output buffer");
            assertThrows(IllegalStateException.class, reader::next, "the reader stays closed");
        }

        @Test
        @DisplayName("A reader opened for its size and frame count allocates no canvas until a frame is read")
        void canvasWaitsForTheFirstFrame() throws IOException {
            // A 2048x2048 CANVAS IS 16 MiB OF HEAP: OPENING THE READER AND QUERYING ITS HEADER MUST NOT PAY FOR IT
            final byte[] bytes = png(ihdr(2_048, 2_048, 8, 6), pngChunk("IDAT", deflate(solidRows(2_048, 2_048, RED), 9)));
            final long allocated = allocated(() -> {
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(bytes))) {
                    assertEquals(2_048, reader.width());
                    assertEquals(1, reader.frameCount());
                }
            });
            assertTrue(allocated < 8L << 20, () -> "opening the reader allocated " + allocated + " bytes");
        }

        @Test
        @DisplayName("An out-of-range indexed bKGD is refused before the canvas is allocated")
        void backgroundCheckedBeforeCanvas() throws IOException {
            // A 4096x4096 CANVAS IS 64 MiB OF HEAP, PAID FOR NOTHING WHEN THE bKGD NAMES INDEX 5 OF A ONE-ENTRY PALETTE
            final byte[] bytes = png(ihdr(4_096, 4_096, 8, 3), pngChunk("PLTE", new byte[] { (byte) 255, 0, 0 }),
                    pngChunk("bKGD", new byte[] { 5 }), idat(0, 0));
            final boolean previous = WaterMediaConfig.codecs.png.useBKGDChunk;
            try {
                WaterMediaConfig.codecs.png.useBKGDChunk = true;
                final long allocated = allocated(() -> assertEquals("(wm_err:5604) Failed to read bKGD due to palette index out of range: 5 (palette size 1)",
                        assertThrows(CodecException.class, () -> PictureReader.open(ByteBuffer.wrap(bytes))).getMessage()));
                assertTrue(allocated < 16L << 20, () -> "the refusal allocated " + allocated + " bytes");
            } finally {
                WaterMediaConfig.codecs.png.useBKGDChunk = previous;
            }
        }
    }
}
