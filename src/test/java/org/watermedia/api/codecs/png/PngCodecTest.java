package org.watermedia.api.codecs.png;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.test.support.CodecRoute;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.Recorded;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.watermedia.test.support.ImageBytes.deflate;
import static org.watermedia.test.support.ImageBytes.ihdr;
import static org.watermedia.test.support.ImageBytes.png;
import static org.watermedia.test.support.ImageBytes.pngChunk;

/**
 * Verifies {@link PngDemuxer} and {@link PngDecoder} against the reader they replace over every fixture, hostile file and
 * synthetic stream, then what the split adds: packets, times and keyframes, seeks, a decoder that outlives its demuxer,
 * flushes, refusals in frame order, foreign packets and packets closed once used.
 */
@DisplayName("PNG demuxer and decoder")
public class PngCodecTest {
    private static final Recorded RECORDED = new Recorded("png.txt");
    private static final int RED = 0xFFFF0000;
    private static final int GREEN = 0xFF00FF00;
    private static final int BLUE = 0xFF0000FF;

    // UTILITY
    private static byte[] fctl(final int sequence, final int w, final int h, final int x, final int y, final int num, final int den, final int dispose, final int blend) {
        return pngChunk("fcTL", new ImageBytes().be32(sequence).be32(w).be32(h).be32(x).be32(y).be16(num).be16(den).u8(dispose).u8(blend).bytes());
    }

    private static byte[] actl(final int frames, final int plays) {
        return pngChunk("acTL", new ImageBytes().be32(frames).be32(plays).bytes());
    }

    private static byte[] fdat(final int sequence, final byte[] rows) {
        return pngChunk("fdAT", new ImageBytes().be32(sequence).raw(deflate(rows, 9)).bytes());
    }

    private static byte[] idat(final int... rows) {
        return pngChunk("IDAT", deflate(new ImageBytes().raw(rows).bytes(), 9));
    }

    private static byte[] header(final int width, final int height, final int depth, final int color, final int compression, final int filter, final int interlace) {
        return pngChunk("IHDR", new ImageBytes().be32(width).be32(height).u8(depth).u8(color).u8(compression).u8(filter).u8(interlace).bytes());
    }

    private static byte[] text(final String type, final String content) {
        return pngChunk(type, content.getBytes(StandardCharsets.ISO_8859_1));
    }

    // FILTER-0 RGBA8 ROWS IN ONE ARGB COLOR
    private static byte[] rows(final int w, final int h, final int argb) {
        final ImageBytes rows = new ImageBytes();
        for (int y = 0; y < h; y++) {
            rows.u8(0);
            for (int x = 0; x < w; x++) rows.raw(argb >> 16, argb >> 8, argb, argb >>> 24);
        }
        return rows.bytes();
    }

    // ROWS OF NOISE FOR ANY LAYOUT, THE FILTER TYPE CYCLING THROUGH THE FIVE
    private static byte[] noise(final int w, final int h, final int bits, final boolean adam7) {
        final Random random = new Random(w * 31L + bits);
        final ImageBytes rows = new ImageBytes();
        for (int pass = 0; pass < (adam7 ? 7 : 1); pass++) {
            final int pw = adam7 ? PngDemuxer.passSize(w, PngDemuxer.ADAM7_X_START[pass], PngDemuxer.ADAM7_X_STEP[pass]) : w;
            final int ph = adam7 ? PngDemuxer.passSize(h, PngDemuxer.ADAM7_Y_START[pass], PngDemuxer.ADAM7_Y_STEP[pass]) : h;
            if (pw == 0) continue;
            for (int y = 0; y < ph; y++) {
                final byte[] row = new byte[(pw * bits + 7) / 8];
                random.nextBytes(row);
                rows.u8(y % 5).raw(row);
            }
        }
        return rows.bytes();
    }

    // FIVE 64x64 FRAMES WITH EVERY DISPOSAL AND BLEND, LARGE ENOUGH TO DECODE AHEAD; third REPLACES THE CHUNKS OF THE THIRD
    private static byte[] animation(final byte[]... third) {
        final byte[][] middle = third.length > 0 ? third : new byte[][] { fctl(3, 20, 30, 5, 6, 3, 100, 2, 1), fdat(4, rows(20, 30, 0x800000FF)) };
        final ImageBytes out = new ImageBytes().raw(ihdr(64, 64, 8, 6)).raw(actl(5, 3))
                .raw(fctl(0, 64, 64, 0, 0, 1, 10, 0, 0)).raw(pngChunk("IDAT", deflate(rows(64, 64, RED), 9)))
                .raw(fctl(1, 16, 16, 40, 40, 1, 50, 1, 0)).raw(fdat(2, rows(16, 16, GREEN)));
        for (final byte[] chunk: middle) out.raw(chunk);
        return png(out.raw(text("tEXt", "Comment\0between frames"))
                .raw(fctl(5, 1, 1, 63, 63, 0, 0, 1, 0)).raw(fdat(6, rows(1, 1, BLUE)))
                .raw(fctl(7, 64, 8, 0, 56, 1, 4, 0, 1)).raw(fdat(8, rows(64, 8, 0x40FFFFFF))).bytes());
    }

    private static List<Packet> packets(final PngDemuxer demuxer) throws IOException {
        final List<Packet> out = new ArrayList<>();
        for (Packet packet = demuxer.packet(); packet != null; packet = demuxer.packet()) out.add(packet);
        return out;
    }

    // EVERY FRAME OF A FILE IN ITS OWN BUFFER, FEEDING ONE PACKET AT A TIME
    private static List<Frame> frames(final PngDecoder decoder, final List<Packet> packets) throws IOException {
        final List<Frame> out = new ArrayList<>();
        for (final Packet packet: packets) {
            decoder.packet(packet);
            for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) out.add(frame.download());
        }
        decoder.packet(null);
        assertNull(decoder.frame(), "nothing is left after the last packet");
        return out;
    }

    private static int argb(final Frame frame, final int index) {
        final ByteBuffer pixels = frame.pixels();
        return (pixels.get(index * 4 + 3) & 0xFF) << 24 | (pixels.get(index * 4 + 2) & 0xFF) << 16 | (pixels.get(index * 4 + 1) & 0xFF) << 8 | pixels.get(index * 4) & 0xFF;
    }

    private static IOException same(final String name, final byte[] file) {
        return CodecRoute.same(RECORDED, name, file, PngDemuxer::new);
    }

    // NESTED TYPES
    // A PACKET THAT COUNTS ITS CLOSES
    private static final class Counted extends Packet {
        private int closes;

        private Counted(final MediaInfo.Track track, final byte[] file, final long timeMs) { super(track, ByteBuffer.wrap(file), timeMs, 40L, true); }

        @Override public void close() { this.closes++; }
    }

    @Nested
    @DisplayName("Same as recorded")
    class Parity {

        @TestFactory
        @DisplayName("Every fixture and hostile file")
        List<DynamicTest> files() throws IOException {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final Path directory: List.of(Fixtures.PNG_DIR, Fixtures.PENTEST_DIR.resolve("png"))) {
                try (final Stream<Path> entries = Files.list(directory)) {
                    for (final Path file: entries.filter(path -> path.toString().endsWith(".png")).sorted().toList())
                        tests.add(dynamicTest(file.getFileName().toString(), () -> same(file.getFileName().toString(), Fixtures.readAll(file))));
                }
            }
            assertTrue(tests.size() > 15, "the fixtures are missing");
            return tests;
        }

        @TestFactory
        @DisplayName("Every color type, depth and interlacing, with and without a transparency key")
        List<DynamicTest> layouts() {
            final List<DynamicTest> tests = new ArrayList<>();
            final byte[] palette = new byte[256 * 3];
            new Random(3).nextBytes(palette);
            for (final int[] layout: new int[][] { { 0, 1 }, { 0, 2 }, { 0, 4 }, { 0, 8 }, { 0, 16 }, { 2, 8 }, { 2, 16 }, { 3, 1 }, { 3, 2 }, { 3, 4 }, { 3, 8 }, { 4, 8 }, { 4, 16 }, { 6, 8 }, { 6, 16 } }) {
                final int color = layout[0], depth = layout[1];
                final int bits = depth * switch (color) { case 2 -> 3; case 4 -> 2; case 6 -> 4; default -> 1; };
                for (final int interlace: new int[] { 0, 1 }) {
                    final ImageBytes chunks = new ImageBytes().raw(header(61, 37, depth, color, 0, 0, interlace));
                    if (color == 3) chunks.raw(pngChunk("PLTE", Arrays.copyOf(palette, Math.min(256, 1 << depth) * 3)));
                    final byte[] data = pngChunk("IDAT", deflate(noise(61, 37, bits, interlace == 1), 6));
                    final String name = "color " + color + " depth " + depth + " interlace " + interlace;
                    tests.add(dynamicTest(name, () -> assertNull(same(name, png(chunks.bytes(), data)))));
                    final byte[] key = switch (color) { case 0 -> new byte[] { 0, 1 }; case 2 -> new byte[] { 0, 1, 0, 2, 0, 3 }; default -> new byte[] { 0, 127 }; };
                    tests.add(dynamicTest(name + " keyed", () -> assertNull(same(name + " keyed", png(chunks.bytes(), pngChunk("tRNS", key), data)))));
                }
            }
            return tests;
        }

        @TestFactory
        @DisplayName("Animations, metadata, backgrounds and broken streams, under every PNG setting")
        List<DynamicTest> streams() {
            final byte[] pixel = idat(0, 255, 0, 0, 255);
            final byte[] green = fdat(1, rows(1, 1, GREEN));
            final byte[] stream = deflate(rows(8, 8, RED), 9);
            final byte[] badCrc = pngChunk("IDAT", Arrays.copyOfRange(stream, stream.length / 2, stream.length));
            badCrc[badCrc.length - 1] ^= 1;
            final byte[] frame = fctl(0, 1, 1, 0, 0, 1, 10, 0, 0);
            final Map<String, byte[]> cases = new LinkedHashMap<>();
            cases.put("animation", animation());
            cases.put("default image", png(ihdr(1, 1, 8, 6), actl(2, 0), pixel, text("tEXt", "Title\0after the default image"), frame, green, fctl(2, 1, 1, 0, 0, 1, 10, 0, 0), green));
            cases.put("one frame", png(ihdr(1, 1, 8, 6), actl(1, 3), frame, pixel));
            cases.put("one frame after its default image", png(ihdr(1, 1, 8, 6), actl(1, 0), pixel, frame, green));
            cases.put("default image without frames", png(ihdr(1, 1, 8, 6), actl(1, 0), pixel));
            cases.put("partial first frame", png(ihdr(4, 4, 8, 2), actl(2, 1), pixel, fctl(0, 1, 1, 2, 2, 1, 10, 2, 1), fdat(1, new byte[] { 0, 1, 2, 3 }), fctl(2, 1, 1, 0, 0, 1, 10, 1, 1), fdat(3, new byte[] { 0, 1, 2, 3 })));
            cases.put("partial still", png(ihdr(4, 4, 8, 6), actl(1, 1), pixel, fctl(0, 1, 1, 2, 2, 1, 10, 0, 0), green));
            cases.put("opaque with a hole", png(ihdr(2, 1, 8, 2), actl(2, 1), fctl(0, 2, 1, 0, 0, 1, 10, 1, 0), idat(0, 1, 2, 3, 4, 5, 6), fctl(1, 1, 1, 0, 0, 1, 10, 0, 1), fdat(2, new byte[] { 0, 1, 2, 3 })));
            cases.put("late tRNS", png(ihdr(1, 1, 16, 0), actl(2, 0), frame, idat(0, 0x12, 0), pngChunk("tRNS", new byte[] { 0x12, 0 }), fctl(1, 1, 1, 0, 0, 1, 10, 0, 0), fdat(2, new byte[] { 0, 0x12, 0 })));
            cases.put("late bKGD", png(ihdr(1, 1, 8, 3), pngChunk("PLTE", new byte[] { -1, 0, 0 }), idat(0, 0), pngChunk("bKGD", new byte[] { -56 })));
            cases.put("bKGD animation", png(ihdr(4, 4, 8, 6), pngChunk("bKGD", new byte[] { 0, 9, 0, 80, 0, -1 }), actl(3, 0),
                    fctl(0, 4, 3, 0, 0, 1, 10, 1, 0), pngChunk("IDAT", deflate(rows(4, 3, 0x80FF0000), 9)), fctl(1, 2, 2, 1, 1, 1, 10, 2, 1), fdat(2, rows(2, 2, 0x4000FF00)), fctl(3, 1, 1, 3, 3, 1, 10, 0, 0), fdat(4, rows(1, 1, 0))));
            cases.put("bKGD out of range", png(ihdr(1, 1, 8, 3), pngChunk("PLTE", new byte[] { -1, 0, 0 }), pngChunk("bKGD", new byte[] { 5 }), idat(0, 0)));
            cases.put("bKGD without PLTE", png(ihdr(1, 1, 8, 3), pngChunk("bKGD", new byte[] { 5 }), idat(0, 0)));
            cases.put("gamma", png(ihdr(2, 1, 8, 6), pngChunk("gAMA", new byte[] { 0, 1, (byte) 0x86, (byte) 0xA0 }), idat(0, 64, 128, 1, 0, 0, 255, 0, 255)));
            cases.put("late gamma", png(ihdr(2, 1, 8, 6), idat(0, 64, 128, 1, 0, 0, 255, 0, 255), pngChunk("gAMA", new byte[] { 0, 1, (byte) 0x86, (byte) 0xA0 })));
            cases.put("metadata", png(ihdr(1, 1, 8, 3), pngChunk("PLTE", new byte[] { -1, 0, 0, 0, -1, 0 }), text("tEXt", "Title\0WaterMedia"), text("tEXt", "Author\0J-RAP"), text("tEXt", "\0x"),
                    pngChunk("zTXt", new ImageBytes().ascii("Comment").raw(0, 0).raw(deflate("compressed".getBytes(StandardCharsets.ISO_8859_1), 9)).bytes()),
                    pngChunk("iTXt", new ImageBytes().ascii("Source").raw(0, 0, 0, 0, 0).ascii("camera").bytes()),
                    pngChunk("iTXt", new ImageBytes().ascii("XML:com.adobe.xmp").raw(0, 0, 0, 0, 0).ascii("<dc:title><rdf:li>From XMP</rdf:li></dc:title><dc:creator><rdf:li>A</rdf:li><rdf:li>B</rdf:li></dc:creator><xmp:Label>red</xmp:Label>").bytes()),
                    pngChunk("cHRM", new ImageBytes().be32(1).be32(2).be32(3).be32(4).be32(5).be32(6).be32(7).be32(8).bytes()), pngChunk("sRGB", new byte[] { 1 }), pngChunk("sBIT", new byte[] { 5, 6, 5 }),
                    pngChunk("cICP", new byte[] { 1, 13, 0, 1 }), pngChunk("pHYs", new ImageBytes().be32(9).be32(8).u8(1).bytes()), pngChunk("hIST", new byte[] { 0, 1, 0, 2 }), pngChunk("cLLI", new byte[8]), pngChunk("mDCV", new byte[24]),
                    pngChunk("iCCP", new ImageBytes().ascii("one").raw(0, 0).raw(deflate(new byte[] { 1, 2, 3 }, 9)).bytes()), pngChunk("iCCP", new ImageBytes().ascii("two").raw(0, 0).raw(deflate(new byte[] { 4 }, 9)).bytes()),
                    pngChunk("sPLT", new ImageBytes().ascii("p").u8(0).u8(8).raw(1, 2, 3, 4, 0, 5).bytes()), pngChunk("prVt", new byte[] { 7 }), idat(0, 0),
                    pngChunk("tIME", new byte[] { 7, (byte) 0xE9, 6, 30, 23, 59, 60 }), pngChunk("eXIf", new byte[] { 'M', 'M', 0, 42, 0, 0, 0, 8 }), pngChunk("prVt", new byte[] { 8 }), text("tEXt", "Software\0after the pixels")));
            final ImageBytes crowd = new ImageBytes().raw(ihdr(1, 1, 8, 0));
            for (int i = 0; i < 260; i++) crowd.raw(text("tEXt", "Comment\0note " + i)).raw(pngChunk("prVt", new byte[] { (byte) i }));
            cases.put("metadata budgets", png(crowd.raw(idat(0, 0)).bytes()));
            cases.put("hIST without PLTE", png(ihdr(1, 1, 8, 0), pngChunk("hIST", new byte[] { 0, 1 }), idat(0, 0)));
            // REFUSALS OF THE STRUCTURE
            cases.put("only a signature", ImageBytes.PNG_SIGNATURE);
            cases.put("no IHDR", png(idat(0, 0)));
            cases.put("tRNS before IHDR", png(pngChunk("tRNS", new byte[2]), ihdr(1, 1, 8, 0), idat(0, 0)));
            cases.put("unknown critical", png(ihdr(1, 1, 8, 6), pngChunk("ZZZZ", new byte[1]), pixel));
            cases.put("unknown critical after the pixels", png(ihdr(1, 1, 8, 6), pixel, pngChunk("ZZZZ", new byte[1])));
            cases.put("misplaced PLTE", png(ihdr(1, 1, 8, 6), pixel, pngChunk("PLTE", new byte[3])));
            cases.put("chunk type bytes", png(ihdr(1, 1, 8, 6), pngChunk("\nABC", new byte[1]), pixel));
            for (final int[] bad: new int[][] { { 0, 1, 8, 6, 0, 0, 0 }, { 16_385, 1, 8, 6, 0, 0, 0 }, { 16_384, 16_384, 8, 6, 0, 0, 0 }, { 1, 1, 8, 7, 0, 0, 0 }, { 1, 1, 3, 0, 0, 0, 0 }, { 1, 1, 4, 2, 0, 0, 0 },
                    { 1, 1, 16, 3, 0, 0, 0 }, { 1, 1, 8, 1, 0, 0, 0 }, { 1, 1, 8, 5, 0, 0, 0 }, { 1, 1, 8, 6, 1, 0, 0 }, { 1, 1, 8, 6, 0, 1, 0 }, { 1, 1, 8, 6, 0, 0, 2 } })
                cases.put("IHDR " + Arrays.toString(bad), png(header(bad[0], bad[1], bad[2], bad[3], bad[4], bad[5], bad[6]), pixel));
            // REFUSALS OF ONE FRAME, IN ITS PLACE
            cases.put("invalid block in frame 3", animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), pngChunk("fdAT", new ImageBytes().be32(4).raw(0x78, 0x9C, 0x07).fill(0, 29).bytes())));
            cases.put("frame 3 out of bounds", animation(fctl(3, 64, 64, 1, 0, 1, 10, 0, 0), fdat(4, rows(64, 64, BLUE))));
            cases.put("frame 3 without size", animation(fctl(3, 0, 64, 0, 0, 1, 10, 0, 0), fdat(4, rows(64, 64, BLUE))));
            cases.put("frame 3 without data", animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0)));
            cases.put("frame 3 with a bad operation", animation(fctl(3, 64, 64, 0, 0, 1, 10, 3, 0), fdat(4, rows(64, 64, BLUE))));
            cases.put("frame 3 too short to inflate", animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), pngChunk("fdAT", new byte[8])));
            cases.put("frame 3 with a truncated fdAT", animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), pngChunk("fdAT", new byte[3])));
            cases.put("unknown critical in frame 3", animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), fdat(4, rows(64, 64, BLUE)), pngChunk("ZZZZ", new byte[1])));
            cases.put("more frames than declared", png(ihdr(1, 1, 8, 6), actl(1, 0), frame, pixel, fctl(1, 1, 1, 0, 0, 1, 10, 0, 0), green));
            cases.put("empty IDATs", png(ihdr(1, 1, 8, 0), pngChunk("IDAT", new byte[0]), pngChunk("IDAT", new byte[0])));
            cases.put("bad CRC on a later IDAT", png(ihdr(8, 8, 8, 6), pngChunk("IDAT", Arrays.copyOf(stream, stream.length / 2)), badCrc));
            cases.put("oversized", png(ihdr(1, 1, 8, 6), idat(0, 1, 2, 3, 4, 5)));
            cases.put("missing trailer", png(ihdr(8, 8, 8, 6), pngChunk("IDAT", Arrays.copyOf(stream, stream.length - 4))));
            cases.put("missing row", png(ihdr(1, 2, 8, 6), idat(0, 1, 2, 3, 4)));
            cases.put("cut row", png(ihdr(1, 2, 8, 6), idat(0, 1, 2, 3, 4, 0, 1)));
            cases.put("unknown filter", png(ihdr(1, 1, 8, 6), idat(9, 1, 2, 3, 4)));
            cases.put("preset dictionary", png(ihdr(1, 1, 8, 6), pngChunk("IDAT", new byte[] { 0x78, 0x20, 0, 0, 0, 1, 0, 0 })));
            cases.put("indexed without PLTE", png(ihdr(1, 1, 8, 3), idat(0, 0)));
            cases.put("packed indexed without PLTE", png(ihdr(1, 1, 4, 3), idat(0, 0)));

            final List<DynamicTest> tests = new ArrayList<>();
            cases.forEach((name, file) -> tests.add(dynamicTest(name, () -> {
                final boolean crc = WaterMediaConfig.codecs.png.failOnCorruptedData, bkgd = WaterMediaConfig.codecs.png.useBKGDChunk;
                try {
                    for (int setting = 0; setting < 4; setting++) {
                        WaterMediaConfig.codecs.png.failOnCorruptedData = (setting & 1) == 0;
                        WaterMediaConfig.codecs.png.useBKGDChunk = (setting & 2) != 0;
                        same(name + ", setting " + setting, file);
                    }
                } finally {
                    WaterMediaConfig.codecs.png.failOnCorruptedData = crc;
                    WaterMediaConfig.codecs.png.useBKGDChunk = bkgd;
                }
            })));
            return tests;
        }

        @Test
        @DisplayName("Files with random damage are read or refused the same way")
        void damaged() {
            final Random random = new Random(5_600);
            // KEPT AS FILES, SINCE THE DAMAGE FALLS ON OTHER BYTES WHEN ANOTHER ZLIB COMPRESSES THEM
            final byte[][] files = { Fixtures.readAll(Fixtures.RESOURCES.resolve("recorded/damaged-animation.png")), Fixtures.readAll(Fixtures.RESOURCES.resolve("recorded/damaged-noise.png")) };
            final List<String> batch = new ArrayList<>();
            final boolean previous = WaterMediaConfig.codecs.png.failOnCorruptedData;
            int refused = 0;
            try {
                WaterMediaConfig.codecs.png.failOnCorruptedData = false; // OTHERWISE THE CRC HIDES EVERYTHING BEHIND IT
                for (int round = 0; round < 3_000; round++) {
                    byte[] file = files[round % 2].clone();
                    for (int i = random.nextInt(3); i >= 0; i--) file[8 + random.nextInt(file.length - 8)] = (byte) random.nextInt(256);
                    if (random.nextInt(4) == 0) file = Arrays.copyOf(file, 8 + random.nextInt(file.length - 8));
                    final CodecRoute.Outcome outcome = CodecRoute.read("round " + round, file, PngDemuxer::new);
                    if (outcome.refusal() != null) refused++;
                    batch.addAll(outcome.lines());
                    if (round % 50 < 49) continue;
                    RECORDED.same("rounds up to " + round, List.of(Recorded.hash(batch)));
                    batch.clear();
                }
            } finally {
                WaterMediaConfig.codecs.png.failOnCorruptedData = previous;
            }
            assertTrue(refused > 300 && refused < 2_900, "the damage must reach both outcomes: " + refused);
        }
    }

    @Nested
    @DisplayName("Demuxer")
    class Reading {

        @Test
        @DisplayName("A file without the signature is refused")
        void signature() {
            for (final byte[] file: new byte[][] { {}, { (byte) 0x89, 'P' }, "GIF89a....".getBytes(StandardCharsets.US_ASCII) })
                assertTrue(assertThrows(CodecException.class, () -> new PngDemuxer(ByteBuffer.wrap(file))).getMessage().endsWith("due to missing signature"));
        }

        @Test
        @DisplayName("info() carries the shape and the metadata of the whole file, and stays readable once closed")
        void info() throws IOException {
            final PngDemuxer demuxer = new PngDemuxer(ByteBuffer.wrap(animation()));
            demuxer.close();
            final MediaInfo info = demuxer.info();
            assertEquals(Muldex.PNG, info.muldex());
            assertEquals(100 + 20 + 30 + 100 + 250, info.durationMs(), "a delay of zero plays at 100 ms");
            assertEquals(List.of("between frames"), info.metadata().comments(), "metadata behind the first frame is there from the start");
            final MediaInfo.Track track = info.video();
            assertEquals(Codec.PNG, track.codec());
            assertEquals(5, track.frameCount());
            assertEquals(3, track.repeat());
            assertEquals(10f, track.fps());
            assertTrue(track.alpha());
            assertThrows(IllegalStateException.class, demuxer::packet);
        }

        @Test
        @DisplayName("Packets carry cumulative times, their delay and a keyframe only at the start, again after a seek anywhere")
        void packetTimes() throws IOException {
            // A DIRECT READ-ONLY BUFFER WITH BYTES AROUND THE FILE
            final byte[] file = animation();
            final ByteBuffer source = ByteBuffer.allocateDirect(file.length + 20).position(7).put(file).position(7).limit(7 + file.length).asReadOnlyBuffer();
            try (final PngDemuxer demuxer = new PngDemuxer(source)) {
                assertEquals(7, source.position(), "the caller's position stays");
                for (int pass = 0; pass < 2; pass++) {
                    final List<Packet> packets = packets(demuxer);
                    final StringBuilder times = new StringBuilder();
                    for (final Packet packet: packets) {
                        times.append(packet.timeMs()).append('+').append(packet.durationMs()).append(packet.key() ? "k " : " ");
                        assertSame(demuxer.info().video(), packet.track());
                        assertEquals(0x6663544C, packet.data().getInt(4), "the data opens with its fcTL");
                    }
                    assertEquals("0+100k 100+20 120+30 150+100 250+250 ", times.toString(), "pass " + pass);
                    assertNull(demuxer.packet(), "the end stays the end");
                    assertTrue(demuxer.seek(200L), "any time goes back to the first frame");
                }
            }
            try (final PngDemuxer still = new PngDemuxer(ByteBuffer.wrap(Fixtures.readAll(Fixtures.PNG_STATIC)))) {
                assertEquals(0L, still.packet().durationMs());
                assertNull(still.packet());
                assertTrue(still.seek(0L));
                assertNotNull(still.packet());
            }
        }

        @Test
        @DisplayName("A picture seek resumes on the frame shown at that time, with its pixels")
        void pictureSeek() throws IOException {
            try (final PngDemuxer demuxer = new PngDemuxer(ByteBuffer.wrap(animation()))) {
                final List<Frame> all = new ArrayList<>();
                for (Frame frame = demuxer.frame(); frame != null; frame = demuxer.frame()) all.add(frame);
                assertEquals(5, all.size());
                for (final Frame expected: all) {
                    assertTrue(demuxer.seek(expected.timeMs() + 5L));
                    final Frame frame = demuxer.frame();
                    assertEquals(expected.timeMs(), frame.timeMs());
                    assertEquals(expected.pixels(), frame.pixels(), "frame at " + expected.timeMs());
                }
            }
        }
    }

    @Nested
    @DisplayName("Decoder")
    class Decoding {

        @Test
        @DisplayName("Packets fed in bulk after the demuxer closed, on another thread, give the same frames")
        void outlivesTheDemuxer() throws Exception {
            final PngDemuxer demuxer = new PngDemuxer(ByteBuffer.wrap(Fixtures.readAll(Fixtures.PNG_DIR.resolve("2.png"))));
            final List<Frame> expected = new ArrayList<>();
            for (Frame frame = demuxer.frame(); frame != null; frame = demuxer.frame()) expected.add(frame);
            demuxer.close();
            assertTrue(expected.size() > 5, "the fixture is an animation");

            final PngDemuxer source = new PngDemuxer(ByteBuffer.wrap(Fixtures.readAll(Fixtures.PNG_DIR.resolve("2.png"))));
            final List<Packet> packets = packets(source);
            final MediaInfo.Track track = source.info().video();
            source.close();
            final List<Frame> actual = CompletableFuture.supplyAsync(() -> {
                try (final PngDecoder decoder = new PngDecoder(track)) {
                    assertTrue(decoder.wants(), "an empty decoder wants a packet");
                    for (final Packet packet: packets) decoder.packet(packet);
                    assertFalse(decoder.wants(), "a decoder with packets to spare wants none");
                    decoder.packet(null);
                    final List<Frame> out = new ArrayList<>();
                    for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) out.add(frame.download());
                    return out;
                } catch (final IOException e) {
                    throw new AssertionError(e);
                }
            }).get();
            assertEquals(expected, actual);
        }

        @Test
        @DisplayName("flush() in the middle forgets the frames ahead and the canvas, and a first frame needs no flush() to start over")
        void flushInTheMiddle() throws IOException {
            // THE FIRST FRAME COVERS ONE PIXEL, SO WHAT A REPLAY LEAVES BEHIND WOULD SHOW AROUND IT
            final byte[] file = png(ihdr(4, 4, 8, 6), actl(3, 0), idat(0), fctl(0, 1, 1, 0, 0, 1, 10, 0, 1), fdat(1, rows(1, 1, RED)),
                    fctl(2, 2, 2, 1, 1, 1, 10, 1, 1), fdat(3, rows(2, 2, 0x80FFFFFF)), fctl(4, 1, 1, 3, 3, 1, 10, 0, 1), fdat(5, rows(1, 1, BLUE)));
            try (final PngDemuxer demuxer = new PngDemuxer(ByteBuffer.wrap(file)); final PngDecoder decoder = new PngDecoder(demuxer.info().video())) {
                final List<Packet> packets = packets(demuxer);
                assertNull(decoder.frame(), "nothing without a packet");
                final List<Frame> expected = frames(decoder, packets);
                assertEquals(3, expected.size());
                assertEquals(expected, frames(decoder, packets), "a keyframe starts over");
                for (int shown = 0; shown < 3; shown++) {
                    decoder.flush();
                    for (final Packet packet: packets) decoder.packet(packet);
                    for (int i = 0; i < shown; i++) assertEquals(expected.get(i), decoder.frame());
                    decoder.flush();
                    assertNull(decoder.frame(), "the fed frames are gone");
                    assertEquals(expected, frames(decoder, packets), "after " + shown + " frames");
                }
            }
        }

        @Test
        @DisplayName("A refused frame is thrown after the ones before it, drops the ones behind it and flush() recovers")
        void refusalInOrder() throws IOException {
            final byte[] file = animation(fctl(3, 64, 64, 0, 0, 1, 10, 0, 0), pngChunk("fdAT", new ImageBytes().be32(4).raw(0x78, 0x9C, 0x07).fill(0, 29).bytes()));
            try (final PngDemuxer demuxer = new PngDemuxer(ByteBuffer.wrap(file)); final PngDecoder decoder = new PngDecoder(demuxer.info().video())) {
                final List<Packet> packets = packets(demuxer);
                assertEquals(5, packets.size());
                for (int pass = 0; pass < 2; pass++) {
                    for (final Packet packet: packets) decoder.packet(packet);
                    assertEquals(RED, argb(decoder.frame().download(), 0));
                    assertEquals(GREEN, argb(decoder.frame().download(), 64 * 40 + 40));
                    assertThrows(CodecException.class, decoder::frame);
                    assertNull(decoder.frame(), "the pass is over");
                    decoder.packet(packets.get(3));
                    assertNull(decoder.frame(), "nothing decodes over a missing frame");
                    decoder.flush();
                }
            }
        }

        @Test
        @DisplayName("A packet that holds a whole file decodes with its own time, and is closed once, used or not")
        void foreignPackets() throws IOException {
            final byte[] file = png(ihdr(8, 8, 8, 6), pngChunk("IDAT", deflate(rows(8, 8, GREEN), 9)));
            final MediaInfo.Track track = new PngDemuxer(ByteBuffer.wrap(file)).info().video();
            final PngDecoder decoder = new PngDecoder(track);
            final Counted used = new Counted(track, file, 80L), flushed = new Counted(track, file, 120L), held = new Counted(track, file, 160L), late = new Counted(track, file, 200L);
            decoder.packet(used);
            assertEquals(0, used.closes, "its data is still to be read");
            final Frame frame = decoder.frame().download();
            assertEquals(GREEN, argb(frame, 63));
            assertEquals(80L, frame.timeMs());
            assertEquals(40L, frame.durationMs());
            decoder.packet(flushed);
            decoder.flush();
            decoder.packet(held);
            decoder.close();
            decoder.close();
            assertThrows(IllegalStateException.class, () -> decoder.packet(late));
            assertThrows(IllegalStateException.class, decoder::frame);
            assertEquals(List.of(1, 1, 1, 1), List.of(used.closes, flushed.closes, held.closes, late.closes));

            // A BROKEN FILE AND ONE OF ANOTHER SIZE
            try (final PngDecoder other = new PngDecoder(track)) {
                for (final byte[] bad: new byte[][] { new byte[9], png(ihdr(1, 1, 8, 6), idat(0, 1, 2, 3, 4)) }) {
                    final Counted packet = new Counted(track, bad, 0L);
                    assertInstanceOf(CodecException.class, CodecRoute.attempt(() -> {
                        other.packet(packet);
                        return other.frame();
                    }));
                    assertEquals(1, packet.closes);
                }
            }
        }
    }
}
