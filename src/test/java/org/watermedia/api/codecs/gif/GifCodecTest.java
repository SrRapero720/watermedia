package org.watermedia.api.codecs.gif;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.util.MediaType;
import org.watermedia.test.support.CodecRoutes;
import org.watermedia.test.support.CodecRoutes.Whole;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.Recorded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the GIF demuxer and decoder: the same frames, delays, metadata and errors as recorded over the bundled
 * animations, the hostile corpus and hand-built streams, and what only the new route has (packets on another thread, a
 * flush in the middle, times, transparency and closed packets).
 */
@DisplayName("GIF demuxer and decoder")
public class GifCodecTest {
    // UTILITY
    private static Demuxer open(final byte[] gif) throws IOException { return new GifDemuxer(ByteBuffer.wrap(gif)); }

    // EVERY STREAM OTHER TESTS BUILD, BY WHAT IT PROVES
    private static Map<String, byte[]> built() {
        final Map<String, byte[]> out = new LinkedHashMap<>();
        out.put("frame past the screen", new Gif(4, 4).frame(2, 2, 4, 4).bytes());
        for (final int disposal: new int[] { 2, 3 })
            out.put("off-canvas disposal " + disposal, new Gif(2, 2).frame(0, 0, 2, 2).gce(0, disposal).frame(5, 0, 1, 1).frame(0, 0, 1, 1).bytes());
        out.put("frame that ends early", new Gif(2, 2).gce(5, 0).frame(0, 0, 2, 2).frame(0, 0, 2, 2, 0, 1).bytes());
        out.put("partial frames", new Gif(4, 6).frame(0, 0, 4, 6).gce(5, 2).frame(1, 1, 2, 1, 1, 2).gce(5, 3).frame(0, 4, 4, 1, 0, 4).gce(5, 0).frame(3, 0, 1, 1, 0, 1).bytes());
        out.put("small frames on a large screen", smallFrames());
        out.put("stray bytes", new Gif(2, 2).frame(0, 0, 2, 2).raw(0x00, 0x99).frame(0, 0, 2, 2).raw(0x42).frame(0, 0, 2, 2).bytes());
        out.put("still with delay and loops", new Gif(2, 2).netscape(3).gce(50, 0).frame(0, 0, 2, 2).bytes());
        out.put("delays", new Gif(1, 1).gce(30, 0).frame(0, 0, 1, 1).frame(0, 0, 1, 1).gce(0, 0).frame(0, 0, 1, 1).gce(1, 0).frame(0, 0, 1, 1).gce(2, 0).frame(0, 0, 1, 1).bytes());
        for (final int loops: new int[] { 0, 1, 65_535 }) out.put("loop count " + loops, new Gif(1, 1).netscape(loops).frame(0, 0, 1, 1).frame(0, 0, 1, 1).bytes());
        out.put("metadata", new Gif(1, 1).comment("first").frame(0, 0, 1, 1).comment("second").application("WATERMDA1.0", new byte[] { 1, 2, 3 })
                .frame(0, 0, 1, 1).application("WATERMDA1.0", new byte[300]).bytes());
        final Gif comments = new Gif(1, 1);
        for (int i = 0; i < 1_100; i++) comments.comment("c" + i);
        out.put("comments past the cap", comments.frame(0, 0, 1, 1).bytes());
        out.put("application extension without header", new Gif(1, 1).raw(0x21, 0xFF, 0).frame(0, 0, 1, 1).bytes());
        final int[][] broken = { { 0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0, 9, 1, 0, 0 }, { 0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0, 2, 1, 6, 0 }, { 0x21, 0xF9, 5, 0, 0, 0, 0, 0, 0 } };
        for (int i = 0; i < broken.length; i++)
            out.put("broken third frame " + i, new Gif(2, 2).frame(0, 0, 2, 2).frame(0, 0, 2, 2).raw(broken[i]).frame(0, 0, 2, 2).frame(0, 0, 2, 2).bytes());
        final Gif frames = new Gif(1, 1);
        for (int i = 0; i <= Limits.MAX_FRAMES; i++) frames.frame(0, 0, 1, 1);
        out.put("frames past the cap", frames.bytes());
        final Gif wide = new Gif(256, 256);
        for (int i = 0; i < 6; i++) {
            wide.raw(0x2C, 0, 0, 0, 0, 0xFF, 0xFF, 0, 1, 0, 2, 255, 0x2C);
            for (int b = 1; b < 255; b++) wide.raw(0);
            for (int block = 0; block < 6; block++) {
                wide.raw(255);
                for (int b = 0; b < 255; b++) wide.raw(0);
            }
            wide.raw(0);
        }
        out.put("frames wider than the canvas", wide.bytes());
        return out;
    }

    // 24 FRAMES OF 3x2 WALKING OVER A 200x100 SCREEN WITH EVERY DISPOSAL, SO UPDATING AN OLD FRAME WRITES ONLY A FEW ROWS
    private static byte[] smallFrames() {
        final Gif gif = new Gif(200, 100).frame(0, 0, 200, 100);
        for (int i = 0; i < 24; i++) gif.gce(5, i % 4).frame(i * 8, i * 4, 3, 2, 0, 6);
        return gif.bytes();
    }

    private static List<Packet> packets(final byte[] gif) throws IOException {
        final List<Packet> out = new ArrayList<>();
        try (final Demuxer demuxer = open(gif)) {
            for (Packet packet = demuxer.packet(); packet != null; packet = demuxer.packet()) out.add(packet);
        }
        return out;
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Same as recorded")
    class Routes {

        @TestFactory
        @DisplayName("Every fixture, hostile file and hand-built stream delivers the same frames, metadata and error")
        Iterable<DynamicTest> everyFile() throws IOException {
            final Map<String, byte[]> files = new LinkedHashMap<>();
            for (final Path dir: List.of(Fixtures.GIF_DIR, Fixtures.PENTEST_DIR.resolve("gif"))) {
                try (final Stream<Path> entries = Files.list(dir)) {
                    for (final Path file: entries.sorted().toList()) files.put(file.getFileName().toString(), Fixtures.readAll(file));
                }
            }
            files.putAll(built());
            // EVERY CUT OF A STREAM WITH A FRAME, A CONTROL EXTENSION AND A COMMENT
            final byte[] cut = new Gif(2, 2).frame(0, 0, 2, 2).comment("x").gce(5, 2).frame(0, 0, 2, 2).bytes();
            for (int length = 6; length < cut.length; length++) files.put("cut at " + length, Arrays.copyOf(cut, length));
            final List<DynamicTest> tests = new ArrayList<>();
            final Recorded recorded = new Recorded("gif.txt");
            files.forEach((name, bytes) -> tests.add(dynamicTest(name, () -> CodecRoutes.same(recorded, name, bytes, GifDemuxer::new, GifDecoder::new))));
            return tests;
        }
    }

    @Nested
    @DisplayName("Demuxer")
    class Reading {

        @Test
        @DisplayName("The track names its codec, layout and whether a transparent index can leave the canvas transparent")
        void track() throws IOException {
            try (final Demuxer demuxer = open(new Gif(4, 6).frame(0, 0, 4, 6).bytes())) {
                assertEquals(Muldex.GIF, demuxer.info().muldex());
                assertEquals(Codec.GIF, demuxer.info().video().codec());
                assertEquals(MediaType.IMAGE, demuxer.info().video().kind());
                assertFalse(demuxer.info().video().alpha(), "no transparent index");
            }
            try (final Demuxer demuxer = open(new Gif(4, 6).raw(0x21, 0xF9, 4, 1, 0, 0, 0, 0).frame(1, 1, 1, 1).bytes())) {
                assertTrue(demuxer.info().video().alpha(), "a transparent index");
                assertEquals(0, demuxer.frame().pixels().get(3), "the canvas starts transparent");
            }
        }

        @Test
        @DisplayName("A seek delivers the picture that shows at that time, composed over the ones before it")
        void seek() throws IOException {
            final byte[] gif = Fixtures.readAll(Fixtures.GIF_DIR.resolve("2.gif"));
            try (final Demuxer demuxer = open(gif)) {
                final List<Frame> frames = new ArrayList<>();
                for (int f = 0; f < 9; f++) frames.add(demuxer.frame());
                assertTrue(demuxer.seek(frames.get(7).timeMs()));
                final Frame landed = demuxer.frame();
                assertEquals(frames.get(7).timeMs(), landed.timeMs());
                assertEquals(CodecRoutes.line(frames.get(7)), CodecRoutes.line(landed));
                assertEquals(frames.get(7).timeMs() + frames.get(7).durationMs(), frames.get(8).timeMs(), "times add up");
            }
        }

        @Test
        @DisplayName("Bytes without the signature are another format, not a broken GIF")
        void signature() {
            assertThrows(UnsupportedFormatException.class, () -> new GifDemuxer(ByteBuffer.wrap(new byte[32])));
            assertThrows(UnsupportedFormatException.class, () -> new GifDemuxer(ByteBuffer.allocate(0)));
        }
    }

    @Nested
    @DisplayName("Decoder")
    class Decoding {

        @Test
        @DisplayName("Every packet fed at once decodes on another thread with the demuxer closed")
        void otherThread() throws Exception {
            final byte[] gif = Fixtures.readAll(Fixtures.GIF_DIR.resolve("2.gif"));
            final List<Packet> packets = packets(gif);
            final AtomicReference<List<String>> decoded = new AtomicReference<>(List.of());
            final Thread thread = new Thread(() -> {
                try (final Decoder decoder = new GifDecoder(packets.get(0).track())) {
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
            try (final Decoder decoder = new GifDecoder(packets.get(0).track())) {
                assertEquals(CodecRoutes.decode(decoder, packets(gif)), decoded.get());
            }
        }

        @Test
        @DisplayName("A flush in the middle of a pass forgets the canvas and the next pass starts clean")
        void flush() throws IOException {
            final byte[] gif = Fixtures.readAll(Fixtures.GIF_DIR.resolve("1.gif"));
            final List<Packet> packets = packets(gif);
            try (final Decoder decoder = new GifDecoder(packets.get(0).track())) {
                final List<String> whole = CodecRoutes.decode(decoder, packets);
                // THE FRAMES AFTER THE FIFTH ARE QUEUED OR DECODING WHEN THE FLUSH COMES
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
                try (final Decoder other = new GifDecoder(packets.get(0).track())) {
                    assertEquals(CodecRoutes.decode(other, rest), CodecRoutes.decode(decoder, rest), "the rest of a pass after a flush");
                }
            }
        }

        @Test
        @DisplayName("Whole files of different sizes follow each other in one decoder, each at the time of its packet, and close once read")
        void wholeFiles() throws IOException {
            final MediaInfo.Track cover = new MediaInfo.Track(2, Codec.GIF, MediaType.IMAGE, 1, 1, null, 8, null, false, true, 0f, 0, 0, 0, 0, 0L, null, null);
            final byte[] small = new Gif(2, 2).frame(0, 0, 2, 2).bytes();
            final Packet still = new Packet(cover, ByteBuffer.wrap(small), 500L, 40L, true);
            final Packet moving = new Packet(cover, ByteBuffer.wrap(new Gif(3, 1).gce(3, 0).frame(0, 0, 3, 1).frame(0, 0, 1, 1).bytes()), 900L, 0L, true);
            final Whole last = new Whole(cover, small);
            try (final Decoder decoder = new GifDecoder(cover)) {
                for (final Packet packet: List.of(still, moving, last)) decoder.packet(packet);
                final List<String> shown = new ArrayList<>();
                for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) shown.add(frame.width() + "x" + frame.height() + " " + frame.timeMs() + "+" + frame.durationMs());
                assertEquals(List.of("2x2 500+40", "3x1 900+30", "3x1 930+100", "2x2 0+0"), shown);
                assertTrue(last.closed(), "a finished file is closed");
                assertTrue(decoder.track().cover(), "the track is still a cover");
                assertEquals(2, decoder.track().width(), "the track states the size of the file");

                final Whole dropped = new Whole(cover, small);
                decoder.packet(dropped);
                decoder.flush();
                assertTrue(dropped.closed(), "a flushed file is closed");
                final Whole broken = new Whole(cover, new byte[40]);
                assertThrows(CodecException.class, () -> decoder.packet(broken));
                assertTrue(broken.closed(), "a refused file is closed");
                final Whole pending = new Whole(cover, small);
                decoder.packet(pending);
                decoder.close();
                decoder.close();
                assertTrue(pending.closed(), "close() closes what waited");
                final Whole late = new Whole(cover, small);
                assertThrows(IllegalStateException.class, () -> decoder.packet(late));
                assertTrue(late.closed(), "a packet for a closed decoder is closed");
                assertThrows(IllegalStateException.class, decoder::frame);
            }
        }

        @Test
        @DisplayName("Feeding while it wants more decodes ahead, and a frame that changes little only writes its rows into an older picture")
        void lookaheadAndChanges() throws IOException {
            final List<Packet> packets = packets(smallFrames());
            try (final GifDecoder decoder = new GifDecoder(packets.get(0).track())) {
                assertTrue(decoder.wants(), "an empty decoder wants its first packet");
                int fed = 0;
                while (fed < packets.size() && decoder.wants()) decoder.packet(packets.get(fed++));
                assertTrue(fed < packets.size(), "the frames ahead are bounded, " + fed + " fed");
                final int pixels = 200 * 100 * 4;
                assertTrue(decoder.advance());
                final ByteBuffer held = ByteBuffer.allocate(pixels);
                decoder.copy(held, -1L);
                final long since = decoder.serial();
                while (fed < 4) decoder.packet(packets.get(fed++));
                assertTrue(decoder.advance());
                // A MARK FAR FROM THE SECOND FRAME SURVIVES THE UPDATE, SO ONLY WHAT CHANGED WAS WRITTEN
                held.put(pixels - 4, (byte) 0x77);
                decoder.copy(held, since);
                assertEquals(0x77, held.get(pixels - 4));
                held.put(pixels - 4, decoder.peek().pixels().get(pixels - 4));
                assertEquals(decoder.peek().pixels(), held);
                assertSame(packets.get(0).track(), decoder.track(), "a track that agrees with its packets stays");
            }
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
