package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.dds.DdsHeader;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.DdsFixture;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.PictureReader;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the reading side of {@link CodecsAPI}: every kind of source gives the same picture, streams are closed or left
 * where they were as promised, forced formats, the pixel layouts of {@code decode} and the compressed blocks of a DDS.
 */
@DisplayName("CodecsAPI reading")
public class CodecsReadTest {

    private static final Path ANIMATION = Fixtures.PNG_DIR.resolve("2.png"); // 40 SMALL FRAMES, SO SEVERAL COPIES FIT IN MEMORY

    // UTILITY
    private static byte[] bytes(final ByteBuffer buffer) {
        final byte[] out = new byte[buffer.remaining()];
        buffer.duplicate().get(out);
        return out;
    }

    // A 4x4 BC1 TEXTURE ARRAY OF ZEROED BLOCKS FOLLOWED BY THE GIVEN TRAILING BYTES
    private static ByteBuffer texture(final int slices, final byte[] trailer) {
        final int blocks = slices * PixelFormat.BC1.blockBytes();
        return ByteBuffer.allocate(DdsHeader.BYTES + blocks + trailer.length)
                .put(DdsFixture.write(4, 4, PixelFormat.BC1, slices)).put(new byte[blocks]).put(trailer).flip();
    }

    // A STREAM THAT COUNTS ITS CLOSES
    private static final class Counted extends FilterInputStream {
        private final AtomicInteger closes = new AtomicInteger();

        private Counted(final byte[] data) { super(new ByteArrayInputStream(data)); }

        @Override
        public void close() throws IOException {
            this.closes.incrementAndGet();
            super.close();
        }
    }

    // A 5x7 ARRAY OF NUMBERED BLOCKS BEHIND THREE FOREIGN BYTES
    private static ByteBuffer dds(final boolean direct, final long... delays) {
        final int size = (int) PixelFormat.BC7.frameBytes(5, 7, 8);
        final int capacity = 3 + DdsHeader.BYTES + size * 2 + 64;
        final ByteBuffer file = direct ? ByteBuffer.allocateDirect(capacity) : ByteBuffer.allocate(capacity);
        file.position(3).put(DdsFixture.write(5, 7, PixelFormat.BC7, 2));
        for (int i = 0; i < size * 2; i++) file.put((byte) i);
        if (delays.length > 0) file.put(DdsFixture.writeFooter(delays));
        return file.flip().position(3);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Sources")
    class Sources {

        @Test
        @DisplayName("bytes, a buffer with an offset, a stream and a file give the same frames, and the buffer keeps its position")
        void sameFrames(@TempDir final Path folder) throws IOException {
            final byte[] file = Fixtures.readAll(ANIMATION);
            final ImageData expected = CodecsAPI.decode(file);
            assertTrue(expected.frames().size() > 1, "the fixture is an animation");
            final ByteBuffer shifted = ByteBuffer.allocate(file.length + 7).position(7).put(file).position(7);
            final Path path = Files.write(folder.resolve("a.png"), file);
            final Counted stream = new Counted(file);
            for (final ImageData actual: new ImageData[] { CodecsAPI.decode(shifted), CodecsAPI.decode(stream), CodecsAPI.decode(path) }) {
                assertEquals(expected.frames().size(), actual.frames().size());
                assertEquals(expected.durationMs(), actual.durationMs());
                for (int i = 0; i < expected.frames().size(); i++) assertArrayEquals(bytes(expected.frames().get(i).pixels()), bytes(actual.frames().get(i).pixels()), "frame " + i);
            }
            assertEquals(7, shifted.position());
            assertTrue(stream.closes.get() > 0, "decode closes its stream");
        }

        @Test
        @DisplayName("a demuxer closes its stream, also when it cannot be opened")
        void closesStream() throws IOException {
            final Counted good = new Counted(Fixtures.readAll(Fixtures.PNG_STATIC));
            CodecsAPI.demuxer(good).close();
            assertTrue(good.closes.get() > 0);
            final Counted broken = new Counted(new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3 });
            assertThrows(IOException.class, () -> CodecsAPI.demuxer(broken));
            assertTrue(broken.closes.get() > 0);
        }

        @Test
        @DisplayName("sniff leaves the stream open where it was and refuses one that cannot go back")
        void sniffRewinds() throws IOException {
            final Counted stream = new Counted(Fixtures.readAll(Fixtures.WEBP_ANIMATED));
            assertEquals(MediaType.IMAGE, CodecsAPI.sniff(stream));
            assertEquals(0, stream.closes.get());
            assertEquals('R', stream.read(), "the first byte is still there");
            final InputStream oneWay = new FilterInputStream(stream) { @Override public boolean markSupported() { return false; } };
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.sniff(oneWay));
        }

        @Test
        @DisplayName("a long file that is no image, or a DDS for the demuxer, is refused from its first bytes")
        void refusesEarly(@TempDir final Path folder) throws IOException {
            final long[] read = { 0L };
            final byte[] ebml = { 0x1A, 0x45, (byte) 0xDF, (byte) 0xA3 };
            final InputStream endless = new InputStream() {
                @Override public int read() { return read[0] < 4 ? ebml[(int) read[0]++] & 0xFF : (int) (read[0]++ & 0x7F); }
            };
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.decode(endless));
            assertTrue(read[0] <= 64 * 1_024, read[0] + " bytes were read");
            final Path dds = Files.write(folder.resolve("a.dds"), bytes(dds(false)));
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.demuxer(dds));
        }

        @Test
        @DisplayName("P3 followed by anything but a blank or a comment is no Netpbm, so a longer signature can start with it")
        void weakSignature() {
            assertEquals(MediaType.IMAGE, CodecsAPI.sniff("P3\n1 1\n255\n0 0 0".getBytes(StandardCharsets.US_ASCII)));
            assertEquals(MediaType.UNKNOWN, CodecsAPI.sniff("P3D0....".getBytes(StandardCharsets.US_ASCII)));
        }

        @Test
        @DisplayName("a closed image decoder refuses the final null too, and a closed demuxer still tells what it held")
        void closed() throws IOException {
            for (final byte[] file: new byte[][] { Fixtures.readAll(Fixtures.PNG_STATIC), Fixtures.readAll(Fixtures.NETPBM_PPM),
                    "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"4\" height=\"3\"/>".getBytes(StandardCharsets.US_ASCII) }) {
                final Demuxer demuxer = CodecsAPI.demuxer(file);
                final Decoder decoder = demuxer.decoder(demuxer.info().video());
                demuxer.close();
                decoder.close();
                assertThrows(IllegalStateException.class, () -> decoder.packet(null), demuxer.info().muldex().name());
                assertTrue(demuxer.info().video().width() > 0);
            }
        }

        @Test
        @DisplayName("an SVG past the pixel limit shrinks to it")
        void hugeSvg() throws IOException {
            final int side = WaterMediaConfig.codecs.svg.maxSize;
            WaterMediaConfig.codecs.svg.maxSize = 10_000;
            try {
                final MediaInfo.Track track = CodecsAPI.probe("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10000\" height=\"10000\"/>".getBytes(StandardCharsets.US_ASCII)).video();
                assertTrue(Limits.fits(track.width(), track.height()), track.toString());
                assertTrue(track.width() > 8_000, "it keeps all it can: " + track);
            } finally {
                WaterMediaConfig.codecs.svg.maxSize = side;
            }
        }

        @Test
        @DisplayName("each format opens by its signature and leaves the buffer where it was, also when its body is broken")
        void formats() throws IOException {
            final Map<Muldex, Path> files = Map.of(Muldex.PNG, Fixtures.PNG_ANIMATED, Muldex.GIF, Fixtures.GIF_ANIMATED,
                    Muldex.WEBP, Fixtures.WEBP_LOSSLESS, Muldex.NETPBM, Fixtures.NETPBM_PPM, Muldex.JPEG, Fixtures.JPEG_GRAY);
            for (final Map.Entry<Muldex, Path> file: files.entrySet()) {
                final ByteBuffer source = ByteBuffer.wrap(Fixtures.readAll(file.getValue()));
                try (final Demuxer demuxer = CodecsAPI.demuxer(source)) {
                    assertEquals(file.getKey(), demuxer.info().muldex());
                    assertEquals(0, source.position(), file.getKey().name());
                    assertNotNull(demuxer.frame(), file.getKey().name());
                }
            }
            final ByteBuffer broken = ByteBuffer.wrap(new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4 });
            assertThrows(CodecException.class, () -> CodecsAPI.demuxer(broken));
            assertEquals(0, broken.position());
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.decode(new byte[] { 0x00, 0x11, 0x22, 0x33, 0x44 }));
        }

        @Test
        @DisplayName("null sources are argument errors, and sniffing a buffer leaves it where it was")
        void nulls() {
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.demuxer((ByteBuffer) null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.decode((byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.decode((InputStream) null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.sniff((ByteBuffer) null));
            final ByteBuffer source = ByteBuffer.wrap(Fixtures.readAll(Fixtures.PNG_STATIC));
            assertEquals(MediaType.IMAGE, CodecsAPI.sniff(source));
            assertEquals(0, source.position());
        }

        @Test
        @DisplayName("a forced format is the one that opens, and one that does not match fails as broken data")
        void forced() throws IOException {
            final byte[] png = Fixtures.readAll(Fixtures.PNG_STATIC);
            try (final Demuxer demuxer = CodecsAPI.demuxer(Muldex.PNG, png)) { assertEquals(Muldex.PNG, demuxer.info().muldex()); }
            assertThrows(CodecException.class, () -> CodecsAPI.demuxer(Muldex.GIF, png));
        }
    }

    @Nested
    @DisplayName("Pictures")
    class Pictures {

        @Test
        @DisplayName("decode delivers the asked layout, and refuses the ones no image comes in")
        void layouts() throws IOException {
            final byte[] png = Fixtures.readAll(Fixtures.PNG_STATIC);
            final Frame bgra = CodecsAPI.decode(png, PixelFormat.BGRA).frames().get(0);
            final Frame rgba = CodecsAPI.decode(png, PixelFormat.RGBA).frames().get(0);
            final int middle = bgra.width() * (bgra.height() / 2) * 4;
            assertEquals(bgra.pixels().get(middle), rgba.pixels().get(middle + 2), "blue");
            assertEquals(bgra.pixels().get(middle + 2), rgba.pixels().get(middle), "red");
            assertEquals(bgra.width() * bgra.height(), CodecsAPI.decode(png, PixelFormat.GRAY).frames().get(0).pixels().remaining());
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.decode(png, PixelFormat.NV12));
        }

        @Test
        @DisplayName("RGBA is BGRA with red and blue swapped on every pixel of every format, also after a rewind")
        void swapsEveryFormat() throws IOException {
            for (final Path file: List.of(Fixtures.PNG_STATIC, Fixtures.GIF_ANIMATED, Fixtures.WEBP_LOSSLESS, Fixtures.JPEG_GRAY, Fixtures.NETPBM_PPM)) {
                final byte[] swapped;
                try (final PictureReader reader = PictureReader.open(Fixtures.readAll(file), PixelFormat.BGRA)) { swapped = bytes(reader.next()); }
                for (int i = 0; i < swapped.length; i += 4) {
                    final byte blue = swapped[i];
                    swapped[i] = swapped[i + 2];
                    swapped[i + 2] = blue;
                }
                try (final PictureReader reader = PictureReader.open(Fixtures.readAll(file), PixelFormat.RGBA)) {
                    assertArrayEquals(swapped, bytes(reader.next()), file.toString());
                    assertTrue(reader.reset(), file.toString());
                    assertArrayEquals(swapped, bytes(reader.next()), file + " after a rewind");
                }
            }
        }

        @Test
        @DisplayName("the count, the delays and the duration of an animation are known before decoding it, and a still has none")
        void statesTheAnimation() throws IOException {
            for (final Path file: List.of(Fixtures.PNG_ANIMATED, Fixtures.WEBP_ANIMATED, Fixtures.GIF_ANIMATED)) {
                try (final PictureReader reader = PictureReader.open(Fixtures.readAll(file))) {
                    final long[] delays = reader.delays();
                    assertTrue(reader.frameCount() > 1, file.toString());
                    assertTrue(reader.duration() > 0L, file.toString());
                    assertEquals(Arrays.stream(delays).sum(), reader.duration(), file.toString());
                    final ImageData image = reader.readAll();
                    assertEquals(reader.frameCount(), image.frames().size(), file.toString());
                    assertEquals(reader.width(), image.width(), file.toString());
                    assertEquals(reader.height(), image.height(), file.toString());
                    assertArrayEquals(delays, PictureReader.delays(image), file.toString());
                }
            }
            final MediaInfo still = CodecsAPI.probe(Fixtures.readAll(Fixtures.PNG_STATIC));
            assertEquals(1, still.video().frameCount());
            assertEquals(0L, still.durationMs());
            assertEquals(1, still.video().repeat());
            assertTrue(CodecsAPI.probe(Fixtures.readAll(Fixtures.JPEG_GRAY)).metadata().empty(), "the gray JPEG carries no metadata");
        }

        @Test
        @DisplayName("probe states the shape without decoding")
        void probes() throws IOException {
            final byte[] file = Fixtures.readAll(ANIMATION);
            final MediaInfo info = CodecsAPI.probe(file);
            final ImageData image = CodecsAPI.decode(file);
            assertEquals(Codec.PNG, info.video().codec());
            assertEquals(image.frames().size(), info.video().frameCount());
            assertEquals(image.durationMs(), info.durationMs());
            assertNull(info.audio());
        }

        @Test
        @DisplayName("what is not an image is refused naming demuxer")
        void refusesOthers() {
            final UnsupportedFormatException refused = assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.decode(new byte[] { 0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0, 0, 0, 0 }));
            assertTrue(refused.getMessage().contains("demuxer("), refused.getMessage());
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.decode(new byte[] { 'B', 'M', 0, 0, 0, 0 }), "an image nobody here reads");
        }
    }

    @Nested
    @DisplayName("DDS")
    class Dds {

        @Test
        @DisplayName("its frames are the compressed blocks with the delays of the footer: slices of a direct buffer, one copy of a heap one")
        void blocks() throws IOException {
            for (final boolean direct: new boolean[] { true, false }) {
                final ByteBuffer file = dds(direct, 25, 75);
                final ImageData image = CodecsAPI.decode(file);
                assertEquals(3, file.position());
                assertEquals(PixelFormat.BC7, image.format());
                assertEquals(100, image.durationMs());
                assertEquals(25, image.frames().get(1).timeMs());
                assertTrue(image.frames().get(1).pixels().isDirect(), "the GPU takes direct memory");
                final int size = (int) PixelFormat.BC7.frameBytes(5, 7, 8);
                assertEquals((byte) size, image.frames().get(1).pixels().get(0), "the second slice starts after the first");
                file.put(3 + DdsHeader.BYTES, (byte) 99);
                assertEquals(direct ? 99 : 0, image.frames().get(0).pixels().get(0), "a direct buffer is shared");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "BC1", "BC3", "BC7" })
        @DisplayName("every block layout gives one frame per slice, exactly its blocks and its delay")
        void layouts(final PixelFormat format) throws IOException {
            final int size = (int) format.frameBytes(5, 7, 8);
            final ByteBuffer file = ByteBuffer.allocate(3 + DdsHeader.BYTES + size * 2 + 28);
            file.position(3).put(DdsFixture.write(5, 7, format, 2));
            for (int i = 0; i < size * 2; i++) file.put((byte) i);
            file.put(DdsFixture.writeFooter(25, 75));
            final ImageData image = CodecsAPI.decode(file.flip().position(3));
            assertSame(format, image.format());
            assertEquals(2, image.frames().size());
            assertArrayEquals(new long[] { 25L, 75L }, PictureReader.delays(image));
            for (int slice = 0; slice < 2; slice++) {
                final byte[] blocks = bytes(image.frames().get(slice).pixels());
                assertEquals(size, blocks.length);
                for (int i = 0; i < size; i++) assertEquals((byte) (slice * size + i), blocks[i], "slice " + slice + " byte " + i);
            }
        }

        @Test
        @DisplayName("probe names its codec and demuxer sends it to decode")
        void routes() throws IOException {
            assertEquals(Codec.BC7, CodecsAPI.probe(dds(false, 25, 75)).video().codec());
            assertTrue(assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.demuxer(dds(false))).getMessage().contains("decode("));
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.decode(dds(false), PixelFormat.BGRA));
        }

        @Test
        @DisplayName("truncated blocks and a negative delay are broken data")
        void broken() {
            final ByteBuffer cut = dds(false);
            assertThrows(CodecException.class, () -> CodecsAPI.decode(cut.duplicate().limit(cut.limit() - 1)));
            assertThrows(CodecException.class, () -> CodecsAPI.decode(dds(false, 25, -1)));
            // NINE 8192x8192 BC7 SLICES OF 64 MiB EACH PASS THE 512 MiB BUDGET
            assertEquals("(wm_err:5550) Failed to read the DDS due to excessive size: 603979776 bytes",
                    assertThrowsExactly(CodecException.class, () -> CodecsAPI.decode(DdsFixture.write(8_192, 8_192, PixelFormat.BC7, 9))).getMessage());
            assertEquals("(wm_err:5552) Failed to read the DDS due to invalid frame delays",
                    assertThrowsExactly(CodecException.class, () -> CodecsAPI.decode(texture(1, DdsFixture.writeFooter(-1)))).getMessage());
        }
    }
}
