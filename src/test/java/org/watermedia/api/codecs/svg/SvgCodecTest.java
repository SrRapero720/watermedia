package org.watermedia.api.codecs.svg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.CodecRoute;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.Recorded;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies {@link SvgDemuxer} and {@link SvgDecoder} against the reader they replace over every fixture, hostile file and
 * hand-written document, then the size cap, the one-packet contract, seeks, flushes and a decoder on its own.
 */
@DisplayName("SVG demuxer and decoder")
public class SvgCodecTest {
    private static final Recorded RECORDED = new Recorded("svg.txt");

    // UTILITY
    private static byte[] svg(final String attributes, final String body) {
        return ("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" " + attributes + ">" + body + "</svg>").getBytes(StandardCharsets.UTF_8);
    }

    private static IOException same(final String name, final byte[] file) {
        return CodecRoute.same(RECORDED, name, file, SvgDemuxer::new);
    }

    @TestFactory
    @DisplayName("Every fixture and hostile file reads as recorded")
    List<DynamicTest> files() throws IOException {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final Path directory: List.of(Fixtures.SVG_DIR, Fixtures.PENTEST_DIR.resolve("svg"))) {
            try (final Stream<Path> entries = Files.list(directory)) {
                for (final Path file: entries.filter(path -> path.toString().endsWith(".svg")).sorted().toList())
                    tests.add(dynamicTest(file.getFileName().toString(), () -> same(file.getFileName().toString(), Fixtures.readAll(file))));
            }
        }
        assertTrue(tests.size() > 10, "the fixtures are missing");
        return tests;
    }

    @TestFactory
    @DisplayName("Every hand-written document reads as recorded")
    List<DynamicTest> documents() {
        final String box = "viewBox=\"0 0 100 100\"";
        final String fill = "<rect width=\"100\" height=\"100\" fill=\"#ff0000\"/>";
        final List<byte[]> good = List.of(svg("", fill), svg("width=\"64\" height=\"32\" " + box, fill), svg("viewBox=\"0 0 40 20\"", fill), svg("width=\"3000\" height=\"7\"", fill),
                svg(box, "<rect width=\"100\" height=\"100\" fill=\"rgb( 200, 10, 10 )\"/><circle r=\"30%\" cx=\"50\" cy=\"50\" fill=\"hsl(120, 100%, 50%)\" opacity=\"0.5\"/>"),
                svg(box, "<defs><linearGradient id=\"b\"><stop offset=\"0\" stop-color=\"#ff0000\"/><stop offset=\"1\" stop-color=\"#0000ff\"/></linearGradient><linearGradient id=\"a\" xlink:href=\"#b\"/></defs><rect width=\"100\" height=\"100\" fill=\"url(#a)\"/>"),
                svg(box, "<rect x=\"70\" y=\"10\" width=\"20\" height=\"20\" fill=\"#00ff00\" transform=\"rotate(90 50 50)\"/><path d=\"M50,10 A40,40 0 0 1 50,90 Z\" fill=\"#ff0000\"/>"),
                svg(box, "<path fill-rule=\"evenodd\" d=\"M10,10 H90 V90 H10 Z M30,30 H70 V70 H30 Z\"/><line x1=\"10\" y1=\"50\" x2=\"90\" y2=\"50\" stroke=\"#ff0000\" stroke-width=\"10\"/>"),
                svg(box, "<switch><title>choice</title><rect width=\"10\" height=\"10\" fill=\"#ff0000\"/><rect width=\"10\" height=\"10\"/></switch><rect style=\"display:none\" width=\"9\" height=\"9\"/>"),
                svg(box, "<path d=\"M10,10 L90,90 L10,90 z5\" fill=\"#ff0000\"/>"));
        final List<byte[]> bad = List.of("<?xml version=\"1.0\"?><html><body>hi</body></html>".getBytes(StandardCharsets.UTF_8), new byte[0], "<svg".getBytes(StandardCharsets.UTF_8),
                svg("width=\"0\" height=\"0\"", fill), svg("width=\"-5\" height=\"5\"", fill), svg(box, "<g>".repeat(4_000) + "</g>".repeat(4_000)));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final byte[] file: good) {
            final String name = "good " + tests.size();
            tests.add(dynamicTest(name, () -> assertNull(same(name, file))));
        }
        for (final byte[] file: bad) {
            final String name = "bad " + tests.size();
            tests.add(dynamicTest(name, () -> assertTrue(same(name, file) instanceof CodecException)));
        }
        return tests;
    }

    @Test
    @DisplayName("The size cap applies when the document opens, and the picture is one key packet that a seek gives again")
    void onePacket() throws IOException {
        final byte[] file = svg("width=\"400\" height=\"200\"", "<rect width=\"400\" height=\"200\"/>");
        final int previous = WaterMediaConfig.codecs.svg.maxSize;
        final SvgDemuxer demuxer;
        try {
            WaterMediaConfig.codecs.svg.maxSize = 100;
            demuxer = new SvgDemuxer(ByteBuffer.wrap(file));
        } finally {
            WaterMediaConfig.codecs.svg.maxSize = previous;
        }
        final MediaInfo.Track track = demuxer.info().video();
        assertEquals("100x50", track.width() + "x" + track.height());
        assertEquals(Muldex.SVG, demuxer.info().muldex());
        assertEquals(Codec.SVG, track.codec());
        assertTrue(track.alpha());
        for (int pass = 0; pass < 2; pass++) {
            final Packet packet = demuxer.packet();
            assertEquals(ByteBuffer.wrap(file), packet.data());
            assertTrue(packet.key());
            assertNull(demuxer.packet());
            assertTrue(demuxer.seek(0L));
        }
        final Packet packet = demuxer.packet();
        demuxer.close();
        try (final SvgDecoder decoder = new SvgDecoder(track)) {
            decoder.packet(packet);
            assertEquals(100 * 50 * 4, decoder.frame().download().pixels().remaining(), "the packet outlives its demuxer");
        }
    }

    @Test
    @DisplayName("The decoder takes a document from anyone at the size of its track, flushes and closes each packet once")
    void decoderAlone() throws IOException {
        final byte[] red = svg("viewBox=\"0 0 1 1\"", "<rect width=\"1\" height=\"1\" fill=\"#ff0000\"/>"), blue = svg("viewBox=\"0 0 1 1\"", "<rect width=\"1\" height=\"1\" fill=\"#0000ff\"/>");
        final MediaInfo.Track track = new MediaInfo.Track(0, Codec.SVG, MediaType.IMAGE, 20, 20, PixelFormat.BGRA, 8, Colorimetry.SRGB, true, false, 0f, 1, 1, 0, 0, 0L, null, null);
        final int[] closes = new int[1];
        final SvgDecoder decoder = new SvgDecoder(track);
        assertNull(decoder.frame(), "nothing without a packet");
        for (final byte[] file: new byte[][] { red, blue }) decoder.packet(new Packet(track, ByteBuffer.wrap(file), 40L, 20L, true) { @Override public void close() { closes[0]++; } });
        decoder.packet(null);
        final Frame first = decoder.frame().download(), second = decoder.frame().download();
        assertEquals(0xFF0000 | 0xFF << 24, first.pixels().order(ByteOrder.LITTLE_ENDIAN).getInt(4 * 210), "red");
        assertEquals(0x0000FF | 0xFF << 24, second.pixels().order(ByteOrder.LITTLE_ENDIAN).getInt(4 * 210), "blue");
        assertEquals(40L, second.timeMs());
        decoder.packet(new Packet(track, ByteBuffer.wrap(red), 0L, 0L, true) { @Override public void close() { closes[0]++; } });
        decoder.flush();
        assertNull(decoder.frame(), "the flushed packet is gone");
        decoder.packet(new Packet(track, ByteBuffer.wrap(new byte[4]), 0L, 0L, true) { @Override public void close() { closes[0]++; } });
        assertThrows(CodecException.class, decoder::frame);
        decoder.close();
        assertThrows(IllegalStateException.class, () -> decoder.packet(new Packet(track, ByteBuffer.wrap(red), 0L, 0L, true)));
        assertThrows(IllegalStateException.class, decoder::frame);
        assertEquals(4, closes[0], "every packet is closed once");
        assertThrows(IllegalArgumentException.class, () -> new SvgDecoder(MediaInfo.Track.video(0, Codec.SVG, 0, 5, 0f)));
    }
}
