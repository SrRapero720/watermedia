package org.watermedia.api.codecs.netpbm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.test.support.CodecRoute;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.Recorded;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies {@link NetpbmDemuxer} and {@link NetpbmDecoder} against the reader they replace over every fixture, hostile
 * file, variant and malformed header, then the one-packet contract, seeks, flushes and a decoder on its own.
 */
@DisplayName("Netpbm demuxer and decoder")
public class NetpbmCodecTest {
    private static final Recorded RECORDED = new Recorded("netpbm.txt");

    // UTILITY
    private static byte[] file(final String header, final int... raster) {
        final byte[] head = header.getBytes(StandardCharsets.ISO_8859_1);
        final byte[] out = Arrays.copyOf(head, head.length + raster.length);
        for (int i = 0; i < raster.length; i++) out[head.length + i] = (byte) raster[i];
        return out;
    }

    private static String pam(final int depth, final int maxVal, final String tuple) {
        return "P7\nWIDTH 2\nHEIGHT 1\nDEPTH " + depth + "\nMAXVAL " + maxVal + "\nTUPLTYPE " + tuple + "\nENDHDR\n";
    }

    private static IOException same(final String name, final byte[] file) {
        return CodecRoute.same(RECORDED, name, file, NetpbmDemuxer::new);
    }

    @TestFactory
    @DisplayName("Every fixture and hostile file reads as recorded")
    List<DynamicTest> files() throws IOException {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final Path directory: List.of(Fixtures.NETPBM_DIR, Fixtures.PENTEST_DIR.resolve("netpbm"))) {
            try (final Stream<Path> entries = Files.list(directory)) {
                for (final Path file: entries.filter(path -> path.toString().matches(".*\\.p[bgpa]m")).sorted().toList())
                    tests.add(dynamicTest(file.getFileName().toString(), () -> same(file.getFileName().toString(), Fixtures.readAll(file))));
            }
        }
        assertTrue(tests.size() > 14, "the fixtures are missing");
        return tests;
    }

    @TestFactory
    @DisplayName("Every variant and malformed file reads as recorded")
    List<DynamicTest> variants() {
        final List<byte[]> good = List.of(file("P1\n# two rows\n3 2\n101\n0 1 0\n"), file("P2 2 2 15\n0 15\n7 3\n"), file("P2 2 1 15 99#c\n4"), file("P3 2 1 255 255 0 0 0 0 255"),
                file("P4 9 2\n", 0xA5, 0x80, 0x5A, 0), file("P5 2 1 100\n", 40, 200), file("P5 2 1 65535\n", 255, 255, 128, 0), file("P6 2 1 1000\n", 3, 232, 1, 2, 0, 9, 0, 0, 255, 255, 1, 1),
                file("P5#x\n2#y\n1 255\n", 1, 2), file(pam(1, 1, "BLACKANDWHITE"), 0, 7), file(pam(2, 1, "BLACKANDWHITE_ALPHA"), 1, 1, 0, 0), file(pam(1, 255, "GRAYSCALE"), 1, 2),
                file(pam(2, 255, "GRAYSCALE_ALPHA"), 0x2A, 0x80, 255, 0), file(pam(3, 9, "RGB"), 1, 2, 3, 4, 5, 60), file(pam(4, 300, "RGB_ALPHA"), 0, 1, 1, 0, 0, 9, 1, 44, 1, 1, 1, 1, 0, 0, 0, 0));
        final List<byte[]> bad = List.of(file("P1 2 1 12"), file("P1 2 1 1"), file("P2 2 1 9\n123456 1"), file("P2 2 1 9\nx 1"), file("P2 2 1 9\n"), file("P1x 1 1 1"), file("P12 1 1 1 1 1"),
                file("P5 0 1 255\n"), file("P5 1 0 255\n"), file("P5 -1 1 255\n"), file("P5 1 1 0\n"), file("P5 1 1 65536\n"), file("P5 1 1 99999999999\n"), file("P5 1 1"), file("P5 16385 1 255\n"),
                file("P5 16384 16384 255\n"), file("P5 2 2 255\n", 1, 2, 3), file("P5 " + "#".repeat(5_000)), file("P7\nENDHDR\n"), file("P7\nWIDTH 1\nHEIGHT 1\nENDHDR\n"), file("P7\nWIDTH 1\nHEIGHT 1\nMAXVAL 1\nENDHDR\n"),
                file("P7\nWIDTH\nENDHDR\n"), file("P7\nWIDTH "), file(pam(4, 255, "CMYK")), file(pam(1, 255, "")), file(pam(4, 255, "RGB")), file(pam(1, 255, "BLACKANDWHITE")), file(pam(1, 255, "RGB\nTUPLTYPE RGB")),
                file(pam(1, 255, "x".repeat(300))), file(pam(1, 255, "a\rb\u0001")));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final byte[] file: good) {
            final String name = new String(file, StandardCharsets.ISO_8859_1).lines().findFirst().orElseThrow() + " good " + tests.size();
            tests.add(dynamicTest(name, () -> assertNull(same(name, file))));
        }
        for (final byte[] file: bad) {
            final String name = "bad " + tests.size();
            tests.add(dynamicTest(name, () -> assertTrue(same(name, file) instanceof CodecException)));
        }
        // RANDOM DAMAGE TO THE HEADERS OF ALL OF THEM
        tests.add(dynamicTest("damaged", () -> {
            final Random random = new Random(5_700);
            final byte[] alphabet = "0123456789 \n#PEW".getBytes(StandardCharsets.US_ASCII);
            final List<String> batch = new ArrayList<>();
            for (int round = 0; round < 5_000; round++) {
                final byte[] file = good.get(round % good.size()).clone();
                for (int i = random.nextInt(3); i >= 0; i--) file[2 + random.nextInt(file.length - 2)] = alphabet[random.nextInt(alphabet.length)];
                batch.addAll(CodecRoute.read("round " + round + " " + new String(file, StandardCharsets.ISO_8859_1), file, NetpbmDemuxer::new).lines());
                if (round % 50 < 49) continue;
                RECORDED.same("rounds up to " + round, List.of(Recorded.hash(batch)));
                batch.clear();
            }
        }));
        return tests;
    }

    @Test
    @DisplayName("Anything but P1 to P7 is refused as missing signature")
    void signature() {
        for (final String text: List.of("", "P", "P0 1 1", "P8 1 1", "X5 1 1 255\n0"))
            assertTrue(assertThrows(CodecException.class, () -> new NetpbmDemuxer(ByteBuffer.wrap(file(text)))).getMessage().endsWith("due to missing P1 to P7 signature"), text);
    }

    @Test
    @DisplayName("The file is one key packet, transparency is told apart and a seek gives it again")
    void onePacket() throws IOException {
        final byte[] file = file(pam(2, 255, "GRAYSCALE_ALPHA"), 1, 2, 3, 4);
        final ByteBuffer source = ByteBuffer.allocateDirect(file.length + 3).position(3).put(file).position(3);
        try (final NetpbmDemuxer demuxer = new NetpbmDemuxer(source)) {
            assertEquals(3, source.position(), "the caller's position stays");
            assertEquals(Muldex.NETPBM, demuxer.info().muldex());
            assertEquals(Codec.NETPBM, demuxer.info().video().codec());
            assertTrue(demuxer.info().video().alpha());
            for (int pass = 0; pass < 2; pass++) {
                final Packet packet = demuxer.packet();
                assertEquals(ByteBuffer.wrap(file), packet.data());
                assertTrue(packet.key());
                assertEquals(0L, packet.timeMs());
                assertNull(demuxer.packet());
                assertTrue(demuxer.seek(500L));
            }
        }
        assertFalse(new NetpbmDemuxer(ByteBuffer.wrap(file("P5 1 1 255\n", 9))).info().video().alpha());
    }

    @Test
    @DisplayName("The decoder works without its demuxer, takes a whole file from anyone, flushes and refuses another size")
    void decoderAlone() throws IOException {
        final byte[] file = file("P6 1 1 255\n", 1, 2, 3);
        final NetpbmDemuxer demuxer = new NetpbmDemuxer(ByteBuffer.wrap(file));
        final MediaInfo.Track track = demuxer.info().video();
        final Packet own = demuxer.packet();
        demuxer.close();
        final int[] closes = new int[1];
        final NetpbmDecoder decoder = new NetpbmDecoder(track);
        assertNull(decoder.frame(), "nothing without a packet");
        decoder.packet(own);
        decoder.packet(new Packet(track, ByteBuffer.wrap(file), 40L, 20L, true) { @Override public void close() { closes[0]++; } });
        decoder.packet(null);
        final Frame first = decoder.frame().download(), second = decoder.frame().download();
        assertEquals(ByteBuffer.wrap(new byte[] { 3, 2, 1, -1 }), first.pixels());
        assertEquals(first.pixels(), second.pixels());
        assertEquals(40L, second.timeMs());
        assertNull(decoder.frame());
        decoder.packet(new Packet(track, ByteBuffer.wrap(file), 0L, 0L, true) { @Override public void close() { closes[0]++; } });
        decoder.flush();
        assertNull(decoder.frame(), "the flushed packet is gone");
        decoder.packet(new Packet(track, ByteBuffer.wrap(file("P5 2 1 255\n", 1, 2)), 0L, 0L, true) { @Override public void close() { closes[0]++; } });
        assertThrows(CodecException.class, decoder::frame);
        assertNull(decoder.frame(), "the refused packet is gone");
        decoder.close();
        assertThrows(IllegalStateException.class, () -> decoder.packet(own));
        assertThrows(IllegalStateException.class, decoder::frame);
        assertEquals(3, closes[0], "every packet is closed once");
    }
}
