package org.watermedia.api.codecs.jpeg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.CodecRoutes;
import org.watermedia.test.support.CodecRoutes.Whole;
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
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the JPEG demuxer and decoder: the same picture, metadata and error as recorded over the fixtures, the
 * hostile corpus, every EXIF orientation, damaged copies and hand-built segments, and what only the new route has (the
 * file as one packet of its own or a plain one, entropy damage that waits for the decoder, and closed packets).
 */
@DisplayName("JPEG demuxer and decoder")
public class JpegCodecTest {
    // UTILITY
    // OFFSET OF THE FF BYTE OF THE FRAME HEADER, FOUND BY WALKING THE MARKER SEGMENTS THAT PRECEDE IT
    private static int sof(final byte[] jpeg) {
        int at = 2;
        while ((jpeg[at + 1] & 0xFF) != 0xC0 && (jpeg[at + 1] & 0xFF) != 0xC2) at += 2 + (((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF));
        return at;
    }

    // THE GIVEN BYTES RIGHT AFTER SOI
    private static byte[] insert(final byte[] jpeg, final byte[] bytes) {
        return new ImageBytes().raw(jpeg[0], jpeg[1]).raw(bytes).raw(Arrays.copyOfRange(jpeg, 2, jpeg.length)).bytes();
    }

    private static byte[] segment(final int marker, final byte[] payload) {
        return new ImageBytes().raw(0xFF, marker).be16(payload.length + 2).raw(payload).bytes();
    }

    private static byte[] turned(final byte[] jpeg, final int orientation) {
        return insert(jpeg, segment(0xE1, new ImageBytes().ascii("Exif").raw(0, 0).raw(ImageBytes.exif(orientation)).bytes()));
    }

    private static byte[] patch(final byte[] jpeg, final int offset, final int... values) {
        final byte[] copy = jpeg.clone();
        for (int i = 0; i < values.length; i++) copy[offset + i] = (byte) values[i];
        return copy;
    }

    // AN 8x(8 * restarts) GRAY BASELINE PICTURE OF BLOCKS ONE STEP ABOVE THEIR PREDICTION, WHICH A RESTART AFTER EACH TAKES BACK TO ZERO
    private static byte[] restarts(final int restarts, final byte[] tail) {
        final ImageBytes out = new ImageBytes().raw(0xFF, 0xD8).raw(segment(0xDB, new ImageBytes().u8(0).fill(16, 64).bytes()));
        out.raw(segment(0xC0, new ImageBytes().u8(8).be16(8 * restarts).be16(8).u8(1).raw(1, 0x11, 0).bytes()));
        out.raw(segment(0xC4, new ImageBytes().u8(0x00).u8(1).fill(0, 15).u8(1).bytes())).raw(segment(0xC4, new ImageBytes().u8(0x10).u8(1).fill(0, 15).u8(0).bytes()));
        out.raw(segment(0xDD, new byte[] { 0, 1 })).raw(segment(0xDA, new byte[] { 1, 1, 0, 0, 63, 0 }));
        for (int i = 0; i < restarts; i++) {
            out.u8(0x5F);
            if (i < restarts - 1) out.raw(0xFF, 0xD0 | i & 7);
        }
        return out.raw(tail).bytes();
    }

    // EVERY FILE OTHER TESTS BUILD, BY WHAT IT PROVES, AND DAMAGED COPIES OF THE FIXTURES
    private static Map<String, byte[]> built() {
        final Map<String, byte[]> out = new LinkedHashMap<>();
        final byte[] gray = Fixtures.readAll(Fixtures.JPEG_GRAY);
        final byte[] baseline = Fixtures.readAll(Fixtures.JPEG_BASELINE);
        final byte[] small = Fixtures.readAll(Fixtures.JPEG_DIR.resolve("4.jpg"));
        final int sof = sof(gray);
        out.put("extended sequential", patch(baseline, sof(baseline) + 1, 0xC1));
        for (int orientation = 1; orientation <= 8; orientation++) {
            out.put("gray turned " + orientation, turned(gray, orientation));
            out.put("color turned " + orientation, turned(baseline, orientation));
        }

        // METADATA AND COLOR MODEL
        out.put("comments", insert(insert(gray, segment(0xFE, "second".getBytes(StandardCharsets.ISO_8859_1))), segment(0xFE, "first".getBytes(StandardCharsets.ISO_8859_1))));
        final ImageBytes comments = new ImageBytes();
        for (int i = 0; i <= 64; i++) comments.raw(segment(0xFE, String.format(Locale.ROOT, "c%02d", i).getBytes(StandardCharsets.ISO_8859_1)));
        out.put("comments past the cap", insert(gray, comments.bytes()));
        final byte[] xmp = new ImageBytes().ascii("http://ns.adobe.com/xap/1.0/").u8(0).ascii("<x:xmpmeta><dc:title><rdf:li>T</rdf:li></dc:title><dc:creator><rdf:li>A</rdf:li></dc:creator><xmp:Label>L</xmp:Label></x:xmpmeta>").bytes();
        out.put("XMP", insert(small, segment(0xE1, xmp)));
        final byte[] second = segment(0xE2, new ImageBytes().ascii("ICC_PROFILE").u8(0).raw(2, 2, 7, 8, 9).bytes());
        out.put("ICC in two slices", insert(small, new ImageBytes().raw(second).raw(segment(0xE2, new ImageBytes().ascii("ICC_PROFILE").u8(0).raw(1, 2, 1, 2).bytes())).bytes()));
        out.put("ICC missing a slice", insert(small, second));
        final byte[] adobe = segment(0xEE, new ImageBytes().ascii("Adobe").fill(0, 7).bytes());
        out.put("Adobe RGB under JFIF", insert(small, adobe));
        // THE JFIF SEGMENT TURNED INTO ONE NOBODY READS LEAVES THE ADOBE TRANSFORM, THEN THE COMPONENT IDS, TO DECIDE
        final byte[] plain = small.clone();
        for (int at = 2; (plain[at + 1] & 0xF0) == 0xE0; at += 2 + (((plain[at + 2] & 0xFF) << 8) | (plain[at + 3] & 0xFF))) plain[at + 1] = (byte) 0xEB;
        out.put("Adobe RGB", insert(plain, adobe));
        out.put("no color evidence", plain);

        // RESTARTS AND WHAT FOLLOWS THE LAST SCAN
        out.put("restarts", restarts(20, new byte[] { (byte) 0xFF, (byte) 0xD9 }));
        out.put("restarts without end marker", restarts(3, new byte[0]));
        out.put("stuffed and filled bytes behind the scan", restarts(3, new byte[] { (byte) 0xFF, 0, 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xD9 }));
        out.put("nested SOI", restarts(3, new byte[] { 1, 2, 3, 4, 5, (byte) 0xFF, (byte) 0xD8 }));
        out.put("missing restart", drop(restarts(3, new byte[] { (byte) 0xFF, (byte) 0xD9 })));

        // REFUSALS
        for (final int process: new int[] { 0xC3, 0xC5, 0xC9, 0xCD }) out.put("process " + Integer.toHexString(process), patch(gray, sof + 1, process));
        for (final int process: new int[] { 0xC0, 0xC1, 0xC2 }) out.put("12 bits " + Integer.toHexString(process), patch(patch(gray, sof + 1, process), sof + 4, 12));
        out.put("7 bits", patch(gray, sof + 4, 7));
        out.put("height in DNL", patch(gray, sof + 5, 0, 0));
        out.put("no width", patch(gray, sof + 7, 0, 0));
        out.put("four components", patch(gray, sof + 9, 4));
        out.put("no components", patch(gray, sof + 9, 0));
        out.put("sampling 5x1", patch(gray, sof + 11, 0x51));
        out.put("quantization table 7", patch(gray, sof + 12, 7));
        out.put("another quantization table", patch(gray, sof + 12, 3));
        out.put("unknown marker", insert(gray, new byte[] { (byte) 0xFF, 0x01 }));
        out.put("no frame", new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9 });
        out.put("nothing behind SOI", new byte[] { (byte) 0xFF, (byte) 0xD8 });
        out.put("no marker", new byte[] { (byte) 0xFF, (byte) 0xD8, 1, 2, 3 });
        out.put("cut in the frame header", Arrays.copyOf(gray, sof + 6));
        // EVERY CUT OF A SMALL FILE, AND EVERY BYTE OF ITS HEADERS CHANGED
        for (int length = 2; length < small.length; length += 7) out.put("cut at " + length, Arrays.copyOf(small, length));
        for (int at = 2; at < small.length; at += 5) out.put("changed at " + at, patch(small, at, small[at] ^ 0x25));
        for (int at = 2; at < sof(baseline) + 480; at += 3) out.put("baseline changed at " + at, patch(baseline, at, baseline[at] ^ 0x12));
        return out;
    }

    // THE FILE WITHOUT ITS FIRST RESTART MARKER
    private static byte[] drop(final byte[] jpeg) {
        int at = 0;
        while ((jpeg[at] & 0xFF) != 0xFF || (jpeg[at + 1] & 0xFF) != 0xD0) at++;
        return new ImageBytes().raw(Arrays.copyOf(jpeg, at)).raw(Arrays.copyOfRange(jpeg, at + 2, jpeg.length)).bytes();
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Same as recorded")
    class Routes {

        @TestFactory
        @DisplayName("Every fixture, hostile file, damaged copy and hand-built file delivers the same picture, metadata and error")
        Iterable<DynamicTest> everyFile() throws IOException {
            final Map<String, byte[]> files = new LinkedHashMap<>();
            for (final Path dir: List.of(Fixtures.JPEG_DIR, Fixtures.PENTEST_DIR.resolve("jpeg"))) {
                try (final Stream<Path> entries = Files.list(dir)) {
                    for (final Path file: entries.filter(path -> path.toString().endsWith(".jpg")).sorted().toList()) files.put(file.getFileName().toString(), Fixtures.readAll(file));
                }
            }
            files.putAll(built());
            final List<DynamicTest> tests = new ArrayList<>();
            final Recorded recorded = new Recorded("jpeg.txt");
            files.forEach((name, bytes) -> tests.add(dynamicTest(name, () -> CodecRoutes.same(recorded, name, bytes, JpegDemuxer::new, JpegDecoder::new))));
            return tests;
        }
    }

    @Nested
    @DisplayName("Demuxer")
    class Reading {

        @Test
        @DisplayName("The track states the layout and the size already turned, and the packet is the whole file")
        void track() throws IOException {
            final byte[] file = turned(Fixtures.readAll(Fixtures.JPEG_GRAY), 6);
            try (final Demuxer demuxer = new JpegDemuxer(ByteBuffer.wrap(file))) {
                final MediaInfo.Track track = demuxer.info().video();
                assertEquals(Muldex.JPEG, demuxer.info().muldex());
                assertEquals("JPEG IMAGE GRAY 800x600 false", track.codec() + " " + track.kind() + " " + track.format() + " " + track.width() + "x" + track.height() + " " + track.alpha());
                assertEquals(ByteBuffer.wrap(file), demuxer.packet().data());
                assertNull(demuxer.packet());
                assertTrue(demuxer.seek(5_000L), "a still rewinds");
                assertTrue(demuxer.packet().key());
            }
        }

        @Test
        @DisplayName("Damaged entropy data opens and fails in the decoder, damaged headers fail to open")
        void damage() throws IOException {
            final byte[] entropy = Fixtures.readAll(Fixtures.PENTEST_DIR.resolve("jpeg/truncated-entropy.jpg"));
            try (final Demuxer demuxer = new JpegDemuxer(ByteBuffer.wrap(entropy))) {
                assertEquals(MediaType.IMAGE, demuxer.info().video().kind());
                assertThrows(CodecException.class, demuxer::frame);
            }
            final byte[] header = Fixtures.readAll(Fixtures.PENTEST_DIR.resolve("jpeg/dht-segment-overread.jpg"));
            assertThrows(CodecException.class, () -> new JpegDemuxer(ByteBuffer.wrap(header)));
            assertThrows(UnsupportedFormatException.class, () -> new JpegDemuxer(ByteBuffer.wrap(new byte[32])));
        }
    }

    @Nested
    @DisplayName("Decoder")
    class Decoding {

        @Test
        @DisplayName("Whole files of different sizes and layouts follow each other in one decoder at the time of their packets and close once decoded")
        void wholeFiles() throws IOException {
            final MediaInfo.Track cover = new MediaInfo.Track(4, Codec.JPEG, MediaType.VIDEO, 9, 9, PixelFormat.YUV420P, 8, null, false, true, 25f, 0, 0, 0, 0, 0L, "en", null);
            final byte[] gray = restarts(2, new byte[] { (byte) 0xFF, (byte) 0xD9 });
            final byte[] color = Fixtures.readAll(Fixtures.JPEG_BASELINE);
            try (final Decoder decoder = new JpegDecoder(cover)) {
                decoder.packet(new Packet(cover, ByteBuffer.wrap(color), 40L, 40L, true));
                decoder.packet(new Packet(cover, ByteBuffer.wrap(gray), 80L, 40L, true));
                final List<String> shown = new ArrayList<>();
                for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame())
                    shown.add(frame.width() + "x" + frame.height() + " " + frame.format() + " " + frame.timeMs() + "+" + frame.durationMs());
                assertEquals(List.of("127x95 BGRA 40+40", "8x16 GRAY 80+40"), shown);
                assertEquals("4 VIDEO true en", decoder.track().index() + " " + decoder.track().kind() + " " + decoder.track().cover() + " " + decoder.track().language());

                final Whole broken = new Whole(cover, new byte[40]);
                decoder.packet(broken);
                assertThrows(CodecException.class, decoder::frame);
                assertTrue(broken.closed(), "a refused file is closed");
                final Whole flushed = new Whole(cover, gray);
                decoder.packet(flushed);
                decoder.flush();
                assertTrue(flushed.closed(), "a flushed file is closed");
                assertNull(decoder.frame(), "nothing is left after the flush");
                final Whole pending = new Whole(cover, gray);
                decoder.packet(pending);
                assertFalse(pending.closed(), "a file that waits stays open");
                decoder.close();
                decoder.close();
                assertTrue(pending.closed(), "close() closes what waited");
                final Whole late = new Whole(cover, gray);
                assertThrows(IllegalStateException.class, () -> decoder.packet(late));
                assertTrue(late.closed(), "a packet for a closed decoder is closed");
            }
        }
    }
}
