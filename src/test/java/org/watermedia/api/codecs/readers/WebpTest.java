package org.watermedia.api.codecs.readers;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.LegacyImageData;
import org.watermedia.api.codecs.ImageMetadata;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.readers.WebPReader.FourCC;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.FrameReplay;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.PamImage;
import org.watermedia.test.support.PixelDiff;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the WebP decoder: lossless and lossy stills against {@code dwebp} PAM references, reset() replays of the
 * animated fixtures and one still per codec, EXIF orientation, the container rules (metadata, loop count, still
 * animations, the RIFF bound and an unpadded final chunk), and animations decoded ahead (the same frames through
 * {@code next()} and {@code readAll()}, mixed frames composed as their stills, alpha scratch reused across passes).
 *
 * <p>Every still decodes through the no-arg overload into {@link PixelFormat#BGRA}, the native layout of every WebP
 * shape. Lossless stills match their references exactly. VP8 decoding itself is bit-exact (RFC 6386), so lossy stills
 * drift only in the YUV to RGB step: {@code dwebp} interpolates the 4:2:0 chroma, while the decoder repeats each
 * chroma sample over its 2x2 block. Animated fixtures have no {@code dwebp} reference and are covered by the replay.
 */
@DisplayName("WebP decoder")
public class WebpTest {
    // LOSSY BOUNDS, A LITTLE ABOVE THE WORST FIXTURE TODAY: MAX DIFF 95 AND MEAN 2.89 (0.webp),
    // 8.76% OF VALUES OFF BY MORE THAN 10 (5.webp)
    private static final int LOSSY_SMALL_DIFF = 10;
    private static final int LOSSY_MAX_DIFF = 100;
    private static final double LOSSY_MAX_MEAN_DIFF = 3.5;
    private static final double LOSSY_MAX_PERCENT = 10.0;
    // SCRATCH REUSE: THE SHARED CODEC THREADS BY NAME, AND THE PASSES OVER AN ANIMATION, THE FIRST ONE ONLY GROWING ITS SCRATCH
    private static final String LOOKAHEAD_THREADS = "Codec-Lookahead-";
    private static final int SCRATCH_PASSES = 6;

    // UTILITY
    // DECODES A STILL WITH THE NO-ARG OVERLOAD, CHECKS IT IS NATIVE TIGHTLY PACKED BGRA AND DIFFS IT AGAINST raw/<name>.pam
    private static PixelDiff diff(final Path imageFile, final Path dir, final int smallDiff) throws IOException {
        final LegacyImageData decoded = LegacyImageData.decode(Fixtures.readAll(imageFile));
        assertEquals(PixelFormat.BGRA, decoded.format(), imageFile + " decodes natively to BGRA");
        assertEquals(decoded.width() * decoded.height() * 4, decoded.frames()[0].remaining(), imageFile + " frame bytes");
        final Path pamPath = dir.resolve("raw").resolve(imageFile.getFileName().toString().replace(".webp", ".pam"));
        assertTrue(Files.exists(pamPath), "reference " + pamPath.toAbsolutePath() + " is missing: generate it with dwebp -pam");
        final PamImage reference = PamImage.read(pamPath);
        assertEquals(reference.width(), decoded.width(), imageFile + " width");
        assertEquals(reference.height(), decoded.height(), imageFile + " height");
        return reference.diff(decoded.frames()[0], smallDiff);
    }

    // APPENDS ONE CHUNK TO AN EXTENDED FILE AND RECOUNTS THE RIFF SIZE; WITHOUT pad AN ODD BODY ENDS THE FILE UNPADDED
    private static byte[] append(final byte[] webp, final int fourCC, final byte[] body, final boolean pad) {
        final ByteBuffer out = ByteBuffer.allocate(webp.length + 8 + body.length + (pad ? body.length & 1 : 0)).order(ByteOrder.LITTLE_ENDIAN);
        out.put(webp).putInt(fourCC).putInt(body.length).put(body);
        out.putInt(4, out.capacity() - 8);
        return out.array();
    }

    // OFFSET OF THE FIRST CHUNK HEADER WITH THE GIVEN FOURCC, WALKING THE CHUNK LIST
    private static int indexOf(final byte[] webp, final int fourCC) {
        final ByteBuffer in = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        int at = 12;
        while (in.getInt(at) != fourCC) at += 8 + ((in.getInt(at + 4) + 1) & ~1);
        return at;
    }

    // APPENDS AN EXIF CHUNK: A SIMPLE FILE IS FIRST WRAPPED INTO A VP8X CONTAINER, AN EXTENDED ONE JUST GAINS THE EXIF FLAG
    private static byte[] withExif(final byte[] webp, final byte[] exif, final int width, final int height) {
        final boolean extended = webp[12] == 'V' && webp[13] == 'P' && webp[14] == '8' && webp[15] == 'X';
        final byte[] chunks = Arrays.copyOfRange(webp, 12, webp.length);
        // THE VP8X FLAGS BYTE FOLLOWS ITS 8-BYTE CHUNK HEADER
        if (extended) chunks[8] |= 0x08;
        final byte[] tag = ImageBytes.webpChunk("EXIF", exif);
        return extended ? ImageBytes.riff(chunks, tag) : ImageBytes.riff(ImageBytes.webpChunk("VP8X", ImageBytes.vp8x(0x08, width, height)), chunks, tag);
    }

    // THE FIRST CHUNK WITH THE GIVEN FOURCC, ITS HEADER AND PAD BYTE INCLUDED
    private static byte[] chunkOf(final byte[] webp, final int fourCC) {
        final int at = indexOf(webp, fourCC);
        final int size = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN).getInt(at + 4);
        return Arrays.copyOfRange(webp, at, at + 8 + ((size + 1) & ~1));
    }

    // A 40 MS ANMF FRAME AT (x, y) THAT REPLACES WHAT IT COVERS: NO BLEND, NO DISPOSAL
    private static byte[] anmf(final int x, final int y, final int width, final int height, final byte[]... subChunks) {
        final ImageBytes body = new ImageBytes().le24(x / 2).le24(y / 2).le24(width - 1).le24(height - 1).le24(40).u8(0x02);
        for (final byte[] sub: subChunks) body.raw(sub);
        return ImageBytes.webpChunk("ANMF", body.bytes());
    }

    // HEAP THE CALLER AND THE SHARED CODEC THREADS ALLOCATED SO FAR: THE OTHER THREADS OF THE TEST JVM ALLOCATE ON THEIR OWN
    private static long allocated(final ThreadMXBean threads) {
        long sum = threads.getCurrentThreadAllocatedBytes();
        for (final ThreadInfo info: threads.getThreadInfo(threads.getAllThreadIds(), 0))
            if (info != null && info.getThreadName().startsWith(LOOKAHEAD_THREADS)) sum += Math.max(0L, threads.getThreadAllocatedBytes(info.getThreadId()));
        return sum;
    }

    private static List<Path> listWebp(final Path dir) {
        assertTrue(Files.exists(dir), "fixture folder " + dir + " exists");
        try (final Stream<Path> entries = Files.list(dir)) {
            final List<Path> images = entries.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".webp")).sorted().toList();
            assertFalse(images.isEmpty(), "no WebP fixtures under " + dir);
            return images;
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to list the WebP fixtures in " + dir, e);
        }
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Fixture files")
    class Corpus {

        @TestFactory
        @DisplayName("Every lossless still equals its dwebp reference")
        Iterable<DynamicTest> lossless() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Path imageFile: listWebp(Fixtures.WEBP_LOSSLESS_DIR)) {
                final String name = imageFile.getFileName().toString();
                tests.add(dynamicTest("LOSSLESS data match [" + name + "]", () -> {
                    final PixelDiff diff = diff(imageFile, Fixtures.WEBP_LOSSLESS_DIR, 0);
                    assertEquals(0, diff.maxDiff(), String.format(Locale.ROOT, "%s differs from its reference: max diff %d, %.2f%% of values differ",
                            name, diff.maxDiff(), diff.percentAboveSmall()));
                }));
            }
            return tests;
        }

        @TestFactory
        @DisplayName("Every lossy still stays within the max, mean and share bounds of its dwebp reference")
        Iterable<DynamicTest> lossy() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Path imageFile: listWebp(Fixtures.WEBP_LOSSY_DIR)) {
                final String name = imageFile.getFileName().toString();
                tests.add(dynamicTest("LOSSY similarity [" + name + "]", () -> {
                    final PixelDiff diff = diff(imageFile, Fixtures.WEBP_LOSSY_DIR, LOSSY_SMALL_DIFF);
                    final String summary = String.format(Locale.ROOT, "%s: max diff %d (limit %d), mean %.3f (limit %.1f), %.3f%% of values above %d (limit %.1f%%)",
                            name, diff.maxDiff(), LOSSY_MAX_DIFF, diff.meanDiff(), LOSSY_MAX_MEAN_DIFF, diff.percentAboveSmall(), LOSSY_SMALL_DIFF, LOSSY_MAX_PERCENT);
                    assertTrue(diff.maxDiff() <= LOSSY_MAX_DIFF, summary);
                    assertTrue(diff.meanDiff() <= LOSSY_MAX_MEAN_DIFF, summary);
                    assertTrue(diff.percentAboveSmall() <= LOSSY_MAX_PERCENT, summary);
                }));
            }
            return tests;
        }

        @TestFactory
        @DisplayName("Every animated fixture and one still per codec replay byte for byte through reset(), as many frames as scanned")
        Iterable<DynamicTest> resetReplays() {
            final List<DynamicTest> tests = new ArrayList<>();
            final List<Path> files = new ArrayList<>(listWebp(Fixtures.WEBP_ANIMATED_DIR));
            files.add(Fixtures.WEBP_LOSSLESS);
            files.add(Fixtures.WEBP_LOSSY_DIR.resolve("1.webp"));
            for (final Path imageFile: files) {
                final String name = imageFile.getParent().getFileName() + "/" + imageFile.getFileName();
                tests.add(dynamicTest("RESET replay [" + name + "]", () -> {
                    try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(Fixtures.readAll(imageFile)))) {
                        final List<byte[]> first = FrameReplay.verify(reader, name);
                        assertEquals(reader.frameCount(), first.size(), "scan() and the decoder disagree on " + name);
                    }
                }));
            }
            return tests;
        }
    }

    @Nested
    @DisplayName("Orientation")
    class Orientation {

        @Test
        @DisplayName("EXIF orientation 6 rotates static and animated pictures 90 degrees clockwise and swaps their size")
        void orientationRotates() throws IOException {
            final byte[] exif = ImageBytes.exif(6);
            for (final Path fixture: List.of(Fixtures.WEBP_LOSSLESS, Fixtures.WEBP_ANIMATED)) {
                final byte[] plain = Fixtures.readAll(fixture);
                final LegacyImageData upright = LegacyImageData.decode(plain, PixelFormat.BGRA);
                final int w = upright.width(), h = upright.height();
                final byte[] tagged = withExif(plain, exif, w, h);
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(tagged))) {
                    assertEquals(6, reader.metadata().value(CodecsAPI.METAKEY_ORIENTATION), fixture + " orientation key");
                    assertArrayEquals(exif, (byte[]) reader.metadata().value(CodecsAPI.METAKEY_EXIF), fixture + " EXIF payload");
                }
                final LegacyImageData turned = LegacyImageData.decode(tagged, PixelFormat.BGRA);
                assertEquals(h, turned.width(), fixture + " rotated width");
                assertEquals(w, turned.height(), fixture + " rotated height");
                assertEquals(upright.frames().length, turned.frames().length, fixture + " frames");
                for (int f = 0; f < upright.frames().length; f++) {
                    // OUTPUT PIXEL (x, y) COMES FROM SOURCE PIXEL (y, h - 1 - x)
                    final int[] source = PamImage.argb(upright, f);
                    final int[] expected = new int[w * h];
                    for (int y = 0; y < w; y++)
                        for (int x = 0; x < h; x++) expected[y * h + x] = source[(h - 1 - x) * w + y];
                    assertArrayEquals(expected, PamImage.argb(turned, f), fixture + " frame " + f);
                }
            }
        }

        @Test
        @DisplayName("Every EXIF orientation of an animation re-orients only what each frame changed and matches DataTool.orient")
        void everyOrientationOfAnAnimation() throws IOException {
            final byte[] plain = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
            final LegacyImageData upright = LegacyImageData.decode(plain, PixelFormat.BGRA);
            final int w = upright.width(), h = upright.height();
            for (int orientation = 2; orientation <= 8; orientation++) {
                final LegacyImageData turned = LegacyImageData.decode(withExif(plain, ImageBytes.exif(orientation), w, h), PixelFormat.BGRA);
                assertEquals(upright.frames().length, turned.frames().length, "orientation " + orientation + " frames");
                for (int f = 0; f < upright.frames().length; f++) {
                    final ByteBuffer expected = ByteBuffer.allocate(w * h * 4);
                    DataTool.orient(upright.frames()[f], expected, w, h, 4, orientation);
                    assertEquals(expected, turned.frames()[f].duplicate(), "orientation " + orientation + " frame " + f);
                }
            }
        }
    }

    @Nested
    @DisplayName("Container and metadata")
    class Container {

        @Test
        @DisplayName("Metadata after the frames is known at construction and survives reset() replays unchanged")
        void metadataStableAcrossReplays() throws IOException {
            final byte[] xmp = ("<x:xmpmeta><rdf:RDF><rdf:Description><dc:creator><rdf:Seq><rdf:li>WaterMedia</rdf:li></rdf:Seq>"
                    + "</dc:creator><xmp:Label>animated</xmp:Label></rdf:Description></rdf:RDF></x:xmpmeta>").getBytes(StandardCharsets.UTF_8);
            final byte[] icc = { 1, 2, 3 };
            final byte[] tagged = append(append(Fixtures.readAll(Fixtures.WEBP_ANIMATED), FourCC.XMP, xmp, true), FourCC.ICCP, icc, true);
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(tagged))) {
                final ImageMetadata before = reader.metadata();
                assertEquals(List.of("WaterMedia"), before.authors(), "metadata after the frames is known at construction");
                for (int pass = 0; pass < 3; pass++) {
                    while (reader.hasNext()) reader.next();
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
                final ImageMetadata after = reader.metadata();
                assertEquals(List.of("WaterMedia"), after.authors());
                assertEquals(List.of("animated"), after.comments());
                assertEquals(before.values().keySet(), after.values().keySet(), "metadata keys");
                assertArrayEquals(xmp, (byte[]) after.value(CodecsAPI.METAKEY_XMP));
                assertArrayEquals(icc, (byte[]) after.value(CodecsAPI.METAKEY_ICC_PROFILE));
            }
        }

        @Test
        @DisplayName("The ANIM loop count maps straight to the play count and reaches the metadata")
        void loopCount() throws IOException {
            final byte[] plain = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(plain))) {
                assertEquals(0, reader.metadata().value(CodecsAPI.METAKEY_LOOP_COUNT));
                assertEquals(LegacyImageData.REPEAT_FOREVER, reader.repeat());
            }
            // ANIM BODY: BACKGROUND COLOR (4), THEN THE LITTLE-ENDIAN LOOP COUNT
            final int anim = indexOf(plain, FourCC.ANIM);
            final byte[] thrice = plain.clone();
            thrice[anim + 12] = 3;
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(thrice))) {
                assertEquals(3, reader.metadata().value(CodecsAPI.METAKEY_LOOP_COUNT));
                assertEquals(3, reader.repeat());
            }
        }

        @Test
        @DisplayName("A single frame is a still image whatever its duration or loop count declare")
        void singleFrameIsStill() throws IOException {
            // THE ANIMATED FIXTURE CUT AFTER ITS FIRST ANMF (70 MS, LOOPING FOREVER) NEXT TO A SIMPLE LOSSLESS STILL
            final byte[] plain = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
            final int anmf = indexOf(plain, FourCC.ANMF);
            final int size = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN).getInt(anmf + 4);
            final byte[] single = Arrays.copyOf(plain, anmf + 8 + ((size + 1) & ~1));
            ByteBuffer.wrap(single).order(ByteOrder.LITTLE_ENDIAN).putInt(4, single.length - 8);
            for (final byte[] still: List.of(single, Fixtures.readAll(Fixtures.WEBP_LOSSLESS))) {
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(still))) {
                    assertArrayEquals(new long[] { 0L }, reader.delays());
                    assertEquals(0L, reader.duration());
                    assertEquals(1, reader.repeat());
                    assertFalse(reader.variableFrameRate(), "a still has one frame rate");
                    reader.next();
                    assertEquals(0L, reader.delay(), "the streamed delay agrees with the scan");
                    assertFalse(reader.hasNext(), "a still has one frame");
                }
            }
        }

        @Test
        @DisplayName("Bytes past the RIFF size are not chunks")
        void trailingBytesIgnored() throws IOException {
            // AN EXTENDED FILE WALKS EVERY CHUNK TO ITS END, SO ONLY THE RIFF BOUND KEEPS THE JUNK OUT OF THE WALK
            final byte[] plain = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
            final byte[] junk = Arrays.copyOf(plain, plain.length + 7);
            Arrays.fill(junk, plain.length, junk.length, (byte) 0x5A);
            final LegacyImageData expected = LegacyImageData.decode(plain);
            final LegacyImageData actual = LegacyImageData.decode(junk);
            assertTrue(expected.frames().length > 1, "the fixture is animated");
            assertEquals(expected.frames().length, actual.frames().length, "frames");
            for (int f = 0; f < expected.frames().length; f++) assertEquals(expected.frames()[f], actual.frames()[f], "frame " + f);
        }

        @Test
        @DisplayName("A final odd-sized chunk may end the file without its padding byte")
        void unpaddedFinalChunk() throws IOException {
            // 13 BYTES: ODD, SO A PAD BYTE WOULD FOLLOW
            final byte[] xmp = "<x:xmpmeta/> ".getBytes(StandardCharsets.UTF_8);
            final byte[] tagged = append(Fixtures.readAll(Fixtures.WEBP_ANIMATED), FourCC.XMP, xmp, false);
            final LegacyImageData image = LegacyImageData.decode(tagged);
            assertTrue(image.frames().length > 1, "the fixture is animated");
            // A READER BUILT DIRECTLY OVER THE CHUNKS SEES THE SAME BUFFER CodecsAPI HANDS IT
            try (final WebPReader reader = new WebPReader(ByteBuffer.wrap(tagged, 12, tagged.length - 12))) {
                assertArrayEquals(xmp, (byte[]) reader.metadata().value(CodecsAPI.METAKEY_XMP));
                assertEquals(image.frames().length, reader.readAll().frames().length, "frames");
            }
        }
    }

    @Nested
    @DisplayName("Frames decoded ahead")
    class Ahead {

        @Test
        @DisplayName("An animation decodes the same frames through next() and through readAll() after a reset() in the middle of a pass")
        void nextAndReadAllAgree() throws IOException {
            for (final byte[] file: List.of(Fixtures.readAll(Fixtures.WEBP_ANIMATED), Mixed.build().file())) {
                try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(file))) {
                    final List<ByteBuffer> streamed = new ArrayList<>();
                    final List<Long> delays = new ArrayList<>();
                    while (reader.hasNext()) {
                        final ByteBuffer frame = reader.next();
                        streamed.add(ByteBuffer.allocate(frame.remaining()).put(frame.duplicate()).flip());
                        delays.add(reader.delay());
                    }
                    assertTrue(reader.reset(), "an animation rewinds");
                    for (int f = 0; f < 5; f++) reader.next();
                    assertTrue(reader.reset(), "a pass rewinds in the middle");
                    final LegacyImageData all = reader.readAll();
                    assertEquals(streamed.size(), all.frames().length, "frames");
                    for (int f = 0; f < streamed.size(); f++) {
                        assertEquals(streamed.get(f), all.frames()[f], "frame " + f);
                        assertEquals(delays.get(f), all.delays()[f], "delay " + f);
                    }
                }
            }
        }

        @Test
        @DisplayName("Lossy frames with compressed and raw ALPH planes, lossless frames and smaller frames at offsets compose exactly as their stills")
        void mixedFramesMatchTheirStills() throws IOException {
            final Mixed mixed = Mixed.build();
            final LegacyImageData image = LegacyImageData.decode(mixed.file());
            assertEquals(mixed.expected().size(), image.frames().length, "frames");
            for (int f = 0; f < image.frames().length; f++) assertArrayEquals(mixed.expected().get(f), PamImage.argb(image, f), "frame " + f);
        }

        @Test
        @DisplayName("A later pass of an animation with ALPH planes decodes into the scratch of the earlier ones, far below a plane per frame")
        void alphaScratchReused() throws IOException {
            final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            try (final ImageReader reader = CodecsAPI.reader(ByteBuffer.wrap(Mixed.build().file()))) {
                // WHICH SCRATCH DECODES WHICH FRAME DEPENDS ON THE SHARED THREADS, SO A LATER PASS MAY STILL GROW ONE FOR A KIND OR
                // SIZE OF FRAME IT NEVER HAD. THAT GROWTH IS BOUNDED, SO THE CHEAPEST LATER PASS SHOWS THE REUSE
                long cheapest = Long.MAX_VALUE;
                for (int pass = 0; pass < SCRATCH_PASSES; pass++) {
                    final long before = allocated(threads);
                    while (reader.hasNext()) reader.next();
                    if (pass > 0) cheapest = Math.min(cheapest, allocated(threads) - before);
                    assertTrue(reader.reset(), "pass " + pass + " rewinds");
                }
                // A FRESH PLANE PER FRAME AND THE VP8L PIXELS OF EVERY COMPRESSED ONE COST 11 MB A PASS, THE REUSED SCRATCH ABOUT 1 MB
                final long spent = cheapest;
                assertTrue(spent < Mixed.MAX_PASS_BYTES, () -> "the cheapest later pass allocated " + spent + " bytes");
            }
        }
    }

    // AN 800x600 ANIMATION MIXING LOSSY FRAMES UNDER COMPRESSED AND RAW ALPH PLANES, LOSSLESS FRAMES AND SMALLER FRAMES AT
    // OFFSETS, WITH THE CANVAS EACH FRAME LEAVES, COMPOSED FROM THE STILLS THE FRAMES CAME FROM
    private record Mixed(byte[] file, List<int[]> expected) {
        private static final long MAX_PASS_BYTES = 2L << 20;

        static Mixed build() throws IOException {
            final byte[] lossy = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("3.webp"));
            final byte[] lossless = Fixtures.readAll(Fixtures.WEBP_LOSSLESS_DIR.resolve("3.webp"));
            final byte[] small = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("1.webp"));
            final int[] lossyPixels = PamImage.argb(LegacyImageData.decode(lossy), 0);
            final int[] losslessPixels = PamImage.argb(LegacyImageData.decode(lossless), 0);
            final int[] smallPixels = PamImage.argb(LegacyImageData.decode(small), 0);
            // THE ALPHA THE COMPRESSED PLANE OF THE LOSSY STILL DECODES TO, AS A RAW PLANE (HEADER 0: NO COMPRESSION, NO FILTER)
            final ImageBytes raw = new ImageBytes().u8(0x00);
            for (final int argb: lossyPixels) raw.u8(argb >>> 24);

            record Piece(byte[] chunk, int[] pixels, int x, int y, int width, int height) {}
            final Piece compressed = new Piece(anmf(0, 0, 800, 600, chunkOf(lossy, FourCC.ALPH), chunkOf(lossy, FourCC.VP8)), lossyPixels, 0, 0, 800, 600);
            final Piece opaque = new Piece(anmf(0, 0, 800, 600, chunkOf(lossless, FourCC.VP8L)), losslessPixels, 0, 0, 800, 600);
            final Piece uncompressed = new Piece(anmf(0, 0, 800, 600, ImageBytes.webpChunk("ALPH", raw.bytes()), chunkOf(lossy, FourCC.VP8)), lossyPixels, 0, 0, 800, 600);
            final Piece corner = new Piece(anmf(0, 0, 400, 301, chunkOf(small, FourCC.ALPH), chunkOf(small, FourCC.VP8)), smallPixels, 0, 0, 400, 301);
            final Piece inside = new Piece(anmf(200, 150, 400, 301, chunkOf(small, FourCC.ALPH), chunkOf(small, FourCC.VP8)), smallPixels, 200, 150, 400, 301);

            final ImageBytes chunks = new ImageBytes().raw(ImageBytes.webpChunk("VP8X", ImageBytes.vp8x(0x12, 800, 600))).raw(ImageBytes.webpChunk("ANIM", new byte[6]));
            final int[] canvas = new int[800 * 600];
            final List<int[]> expected = new ArrayList<>();
            for (final Piece piece: List.of(compressed, opaque, uncompressed, corner, inside, opaque, corner, compressed, uncompressed, inside, opaque, compressed)) {
                chunks.raw(piece.chunk());
                for (int y = 0; y < piece.height(); y++) System.arraycopy(piece.pixels(), y * piece.width(), canvas, (piece.y() + y) * 800 + piece.x(), piece.width());
                expected.add(canvas.clone());
            }
            return new Mixed(ImageBytes.riff(chunks.bytes()), expected);
        }
    }
}
