package org.watermedia.api.codecs.webp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.MediaType;
import org.watermedia.test.support.CodecRoutes;
import org.watermedia.test.support.CodecRoutes.Whole;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.ImageBytes.Bits;
import org.watermedia.test.support.Recorded;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.watermedia.test.support.ImageBytes.riff;
import static org.watermedia.test.support.ImageBytes.vp8x;
import static org.watermedia.test.support.ImageBytes.webpChunk;

/**
 * Verifies the WebP demuxer and decoder: the same frames, delays, metadata and errors as recorded over the bundled
 * stills and animation, the hostile corpus, every EXIF orientation and hand-built containers, and what only the new
 * route has (one decoder for both codecs on another thread, a flush in the middle, transparency and closed packets).
 */
@DisplayName("WebP demuxer and decoder")
public class WebpCodecTest {
    // UTILITY
    private static Demuxer open(final byte[] webp) throws IOException { return new WebpDemuxer(ByteBuffer.wrap(webp)); }

    // THE FIRST CHUNK WITH THE GIVEN NAME, ITS HEADER AND PAD BYTE INCLUDED
    private static byte[] chunkOf(final byte[] webp, final String name) {
        final ByteBuffer in = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        int at = 12;
        while (!new String(webp, at, 4, StandardCharsets.US_ASCII).equals(name)) at += 8 + ((in.getInt(at + 4) + 1) & ~1);
        return Arrays.copyOfRange(webp, at, at + 8 + ((in.getInt(at + 4) + 1) & ~1));
    }

    private static byte[] chunksOf(final Path path) {
        final byte[] file = Fixtures.readAll(path);
        return Arrays.copyOfRange(file, 12, file.length);
    }

    // AN EXIF CHUNK BEHIND THE FILE, WRAPPED INTO A VP8X CONTAINER WHEN IT IS A SIMPLE ONE
    private static byte[] withExif(final byte[] webp, final byte[] exif, final int width, final int height) {
        final byte[] chunks = Arrays.copyOfRange(webp, 12, webp.length);
        final byte[] tag = webpChunk("EXIF", exif);
        if (webp[15] != 'X') return riff(webpChunk("VP8X", vp8x(0x08, width, height)), chunks, tag);
        chunks[8] |= 0x08;
        return riff(chunks, tag);
    }

    private static byte[] anmf(final int x, final int y, final int width, final int height, final int flags, final byte[]... subChunks) {
        final ImageBytes body = new ImageBytes().le24(x / 2).le24(y / 2).le24(width - 1).le24(height - 1).le24(40).u8(flags);
        for (final byte[] sub: subChunks) body.raw(sub);
        return webpChunk("ANMF", body.bytes());
    }

    private static byte[] animation(final int width, final int height, final byte[]... frames) {
        final ImageBytes out = new ImageBytes().raw(webpChunk("VP8X", vp8x(0x12, width, height))).raw(webpChunk("ANIM", new byte[6]));
        for (final byte[] frame: frames) out.raw(frame);
        return riff(out.bytes());
    }

    // A VP8L CHUNK OF ONE COLOR: NO TRANSFORM, CACHE OR META CODES, THEN FOUR ONE-SYMBOL CODES AND A ONE-SYMBOL DISTANCE CODE
    private static byte[] solid(final int width, final int height, final int argb) {
        final Bits bits = new Bits().put(0, 3);
        for (final int symbol: new int[] { (argb >> 8) & 0xFF, (argb >> 16) & 0xFF, argb & 0xFF, argb >>> 24 }) bits.put(1, 1).put(0, 1).put(1, 1).put(symbol, 8);
        bits.put(1, 1).put(0, 1).put(0, 1).put(0, 1);
        return webpChunk("VP8L", new ImageBytes().u8(0x2F).le32((width - 1) | (height - 1) << 14 | (argb >>> 24 == 0xFF ? 0 : 1 << 28)).raw(bits.bytes()).bytes());
    }

    private static byte[] color(final int f) { return anmf(0, 0, 4, 4, 0, solid(4, 4, 0xFF_00_00_00 | 0x10_20_30 * (f + 1))); }

    // AN 800x600 ANIMATION OF LOSSY FRAMES UNDER COMPRESSED AND RAW ALPH PLANES, LOSSLESS FRAMES AND SMALLER ONES AT OFFSETS
    private static byte[] mixed() {
        final byte[] lossy = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("3.webp"));
        final byte[] lossless = Fixtures.readAll(Fixtures.WEBP_LOSSLESS_DIR.resolve("3.webp"));
        final byte[] small = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("1.webp"));
        final byte[] compressed = anmf(0, 0, 800, 600, 0x02, chunkOf(lossy, "ALPH"), chunkOf(lossy, "VP8 "));
        final byte[] opaque = anmf(0, 0, 800, 600, 0x00, chunkOf(lossless, "VP8L"));
        final byte[] raw = anmf(0, 0, 800, 600, 0x00, webpChunk("ALPH", new ImageBytes().u8(0).fill(0x80, 800 * 600).bytes()), chunkOf(lossy, "VP8 "));
        final byte[] corner = anmf(0, 0, 400, 301, 0x03, chunkOf(small, "ALPH"), chunkOf(small, "VP8 "));
        final byte[] inside = anmf(200, 150, 400, 301, 0x01, chunkOf(small, "ALPH"), chunkOf(small, "VP8 "));
        return animation(800, 600, compressed, opaque, raw, corner, inside, opaque, corner, compressed, raw, inside, opaque, compressed);
    }

    // 20 FRAMES OF 4x2 WALKING OVER A 200x100 CANVAS WITH EVERY BLEND AND DISPOSAL
    private static byte[] smallFrames() {
        final byte[][] frames = new byte[21][];
        frames[0] = anmf(0, 0, 200, 100, 0, solid(200, 100, 0xFF_20_40_60));
        for (int i = 1; i < frames.length; i++) frames[i] = anmf(i * 8, i * 4, 4, 2, i % 4, solid(4, 2, 0x80_00_00_FF + i * 0x10_00));
        return animation(200, 100, frames);
    }

    // EVERY FILE OTHER TESTS BUILD, BY WHAT IT PROVES
    private static Map<String, byte[]> built() {
        final Map<String, byte[]> out = new LinkedHashMap<>();
        final byte[] still = Fixtures.readAll(Fixtures.WEBP_LOSSLESS_DIR.resolve("4.webp"));
        final byte[] lossy = Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("1.webp"));
        final byte[] animated = Fixtures.readAll(Fixtures.WEBP_ANIMATED);
        final int bits = ByteBuffer.wrap(still).order(ByteOrder.LITTLE_ENDIAN).getInt(21);
        final byte[] small = smallFrames();
        for (int orientation = 1; orientation <= 8; orientation++) {
            out.put("still turned " + orientation, withExif(still, ImageBytes.exif(orientation), (bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1));
            out.put("animation turned " + orientation, withExif(small, ImageBytes.exif(orientation), 200, 100));
        }
        out.put("fixture turned 6", withExif(animated, ImageBytes.exif(6), 0, 0));
        out.put("mixed codecs", mixed());

        // CONTAINER AND METADATA
        final byte[] xmp = ("<x:xmpmeta><rdf:RDF><rdf:Description><dc:title><rdf:Alt><rdf:li>T</rdf:li></rdf:Alt></dc:title><dc:creator><rdf:Seq><rdf:li>WaterMedia</rdf:li></rdf:Seq>"
                + "</dc:creator><xmp:Label>animated</xmp:Label></rdf:Description></rdf:RDF></x:xmpmeta>").getBytes(StandardCharsets.UTF_8);
        final byte[] chunks = Arrays.copyOfRange(small, 12, small.length);
        out.put("metadata behind the frames", riff(chunks, webpChunk("XMP ", xmp), webpChunk("ICCP", new byte[] { 1, 2, 3 }), webpChunk("XMP ", new byte[] { 1 })));
        out.put("final chunk without padding", riff(chunks, new ImageBytes().ascii("XMP ").le32(13).ascii("<x:xmpmeta/> ").bytes()));
        out.put("bytes past the RIFF size", new ImageBytes().raw(small).fill(0x5A, 7).bytes());
        final byte[] thrice = small.clone();
        thrice[12 + 18 + 12] = 3;
        out.put("three loops", thrice);
        out.put("no ANIM chunk", riff(webpChunk("VP8X", vp8x(0x02, 4, 4)), color(0), color(1)));
        out.put("animation of one frame", animation(4, 4, color(0)));
        out.put("ALPH behind its bitstream", riff(webpChunk("VP8X", vp8x(0x10, 400, 301)), chunkOf(lossy, "VP8 "), chunkOf(lossy, "ALPH")));
        out.put("translucent still", riff(solid(5, 3, 0x40_10_20_30)));

        // GEOMETRY AND STRUCTURE
        final byte[] stream = chunksOf(Fixtures.WEBP_LOSSY_DIR.resolve("0.webp"));
        final int w = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN).getShort(14) & 0x3FFF;
        final int h = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN).getShort(16) & 0x3FFF;
        out.put("VP8 smaller than its canvas", riff(webpChunk("VP8X", vp8x(0, w + 1, h + 1)), stream));
        out.put("VP8L smaller than its canvas", riff(webpChunk("VP8X", vp8x(0, 6, 4)), solid(5, 3, -1)));
        out.put("ANMF outside the canvas", animation(16, 16, anmf(0, 0, 32, 32, 0)));
        out.put("canvas past the pixel cap", riff(webpChunk("VP8X", vp8x(0x02, 16_384, 16_384))));
        out.put("negative sub-chunk size", animation(16, 16, anmf(0, 0, 16, 16, 0, new ImageBytes().ascii("VP8 ").le32(-8).bytes())));
        out.put("ANMF without its header", animation(4, 4, color(0), webpChunk("ANMF", new byte[7]), color(1)));
        out.put("no bitstream", riff(webpChunk("VP8X", vp8x(0, 4, 4)), webpChunk("ABCD", new byte[2])));
        out.put("short VP8X", riff(webpChunk("VP8X", new byte[4])));
        out.put("unknown first chunk", riff(webpChunk("AB\1D", new byte[4])));
        final byte[][] many = new byte[4_097][];
        Arrays.fill(many, anmf(0, 0, 1, 1, 0, solid(1, 1, -1)));
        out.put("frames past the cap", animation(1, 1, many));

        // ERRORS IN THE THIRD FRAME
        final byte[] unsigned = color(2);
        unsigned[8 + 16 + 8] = 0x2E;
        out.put("broken bitstream in place", animation(4, 4, color(0), color(1), unsigned, color(3), color(4)));
        out.put("broken header in place", animation(4, 4, color(0), color(1), anmf(0, 0, 8, 8, 0, solid(8, 8, -1)), color(3), color(4)));
        out.put("truncated chunk in place", animation(4, 4, color(0), color(1), new ImageBytes().ascii("ANMF").le32(1_000).fill(0, 20).bytes()));

        // ZERO-BIT FILLS, UNSUPPORTED FEATURES
        final byte[] fill = webpChunk("VP8L", new ImageBytes().u8(0x2F).le32(1_023 | 1_023 << 14).raw(0x88, 0x88, 0x08).bytes());
        final byte[][] fills = new byte[65][];
        Arrays.fill(fills, anmf(0, 0, 1_024, 1_024, 0, fill));
        out.put("fills past the budget", animation(1_024, 1_024, fills));
        out.put("VP8 interframe", riff(webpChunk("VP8 ", new byte[] { 0x01, 0, 0, (byte) 0x9D, 0x01, 0x2A, 1, 0, 1, 0 })));
        out.put("VP8 start code", riff(webpChunk("VP8 ", new byte[] { 0x00, 0, 0, (byte) 0x9D, 0x02, 0x2A, 1, 0, 1, 0 })));
        out.put("short VP8", riff(webpChunk("VP8 ", new byte[6])));
        out.put("VP8 without size", riff(webpChunk("VP8 ", new byte[] { 0x00, 0, 0, (byte) 0x9D, 0x01, 0x2A, 0, 0, 0, 0 })));
        out.put("VP8L version", riff(webpChunk("VP8L", new byte[] { 0x2F, 0, 0, 0, 0x20 })));
        out.put("VP8L signature", riff(webpChunk("VP8L", new byte[] { 0x2E, 0, 0, 0, 0 })));
        out.put("short VP8L", riff(webpChunk("VP8L", new byte[] { 0x2F, 0 })));
        return out;
    }

    private static List<Packet> packets(final byte[] webp) throws IOException {
        final List<Packet> out = new ArrayList<>();
        try (final Demuxer demuxer = open(webp)) {
            for (Packet packet = demuxer.packet(); packet != null; packet = demuxer.packet()) out.add(packet);
        }
        return out;
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Same as recorded")
    class Routes {

        @TestFactory
        @DisplayName("Every fixture, hostile file and hand-built container delivers the same frames, metadata and error")
        Iterable<DynamicTest> everyFile() throws IOException {
            final Map<String, byte[]> files = new LinkedHashMap<>();
            for (final Path dir: List.of(Fixtures.WEBP_LOSSLESS_DIR, Fixtures.WEBP_LOSSY_DIR, Fixtures.WEBP_ANIMATED_DIR, Fixtures.PENTEST_DIR.resolve("webp"))) {
                try (final Stream<Path> entries = Files.list(dir)) {
                    for (final Path file: entries.filter(path -> path.toString().endsWith(".webp")).sorted().toList()) files.put(dir.getFileName() + "/" + file.getFileName(), Fixtures.readAll(file));
                }
            }
            files.putAll(built());
            final byte[] cut = animation(4, 4, color(0), anmf(0, 0, 2, 2, 1, solid(2, 2, -1)));
            for (int length = 12; length < cut.length; length++) files.put("cut at " + length, Arrays.copyOf(cut, length));
            final List<DynamicTest> tests = new ArrayList<>();
            final Recorded recorded = new Recorded("webp.txt");
            files.forEach((name, bytes) -> tests.add(dynamicTest(name, () -> CodecRoutes.same(recorded, name, bytes, WebpDemuxer::new, WebpDecoder::new))));
            return tests;
        }
    }

    @Nested
    @DisplayName("Demuxer")
    class Reading {

        @Test
        @DisplayName("The track is named after its first frame and states whether it can be transparent")
        void track() throws IOException {
            final Map<String, byte[]> files = new LinkedHashMap<>();
            files.put("VP8L false", riff(solid(2, 2, -1)));
            files.put("VP8L true", riff(solid(2, 2, 0x10_00_00_00)));
            files.put("VP8 false", riff(chunkOf(Fixtures.readAll(Fixtures.WEBP_LOSSY_DIR.resolve("1.webp")), "VP8 ")));
            files.put("VP8 true", mixed());
            files.forEach((expected, bytes) -> {
                try (final Demuxer demuxer = open(bytes)) {
                    final MediaInfo.Track track = demuxer.info().video();
                    assertEquals(expected, track.codec() + " " + track.alpha());
                    assertEquals(MediaType.IMAGE, track.kind());
                    assertEquals(Muldex.WEBP, demuxer.info().muldex());
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }

        @Test
        @DisplayName("Bytes without the signature are another format, not a broken WebP")
        void signature() {
            assertThrows(UnsupportedFormatException.class, () -> new WebpDemuxer(ByteBuffer.wrap(new byte[32])));
            assertThrows(UnsupportedFormatException.class, () -> new WebpDemuxer(ByteBuffer.wrap("RIFF".getBytes(StandardCharsets.US_ASCII))));
        }

        @Test
        @DisplayName("A frame the file breaks fails alone and the ones behind it still show, while a broken chunk ends the pass")
        void afterAnError() throws IOException {
            try (final Demuxer demuxer = open(built().get("broken header in place"))) {
                for (int f = 0; f < 2; f++) demuxer.frame();
                assertThrows(IOException.class, demuxer::frame);
                for (int f = 3; f < 5; f++) assertEquals((byte) (0x30 * (f + 1)), demuxer.frame().pixels().get(0), "blue of frame " + f);
                assertNull(demuxer.frame());
            }
            try (final Demuxer demuxer = open(built().get("truncated chunk in place"))) {
                for (int f = 0; f < 2; f++) demuxer.frame();
                assertThrows(IOException.class, demuxer::frame);
                assertNull(demuxer.frame());
            }
        }
    }

    @Nested
    @DisplayName("Decoder")
    class Decoding {

        @Test
        @DisplayName("One decoder serves the VP8 and VP8L frames of an animation, fed at once on another thread with the demuxer closed")
        void otherThread() throws Exception {
            final byte[] webp = mixed();
            final List<Packet> packets = packets(webp);
            final AtomicReference<List<String>> decoded = new AtomicReference<>(List.of());
            final Thread thread = new Thread(() -> {
                try (final Decoder decoder = new WebpDecoder(packets.get(0).track())) {
                    final List<String> out = new ArrayList<>();
                    for (final Packet packet: packets) decoder.packet(packet);
                    decoder.packet(null);
                    for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) out.add(CodecRoutes.line(frame.download()));
                    decoded.set(out);
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            thread.start();
            thread.join();
            try (final Decoder decoder = new WebpDecoder(packets.get(0).track())) {
                assertEquals(CodecRoutes.decode(decoder, packets(webp)), decoded.get());
            }
        }

        @Test
        @DisplayName("A flush in the middle of a pass forgets the canvas and the next pass starts clean")
        void flush() throws IOException {
            for (final byte[] webp: List.of(Fixtures.readAll(Fixtures.WEBP_ANIMATED), withExif(smallFrames(), ImageBytes.exif(7), 0, 0))) {
                final List<Packet> packets = packets(webp);
                try (final Decoder decoder = new WebpDecoder(packets.get(0).track())) {
                    final List<String> whole = CodecRoutes.decode(decoder, packets);
                    for (final Packet packet: packets) decoder.packet(packet);
                    for (int f = 0; f < 5; f++) assertEquals(whole.get(f), CodecRoutes.line(decoder.frame().download()), "frame " + f);
                    decoder.flush();
                    assertNull(decoder.frame(), "nothing is left after the flush");
                    assertEquals(whole, CodecRoutes.decode(decoder, packets), "the pass after the flush");
                    assertEquals(whole, CodecRoutes.decode(decoder, packets), "a pass without a flush");

                    // A PASS CUT IN THE MIDDLE GOES ON AS IF THE FRAMES BEFORE THE CUT NEVER EXISTED
                    decoder.packet(packets.get(0));
                    decoder.frame();
                    decoder.flush();
                    final List<Packet> rest = packets.subList(3, packets.size());
                    try (final Decoder other = new WebpDecoder(packets.get(0).track())) {
                        assertEquals(CodecRoutes.decode(other, rest), CodecRoutes.decode(decoder, rest), "the rest of a pass after a flush");
                    }
                }
            }
        }

        @Test
        @DisplayName("Whole files of different sizes and turns follow each other in one decoder and close once read")
        void wholeFiles() throws IOException {
            final MediaInfo.Track cover = MediaInfo.Track.video(1, "WEBP", 0, 0, 0f);
            final Whole still = new Whole(cover, withExif(riff(solid(5, 3, -1)), ImageBytes.exif(6), 5, 3));
            final Whole moving = new Whole(cover, animation(4, 4, color(0), color(1)));
            final Whole last = new Whole(cover, riff(solid(2, 1, -1)));
            try (final Decoder decoder = new WebpDecoder(cover)) {
                for (final Packet packet: List.of(still, moving, last)) decoder.packet(packet);
                final List<String> shown = new ArrayList<>();
                for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) shown.add(frame.width() + "x" + frame.height() + " " + frame.timeMs() + "+" + frame.durationMs());
                assertEquals(List.of("3x5 0+0", "4x4 0+40", "4x4 40+40", "2x1 0+0"), shown);
                assertTrue(still.closed() && moving.closed() && last.closed(), "finished files are closed");
                assertEquals("WEBP", decoder.track().codec(), "the track keeps its name");

                final Whole broken = new Whole(cover, new byte[40]);
                assertThrows(UnsupportedFormatException.class, () -> decoder.packet(broken));
                assertTrue(broken.closed(), "a refused file is closed");
                final Whole pending = new Whole(cover, animation(4, 4, color(0), color(1)));
                decoder.packet(pending);
                assertFalse(pending.closed(), "a file being read stays open");
                decoder.close();
                decoder.close();
                assertTrue(pending.closed(), "close() closes what waited");
                final Whole late = new Whole(cover, riff(solid(2, 1, -1)));
                assertThrows(IllegalStateException.class, () -> decoder.packet(late));
                assertTrue(late.closed(), "a packet for a closed decoder is closed");
            }
        }
    }
}
