package org.watermedia.api.codecs.png;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.png.ACTL;
import org.watermedia.api.codecs.common.png.FCTL;
import org.watermedia.api.codecs.common.png.FDAT;
import org.watermedia.api.codecs.common.png.IDAT;
import org.watermedia.api.codecs.common.png.IEND;
import org.watermedia.api.codecs.common.png.IHDR;
import org.watermedia.api.codecs.common.png.ITXT;
import org.watermedia.api.codecs.common.png.PngChunk;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.PictureReader;
import org.watermedia.test.support.Recorded;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the house-made PNG writer by decoding what it writes: still pictures in every accepted layout,
 * adaptive filtering, APNG animations with cropped frames, sequenced chunks, exact timing, play counts and the default
 * image a decoder without APNG support shows, the same file as recorded, metadata, conversions and the
 * contract of {@link PngEncoder} and {@link PngMuxer}.
 */
@DisplayName("PNG writer")
public class PngWriterTest {
    private static final Recorded RECORDED = new Recorded("png-writer.txt");
    private static final int FPS = 30;

    // UTILITY
    // ENCODES THE FRAMES AT THEIR TIMES, OR ONE AFTER ANOTHER WITHOUT THEM, AND COMPARES THE FILE WITH THE RECORDED ONE
    private static byte[] encode(final int width, final int height, final PixelFormat format, final int repeat, final long[] timesMs, final byte[]... frames) throws IOException {
        return encode(width, height, FPS, format, repeat, timesMs, frames);
    }

    private static byte[] encode(final int width, final int height, final int fps, final PixelFormat format, final int repeat, final long[] timesMs, final byte[]... frames) throws IOException {
        final Frame[] pictures = new Frame[frames.length];
        for (int f = 0; f < frames.length; f++) pictures[f] = timesMs == null ? Frame.of(ByteBuffer.wrap(frames[f]), width, height, format) : at(frames[f], width, height, format, timesMs[f], 0L);
        final byte[] png = write(width, height, fps, Encoding.DEFAULT.repeat(repeat), pictures);
        // THE PICTURES INFLATED, SINCE ANOTHER ZLIB COMPRESSES THE SAME ROWS INTO OTHER BYTES
        final List<String> chunks = new ArrayList<>();
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (final PngChunk chunk: chunks(png)) {
            final boolean later = chunk.type() == FDAT.SIGNATURE;
            if (later || chunk.type() == IDAT.SIGNATURE) {
                data.write(chunk.data(), later ? 4 : 0, chunk.data().length - (later ? 4 : 0));
                continue;
            }
            if (data.size() > 0) chunks.add("pixels " + Recorded.hash(ByteBuffer.wrap(new InflaterInputStream(new ByteArrayInputStream(data.toByteArray())).readAllBytes())));
            data.reset();
            chunks.add(chunk.typeName() + " " + Recorded.hash(ByteBuffer.wrap(chunk.data())));
        }
        RECORDED.same(width + "x" + height + " " + fps + " fps " + format + " plays " + repeat + " times " + Arrays.toString(timesMs) + " pixels " + Recorded.hash(Arrays.stream(frames).map(ByteBuffer::wrap).map(Recorded::hash).toList()),
                List.of(chunks.size() + " parts " + Recorded.hash(chunks)));
        return png;
    }

    // ENCODES THE PICTURES THROUGH THE ENCODER AND THE MUXER
    private static byte[] write(final int width, final int height, final float fps, final Encoding encoding, final IFrame... pictures) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final PngMuxer muxer = new PngMuxer(out, encoding);
        try (final PngEncoder encoder = new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, width, height, fps), encoding)) {
            for (int f = 0; f <= pictures.length; f++) {
                encoder.frame(f < pictures.length ? pictures[f] : null);
                for (Packet packet; (packet = encoder.packet()) != null; packet.close()) muxer.write(0, packet);
            }
        }
        muxer.finish();
        return out.toByteArray();
    }

    private static Frame at(final byte[] pixels, final int width, final int height, final PixelFormat format, final long timeMs, final long durationMs) {
        return new Frame(ByteBuffer.wrap(pixels), width, height, format, 8, Colorimetry.SRGB, timeMs, durationMs);
    }

    // DECODES IN THE LAYOUT CLOSEST TO format AND MATCHES EVERY FRAME BYTE FOR BYTE; RGB COMES BACK AS OPAQUE RGBA
    private static ImageData assertFrames(final byte[] png, final PixelFormat format, final byte[]... frames) throws IOException {
        final ImageData image = CodecsAPI.decode(png, format == PixelFormat.RGB ? PixelFormat.RGBA : format);
        assertEquals(frames.length, image.frames().size(), "frame count");
        for (int f = 0; f < frames.length; f++) {
            final byte[] expected = format == PixelFormat.RGB ? new byte[frames[f].length / 3 * 4] : frames[f];
            if (format == PixelFormat.RGB) for (int i = 0, o = 0; i < frames[f].length; i += 3, o += 4) {
                System.arraycopy(frames[f], i, expected, o, 3);
                expected[o + 3] = (byte) 0xFF;
            }
            final byte[] actual = new byte[image.frames().get(f).pixels().remaining()];
            image.frames().get(f).pixels().duplicate().get(actual);
            assertArrayEquals(expected, actual, "frame " + f);
        }
        return image;
    }

    // SPLITS A PNG FILE INTO ITS CHUNKS, CHECKING THE SIGNATURE AND EVERY CRC
    private static List<PngChunk> chunks(final byte[] png) throws IOException {
        final ByteBuffer buffer = ByteBuffer.wrap(png);
        final byte[] signature = new byte[ImageBytes.PNG_SIGNATURE.length];
        buffer.get(signature);
        assertArrayEquals(ImageBytes.PNG_SIGNATURE, signature, "the file starts with the PNG signature");
        final List<PngChunk> chunks = new ArrayList<>();
        while (buffer.hasRemaining()) {
            final PngChunk chunk = PngChunk.read(buffer);
            assertFalse(chunk.corrupted(), chunk.typeName() + " CRC");
            chunks.add(chunk);
        }
        return chunks;
    }

    // CHECKS THE APNG LAYOUT (IHDR, acTL, THE FIRST fcTL AHEAD OF IDAT, THEN fcTL AND fdAT PER FRAME, IEND) AND THE
    // SEQUENCE NUMBERS fcTL AND fdAT SHARE FROM ZERO, RETURNING EVERY fcTL IN ORDER
    private static List<FCTL> controls(final byte[] png) throws IOException {
        final List<PngChunk> chunks = chunks(png);
        assertEquals(IHDR.SIGNATURE, chunks.get(0).type(), "IHDR comes first");
        assertEquals(ACTL.SIGNATURE, chunks.get(1).type(), "acTL precedes the image data");
        assertEquals(FCTL.SIGNATURE, chunks.get(2).type(), "the first frame is the default image");
        assertEquals(IEND.SIGNATURE, chunks.get(chunks.size() - 1).type(), "IEND comes last");
        final List<FCTL> controls = new ArrayList<>();
        int sequence = 0;
        for (int i = 2; i < chunks.size() - 1; i++) {
            final PngChunk chunk = chunks.get(i);
            if (chunk.type() == FCTL.SIGNATURE) {
                final FCTL control = FCTL.convert(chunk);
                assertEquals(sequence++, control.sequence(), "fcTL sequence");
                assertEquals(FCTL.DISPOSE_OP_NONE, control.dispose(), "every frame stays as the base of the next");
                assertEquals(FCTL.BLEND_OP_SOURCE, control.blend(), "every region replaces what it covers");
                assertEquals(controls.isEmpty() ? IDAT.SIGNATURE : FDAT.SIGNATURE, chunks.get(i + 1).type(), "frame " + controls.size() + " has data");
                controls.add(control);
            } else if (chunk.type() == FDAT.SIGNATURE) {
                assertTrue(controls.size() > 1, "fdAT only carries later frames");
                assertEquals(sequence++, FDAT.convert(chunk).sequence(), "fdAT sequence");
            } else {
                assertEquals(IDAT.SIGNATURE, chunk.type(), "unexpected " + chunk.typeName());
                assertEquals(1, controls.size(), "IDAT only carries the first frame");
            }
        }
        assertEquals(controls.size(), ACTL.convert(chunks.get(1)).frameCount(), "acTL counts every frame");
        return controls;
    }

    // MATCHES THE REGION AN fcTL COVERS
    private static void assertRegion(final FCTL control, final int x, final int y, final int width, final int height) {
        assertEquals(List.of(x, y, width, height), List.of(control.xOffset(), control.yOffset(), control.width(), control.height()), "fcTL " + control.sequence() + " region");
    }

    // A SMOOTH GRADIENT OVER THE TOP HALF AND SEEDED NOISE BELOW; ANOTHER SEED CHANGES EVERY ROW
    private static byte[] picture(final int width, final int height, final int channels, final int seed) {
        final Random random = new Random(seed);
        final byte[] out = new byte[width * height * channels];
        for (int y = 0, o = 0; y < height; y++)
            for (int x = 0; x < width; x++)
                for (int c = 0; c < channels; c++, o++) out[o] = (byte) (y < height / 2 ? x * 3 + y * 5 + c * 40 + seed : random.nextInt(256));
        return out;
    }

    // COPIES A FRAME WITH THE BITS OF A RECTANGLE FLIPPED, SO EVERY BYTE IN IT CHANGES
    private static byte[] flip(final byte[] frame, final int width, final int channels, final int x, final int y, final int w, final int h) {
        final byte[] out = frame.clone();
        for (int row = y; row < y + h; row++)
            for (int i = (row * width + x) * channels; i < (row * width + x + w) * channels; i++) out[i] ^= 0x5A;
        return out;
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Still pictures")
    class Still {

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGBA", "BGRA", "RGB", "GRAY" })
        @DisplayName("One frame round-trips pixel-exact as a plain PNG without animation chunks")
        void roundTrip(final PixelFormat format) throws IOException {
            final byte[] frame = picture(37, 23, format.texelBytes(0, 8), 1);
            final byte[] png = encode(37, 23, format, 0, new long[] { 0L }, frame);

            final List<PngChunk> chunks = chunks(png);
            final IHDR header = IHDR.convert(chunks.get(0));
            assertEquals(List.of(37, 23, 8, 0), List.of(header.width(), header.height(), header.depth(), header.interlace()), "IHDR holds the size, 8-bit samples and no interlace");
            assertEquals(switch (format) {
                case RGB -> 2;
                case GRAY -> 0;
                default -> 6;
            }, header.colorType(), "BGRA is stored as RGBA");
            for (final PngChunk chunk: chunks)
                assertTrue(chunk.type() == IHDR.SIGNATURE || chunk.type() == IDAT.SIGNATURE || chunk.type() == IEND.SIGNATURE, "a still picture has no " + chunk.typeName());
            assertEquals(IEND.SIGNATURE, chunks.get(chunks.size() - 1).type(), "IEND comes last");

            final ImageData image = assertFrames(png, format, frame);
            assertArrayEquals(new long[] { 0L }, PictureReader.delays(image), "a still picture has no delay");
            assertEquals(1, image.repeat(), "a still picture plays once");
        }

        @Test
        @DisplayName("Rows pick the filter with the smallest sum and decode exactly")
        void adaptiveFiltering() throws IOException {
            // EACH BAND OF ROWS FAVOURS ONE FILTER: PAETH, SUB THEN UP, NOISE, AVERAGE AND NONE
            final int width = 64, height = 45;
            final Random random = new Random(7);
            final int[] column = new int[width];
            for (int x = 0; x < width; x++) column[x] = 128 + random.nextInt(128);
            final byte[] frame = new byte[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    final int o = y * width + x;
                    final int above = y > 0 ? frame[o - width] & 0xFF : 0;
                    if (y < 16) frame[o] = (byte) (x < width / 2 ? 7 * y : column[x]);
                    else if (y < 32) frame[o] = (byte) x;
                    else if (y < 40) frame[o] = (byte) random.nextInt(256);
                    else if (y < 44) frame[o] = (byte) (((x > 0 ? frame[o - 1] & 0xFF : 0) + above) >> 1);
                    else frame[o] = (byte) (x & 1);
                }
            }
            final byte[] png = encode(width, height, PixelFormat.GRAY, 0, new long[] { 0L }, frame);
            assertFrames(png, PixelFormat.GRAY, frame);

            final ByteArrayOutputStream zlib = new ByteArrayOutputStream();
            for (final PngChunk chunk: chunks(png)) if (chunk.type() == IDAT.SIGNATURE) zlib.writeBytes(chunk.data());
            final byte[] filtered = new InflaterInputStream(new ByteArrayInputStream(zlib.toByteArray())).readAllBytes();
            assertEquals((width + 1) * height, filtered.length, "one filter type byte leads every row");
            for (int y = 1; y < 16; y++) assertEquals(4, filtered[y * (width + 1)], "row " + y + " takes Paeth");
            assertEquals(1, filtered[16 * (width + 1)], "the first ramp row takes Sub");
            for (int y = 17; y < 32; y++) assertEquals(2, filtered[y * (width + 1)], "row " + y + " repeats the one above and takes Up");
            for (int y = 40; y < 44; y++) assertEquals(3, filtered[y * (width + 1)], "row " + y + " takes Average");
            assertEquals(0, filtered[44 * (width + 1)], "the row of zeros and ones takes None");
        }
    }

    @Nested
    @DisplayName("Animation")
    class Animation {

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGBA", "BGRA", "RGB", "GRAY" })
        @DisplayName("Every frame round-trips pixel-exact with cropped regions, millisecond delays and the exact length")
        void roundTrip(final PixelFormat format) throws IOException {
            final int channels = format.texelBytes(0, 8);
            final byte[] first = picture(48, 32, channels, 1);
            final byte[] moved = flip(first, 48, channels, 10, 5, 6, 4);
            final byte[] fresh = picture(48, 32, channels, 2);
            final byte[] corner = flip(fresh, 48, channels, 47, 31, 1, 1);
            final byte[] spread = flip(flip(corner, 48, channels, 0, 0, 1, 1), 48, channels, 47, 31, 1, 1);
            final long[] timesMs = { 0L, 33L, 67L, 100L, 180L, 251L };
            final byte[] png = encode(48, 32, format, 0, timesMs, first, moved, moved, fresh, corner, spread);

            final List<FCTL> controls = controls(png);
            assertRegion(controls.get(0), 0, 0, 48, 32);
            assertRegion(controls.get(1), 10, 5, 6, 4);
            assertRegion(controls.get(2), 0, 0, 1, 1);
            assertRegion(controls.get(3), 0, 0, 48, 32);
            assertRegion(controls.get(4), 47, 31, 1, 1);
            assertRegion(controls.get(5), 0, 0, 48, 32);

            final ImageData image = assertFrames(png, format, first, moved, moved, fresh, corner, spread);
            final long totalUs = timesMs[5] * 1_000L + 1_000_000L / FPS;
            for (int f = 0; f < timesMs.length; f++) {
                final long durationUs = (f + 1 < timesMs.length ? timesMs[f + 1] * 1_000L : totalUs) - timesMs[f] * 1_000L;
                assertTrue(Math.abs(PictureReader.delays(image)[f] * 1_000L - durationUs) < 1_000L, "frame " + f + " lasts " + PictureReader.delays(image)[f] + " ms for " + durationUs + " us");
            }
            assertEquals(Math.floorDiv(totalUs + 500L, 1_000L), image.durationMs(), "the rounding never drifts the animation length");
            assertEquals(ImageData.REPEAT_FOREVER, image.repeat(), "repeat 0 plays forever");
        }

        @ParameterizedTest(name = "{0} plays")
        @ValueSource(ints = { 0, 1, 3 })
        @DisplayName("The repeat count becomes the acTL play count")
        void repeat(final int plays) throws IOException {
            final byte[] png = encode(8, 8, PixelFormat.RGBA, plays, new long[] { 0L, 100L }, picture(8, 8, 4, 1), picture(8, 8, 4, 2));
            assertEquals(plays, ACTL.convert(chunks(png).get(1)).repeat(), "acTL counts the plays");
            assertEquals(plays, CodecsAPI.decode(png).repeat(), "the decoder reads the plays back, 0 for forever");
        }

        @Test
        @DisplayName("Unchanged and slightly changed frames store only their changed region")
        void croppedFrames() throws IOException {
            final byte[] first = picture(64, 64, 4, 3);
            final byte[] pixel = first.clone();
            // ONLY THE ALPHA OF PIXEL (10, 20)
            pixel[(20 * 64 + 10) * 4 + 3] ^= 1;
            final byte[] block = flip(pixel, 64, 4, 40, 50, 5, 3);
            final byte[] png = encode(64, 64, PixelFormat.RGBA, 0, new long[] { 0L, 40L, 80L, 120L }, first, first, pixel, block);

            final List<FCTL> controls = controls(png);
            assertRegion(controls.get(0), 0, 0, 64, 64);
            assertRegion(controls.get(1), 0, 0, 1, 1);
            assertRegion(controls.get(2), 10, 20, 1, 1);
            assertRegion(controls.get(3), 40, 50, 5, 3);
            assertFrames(png, PixelFormat.RGBA, first, first, pixel, block);
            final byte[] still = encode(64, 64, PixelFormat.RGBA, 0, new long[] { 0L }, first);
            assertTrue(png.length < still.length * 2L, "four frames take " + png.length + " bytes, one full frame " + still.length);
        }

        @Test
        @DisplayName("Large frames split their data across sequenced IDAT and fdAT chunks")
        void largeFrames() throws IOException {
            final byte[] first = picture(300, 300, 4, 4);
            final byte[] second = picture(300, 300, 4, 5);
            final byte[] png = encode(300, 300, PixelFormat.RGBA, 0, new long[] { 0L, 50L }, first, second);
            controls(png);
            final List<PngChunk> chunks = chunks(png);
            assertTrue(chunks.stream().filter(chunk -> chunk.type() == IDAT.SIGNATURE).count() > 1, "the first frame spans several IDAT");
            assertTrue(chunks.stream().filter(chunk -> chunk.type() == FDAT.SIGNATURE).count() > 1, "the second frame spans several fdAT");
            assertFrames(png, PixelFormat.RGBA, first, second);
        }

        @Test
        @DisplayName("Long pauses switch to a coarser delay unit and keep their length")
        void longPauses() throws IOException {
            final long[] timesMs = { 0L, 70_000L, 2_070_000L };
            final byte[] png = encode(4, 4, PixelFormat.RGBA, 0, timesMs, picture(4, 4, 4, 1), picture(4, 4, 4, 2), picture(4, 4, 4, 3));
            final List<FCTL> controls = controls(png);
            final List<List<Integer>> delays = new ArrayList<>();
            for (final FCTL control: controls) delays.add(List.of(control.delayNum() & 0xFFFF, control.delayDen() & 0xFFFF));
            // 70 s IN HUNDREDTHS AND 2000 s IN TENTHS FIT 16 BITS, WHERE MILLISECONDS WOULD NOT; THE LAST LASTS 1 / fps
            assertEquals(List.of(List.of(7_000, 100), List.of(20_000, 10), List.of(33, 1_000)), delays, "fcTL delays as numerator and denominator");
            assertArrayEquals(new long[] { 70_000L, 2_000_000L, 33L }, PictureReader.delays(CodecsAPI.decode(png)), "delays in ms");
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGBA", "BGRA", "RGB", "GRAY" })
        @DisplayName("A decoder without APNG support, the JDK's, shows the first frame")
        void defaultImage(final PixelFormat format) throws IOException {
            final int channels = format.texelBytes(0, 8);
            final byte[] first = picture(300, 200, channels, 6);
            final byte[] png = encode(300, 200, format, 0, new long[] { 0L, 100L }, first, picture(300, 200, channels, 7));
            final BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
            // THE RASTER HANDS BACK RGBA ORDER, SO A BGRA SOURCE TRADES ITS RED AND BLUE
            final int[] expected = new int[first.length];
            for (int i = 0; i < first.length; i++) expected[i] = first[format == PixelFormat.BGRA && (i & 1) == 0 ? i ^ 2 : i] & 0xFF;
            assertArrayEquals(expected, image.getRaster().getPixels(0, 0, 300, 200, (int[]) null), "the JDK decoder shows the first frame");
        }
    }

    @Nested
    @DisplayName("Timing")
    class Timing {

        @ParameterizedTest(name = "{0} fps")
        @ValueSource(ints = { 24, 60, 144 })
        @DisplayName("Untimed pictures follow the frame rate without drifting")
        void untimed(final int fps) throws IOException {
            final byte[][] frames = new byte[fps * 2][];
            for (int f = 0; f < frames.length; f++) frames[f] = picture(4, 4, 4, f);
            final ImageData image = CodecsAPI.decode(encode(4, 4, fps, PixelFormat.RGBA, 0, null, frames));
            long sum = 0L;
            for (final FCTL control: controls(encode(4, 4, fps, PixelFormat.RGBA, 0, null, frames))) sum += control.delayNum() & 0xFFFF;
            assertEquals(2_000L, sum, 1L, "two seconds of pictures");
            assertEquals(frames.length, image.frames().size(), "frame count");
        }

        @Test
        @DisplayName("The last picture lasts its own duration, and the others until the next one")
        void lastDuration() throws IOException {
            final byte[] png = write(4, 4, FPS, Encoding.DEFAULT, at(picture(4, 4, 4, 1), 4, 4, PixelFormat.RGBA, 0L, 900L), at(picture(4, 4, 4, 2), 4, 4, PixelFormat.RGBA, 40L, 250L));
            assertArrayEquals(new long[] { 40L, 250L }, PictureReader.delays(CodecsAPI.decode(png)), "delays in ms");
        }

        @Test
        @DisplayName("Packets carry their time, their duration and which one opens the file")
        void packets() throws IOException {
            try (final PngEncoder encoder = new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 4, 4, 60f), null)) {
                // FED WITHOUT READING, SO THEY QUEUE
                for (int f = 0; f < 4; f++) encoder.frame(Frame.of(ByteBuffer.wrap(picture(4, 4, 4, f)), 4, 4, PixelFormat.RGBA));
                encoder.frame(null);
                encoder.frame(null);
                long end = 0L;
                for (int f = 0; f < 4; f++) {
                    final Packet packet = encoder.packet();
                    assertSame(encoder.track(), packet.track(), "track of packet " + f);
                    assertEquals(Math.round(f * 1_000 / 60.0), packet.timeMs(), "time of packet " + f);
                    assertEquals(end, packet.timeMs(), "packet " + f + " follows the one before");
                    assertEquals(f == 0, packet.key(), "only the first packet stands alone");
                    end += packet.durationMs();
                }
                assertEquals(67L, end, "four frames at 60 fps");
                assertNull(encoder.packet(), "nothing is left");
            }
        }
    }

    @Nested
    @DisplayName("Conversion")
    class Conversion {

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGBA", "BGRA", "GRAY" })
        @DisplayName("Pictures of another size are scaled to the one of the track")
        void otherSize(final PixelFormat format) throws IOException {
            final byte[] exact = picture(20, 12, format.texelBytes(0, 8), 1);
            final Frame large = Frame.of(ByteBuffer.wrap(picture(40, 24, format.texelBytes(0, 8), 2)), 40, 24, format);
            final byte[] scaled = new byte[exact.length];
            try (final Resampler resampler = Resampler.frames(format, 20, 12)) { resampler.frame(large).pixels().get(scaled); }
            assertFrames(write(20, 12, FPS, Encoding.DEFAULT, large, Frame.of(ByteBuffer.wrap(exact), 20, 12, format)), format, scaled, exact);
        }

        @Test
        @DisplayName("Pictures of another layout join the one the first settled")
        void otherLayout() throws IOException {
            final byte[] rgba = picture(8, 8, 4, 1), other = picture(8, 8, 4, 2), swapped = other.clone();
            for (int i = 0; i < swapped.length; i += 4) {
                swapped[i] = other[i + 2];
                swapped[i + 2] = other[i];
            }
            assertFrames(write(8, 8, FPS, Encoding.DEFAULT.lossless(true).alpha(true), Frame.of(ByteBuffer.wrap(rgba), 8, 8, PixelFormat.RGBA), Frame.of(ByteBuffer.wrap(swapped), 8, 8, PixelFormat.BGRA)), PixelFormat.RGBA, rgba, other);
        }

        @Test
        @DisplayName("Color after a gray picture turns gray, and is refused when nothing may be lost")
        void reduced() throws IOException {
            final Frame gray = Frame.of(ByteBuffer.wrap(picture(8, 8, 1, 1)), 8, 8, PixelFormat.GRAY);
            final Frame color = Frame.of(ByteBuffer.wrap(picture(8, 8, 4, 2)), 8, 8, PixelFormat.BGRA);
            final byte[] reduced = new byte[64];
            try (final Resampler resampler = Resampler.frames(PixelFormat.GRAY)) { resampler.frame(color).pixels().get(reduced); }
            assertFrames(write(8, 8, FPS, Encoding.DEFAULT, gray, color), PixelFormat.GRAY, picture(8, 8, 1, 1), reduced);
            assertThrows(UnsupportedFormatException.class, () -> write(8, 8, FPS, Encoding.DEFAULT.lossless(true), gray, color), "lossless");
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @EnumSource(value = PixelFormat.class, names = { "RGB", "GRAY" })
        @DisplayName("Asking for transparency settles RGBA even when the first picture has none")
        void alphaSettlesRgba(final PixelFormat format) throws IOException {
            final Frame opaque = Frame.of(ByteBuffer.wrap(picture(8, 8, format.texelBytes(0, 8), 1)), 8, 8, format);
            final byte[] first = new byte[256], second = picture(8, 8, 4, 2);
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) { resampler.frame(opaque).pixels().get(first); }
            assertFrames(write(8, 8, FPS, Encoding.DEFAULT.lossless(true).alpha(true), opaque, Frame.of(ByteBuffer.wrap(second), 8, 8, PixelFormat.RGBA)), PixelFormat.RGBA, first, second);
        }

        @Test
        @DisplayName("A picture is read during the call, from its position, direct or outside RAM")
        void readDuringTheCall() throws IOException {
            final byte[] first = picture(8, 8, 4, 1), second = picture(8, 8, 4, 2);
            final ByteBuffer shared = ByteBuffer.allocateDirect(first.length + 7).position(7);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final PngMuxer muxer = new PngMuxer(out, null);
            try (final PngEncoder encoder = new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 8, 8, FPS), null)) {
                shared.put(7, first);
                encoder.frame(Frame.of(shared, 8, 8, PixelFormat.RGBA));
                shared.put(7, second);
                encoder.frame(new Remote(Frame.of(shared, 8, 8, PixelFormat.RGBA)));
                shared.put(7, new byte[first.length]);
                encoder.frame(null);
                for (Packet packet; (packet = encoder.packet()) != null;) muxer.write(0, packet);
            }
            muxer.finish();
            assertEquals(7, shared.position(), "the buffer stays where it was");
            assertFrames(out.toByteArray(), PixelFormat.RGBA, first, second);
        }
    }

    @Nested
    @DisplayName("Metadata")
    class Metadata {

        @Test
        @DisplayName("Latin-1 texts go as tEXt and the rest as iTXt, and all of them read back")
        void texts() throws IOException {
            final String comment = "x".repeat(100_000);
            final MediaMetadata metadata = new MediaMetadata().title("Canción").author("Ana").author("水").description("Two\nlines").copyright("© 2026")
                    .software("WaterMedia").creationTime("2026-12-30").comment(comment).comment("second");
            for (int count = 1; count <= 2; count++) {
                final Frame[] pictures = new Frame[count];
                for (int f = 0; f < count; f++) pictures[f] = Frame.of(ByteBuffer.wrap(picture(8, 8, 4, f)), 8, 8, PixelFormat.RGBA);
                final byte[] png = write(8, 8, FPS, Encoding.DEFAULT.metadata(metadata), pictures);
                assertEquals(1L, chunks(png).stream().filter(chunk -> chunk.type() == ITXT.SIGNATURE).count(), "only one text is not Latin-1");
                try (final PictureReader reader = PictureReader.open(ByteBuffer.wrap(png))) {
                    assertEquals(count, reader.frameCount(), "the pictures survive");
                    assertEquals("Canción", reader.metadata().title());
                    assertEquals(List.of("Ana", "水"), reader.metadata().authors());
                    assertEquals("Two\nlines", reader.metadata().description());
                    assertEquals("© 2026", reader.metadata().copyright());
                    assertEquals("WaterMedia", reader.metadata().software());
                    assertEquals("2026-12-30", reader.metadata().creationTime());
                    assertEquals(List.of(comment, "second"), reader.metadata().comments());
                }
            }
        }
    }

    @Nested
    @DisplayName("Contract")
    class Contract {

        @Test
        @DisplayName("Finishing without pictures throws IllegalStateException and writes nothing, and dropping closes the stream")
        void noFrames() throws IOException {
            final CountingStream out = new CountingStream();
            final PngMuxer muxer = new PngMuxer(out, null);
            assertThrows(IllegalStateException.class, muxer::finish, "finishing without pictures throws");
            muxer.discard();
            assertEquals(1, out.closes, "dropping closes the stream");
            assertEquals(0, out.size(), "nothing is written");
            final CountingStream base = new CountingStream();
            assertThrows(IllegalStateException.class, new PngMuxer(base, null)::close, "closing without data throws");
            assertEquals(1, base.closes, "the failed close still closes the stream");
        }

        @Test
        @DisplayName("Finishing closes the stream once")
        void closesStream() throws IOException {
            final CountingStream out = new CountingStream();
            final PngMuxer muxer = new PngMuxer(out, null);
            try (final PngEncoder encoder = new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 4, 4, FPS), null)) {
                encoder.frame(Frame.of(ByteBuffer.wrap(picture(4, 4, 4, 1)), 4, 4, PixelFormat.RGBA));
                encoder.frame(null);
                muxer.write(0, encoder.packet());
            }
            assertEquals(0, out.size(), "the frame count goes first, so nothing is written yet");
            muxer.finish();
            assertEquals(1, out.closes, "the stream closes once");
            assertFrames(out.toByteArray(), PixelFormat.RGBA, picture(4, 4, 4, 1));
        }

        @Test
        @DisplayName("Copies and packets of anyone else are refused")
        void foreignPackets() {
            final PngMuxer muxer = new PngMuxer(new ByteArrayOutputStream(), null);
            final MediaInfo.Track track = MediaInfo.Track.video(0, Codec.PNG, 4, 4, FPS);
            assertThrows(IllegalArgumentException.class, () -> muxer.write(0, new Packet(track, ByteBuffer.allocate(4), 0L, 0L, true)), "foreign packet");
            assertThrows(IllegalArgumentException.class, () -> muxer.track(track), "copy");
            muxer.abort();
        }

        @Test
        @DisplayName("A null stream and empty or oversized pictures are refused")
        void refusedArguments() {
            assertThrows(IllegalArgumentException.class, () -> new PngMuxer(null, null), "null stream");
            assertThrows(IllegalArgumentException.class, () -> new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 0, 4, FPS), null), "no width");
            assertThrows(IllegalArgumentException.class, () -> new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 4, -1, FPS), null), "negative height");
            // THE READER REFUSES THEM TOO
            assertThrows(IllegalArgumentException.class, () -> new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 16_385, 1, FPS), null), "a side over 16384");
            assertThrows(IllegalArgumentException.class, () -> new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 8_193, 8_192, FPS), null), "over 64 megapixels");
            assertDoesNotThrow(() -> new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 16_384, 1, FPS), null).close(), "a side of 16384");
        }

        @Test
        @DisplayName("An animation takes the 4096 pictures its reader does and refuses the next one")
        void frameLimit() throws IOException {
            final IFrame[] pictures = new IFrame[4_097];
            for (int i = 0; i < pictures.length; i++) pictures[i] = Frame.of(ByteBuffer.wrap(new byte[] { (byte) i }), 1, 1, PixelFormat.GRAY);
            assertThrows(CodecException.class, () -> write(1, 1, FPS, Encoding.DEFAULT, pictures), "4097 pictures");
            assertEquals(4_096, CodecsAPI.decode(ByteBuffer.wrap(write(1, 1, FPS, Encoding.DEFAULT, Arrays.copyOf(pictures, 4_096)))).frames().size());
        }

        @Test
        @DisplayName("At most 512 MiB of compressed pictures are held")
        void byteLimit() throws Exception {
            // ONE ARRAY SHARED BY EVERY PICTURE, SO THE TEST ONLY TAKES ITS 64 MiB
            final PngEncoder.Held large = new PngEncoder.Held(new byte[64 << 20], 0, 0, 1, 1, 0L, 0L), tiny = new PngEncoder.Held(new byte[1], 0, 0, 1, 1, 0L, 0L);
            final Constructor<PngEncoder.Picture> packet = PngEncoder.Picture.class.getDeclaredConstructor(MediaInfo.Track.class, PngEncoder.Held.class, long.class, long.class, boolean.class, IHDR.class, short.class, short.class);
            packet.setAccessible(true);
            final MediaInfo.Track track = MediaInfo.Track.video(0, Codec.PNG, 1, 1, FPS);
            final PngMuxer muxer = new PngMuxer(new ByteArrayOutputStream(), null);
            for (int i = 0; i < 8; i++) muxer.write(0, packet.newInstance(track, large, i, 1L, i == 0, null, (short) 1, (short) 1_000));
            final Packet over = packet.newInstance(track, tiny, 8L, 1L, false, null, (short) 1, (short) 1_000);
            assertThrows(CodecException.class, () -> muxer.write(0, over), "one byte over");
            muxer.abort();
        }

        @Test
        @DisplayName("The effort picks the deflate level, and the default one keeps the bytes of the deflate default")
        void effort() throws IOException {
            final byte[] pixels = new byte[64 * 64 * 4];
            final Random random = new Random(5L);
            for (int i = 0; i < pixels.length; i++) pixels[i] = (byte) (i / 256 * 3 + random.nextInt(3));
            final Frame frame = Frame.of(ByteBuffer.wrap(pixels), 64, 64, PixelFormat.RGBA);
            for (final Encoding.Effort effort: Encoding.Effort.values()) {
                final byte[] png = write(64, 64, FPS, Encoding.DEFAULT.effort(effort), frame);
                assertFrames(png, PixelFormat.RGBA, pixels);
                byte[] stream = null;
                for (final PngChunk chunk: chunks(png)) if (chunk.type() == IDAT.SIGNATURE) stream = chunk.data();
                final byte[] rows = new InflaterInputStream(new ByteArrayInputStream(stream)).readAllBytes();
                final int level = switch (effort) {
                    case ULTRAFAST -> 1;
                    case SUPERFAST -> 3;
                    case VERYFAST -> -1;
                    case FASTER, FAST -> 7;
                    case MEDIUM, SLOW -> 8;
                    case SLOWER, VERYSLOW, PLACEBO -> 9;
                };
                final ByteArrayOutputStream expected = new ByteArrayOutputStream();
                final Deflater deflater = new Deflater(level);
                // ROW BY ROW, AS THE ENCODER FEEDS IT
                try (final DeflaterOutputStream out = new DeflaterOutputStream(expected, deflater)) {
                    for (int y = 0; y < 64; y++) out.write(rows, y * 257, 257);
                } finally {
                    deflater.end();
                }
                assertArrayEquals(expected.toByteArray(), stream, effort + " deflates at level " + level);
            }
        }

        @Test
        @DisplayName("The track takes any layout at 8 bits of sRGB")
        void track() {
            final MediaInfo.Track wanted = new MediaInfo.Track(3, Codec.PNG, MediaType.IMAGE, 6, 5, PixelFormat.YUV420P, 10, Colorimetry.BT709, false, false, 24f, 0, 0, 0, 0, 0L, "es", null);
            try (final PngEncoder encoder = new PngEncoder(wanted, Encoding.DEFAULT.repeat(2))) {
                final MediaInfo.Track track = encoder.track();
                assertNull(track.format());
                assertEquals(List.of(3, Codec.PNG, 6, 5, 8, Colorimetry.SRGB, 24f, 2, "es"), List.of(track.index(), track.codec(), track.width(), track.height(), track.bits(), track.color(), track.fps(), track.repeat(), track.language()));
            }
        }

        @Test
        @DisplayName("A picture refused by its time leaves the file as it was, and none is taken after the drain")
        void refusedTime() throws IOException {
            final byte[] first = picture(8, 8, 4, 1), second = picture(8, 8, 4, 2);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final PngMuxer muxer = new PngMuxer(out, null);
            final PngEncoder encoder = new PngEncoder(MediaInfo.Track.video(0, Codec.PNG, 8, 8, FPS), null);
            encoder.frame(at(first, 8, 8, PixelFormat.RGBA, 100L, 0L));
            assertThrows(IllegalArgumentException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGBA, 100L, 0L)), "the same time again");
            encoder.frame(at(second, 8, 8, PixelFormat.RGBA, 150L, 0L));
            encoder.frame(null);
            assertThrows(IllegalStateException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGBA, 300L, 0L)), "after the drain");
            for (Packet packet; (packet = encoder.packet()) != null;) muxer.write(0, packet);
            muxer.finish();
            encoder.close();
            assertDoesNotThrow(encoder::close, "a second close does nothing");
            assertThrows(IllegalStateException.class, () -> encoder.frame(at(second, 8, 8, PixelFormat.RGBA, 300L, 0L)), "after closing");
            assertArrayEquals(new long[] { 50L, 33L }, PictureReader.delays(assertFrames(out.toByteArray(), PixelFormat.RGBA, first, second)), "delays in ms");
        }

        @Test
        @DisplayName("Quality does not change the lossless output")
        void qualityIgnored() throws IOException {
            final Frame frame = Frame.of(ByteBuffer.wrap(picture(20, 20, 4, 8)), 20, 20, PixelFormat.RGBA);
            assertArrayEquals(write(20, 20, FPS, Encoding.DEFAULT.quality(0), frame), write(20, 20, FPS, Encoding.DEFAULT.quality(100).lossless(true), frame), "quality 0 and 100 write the same bytes");
        }
    }

    // A PICTURE THAT IS ONLY IN RAM ONCE DOWNLOADED
    private record Remote(Frame frame) implements IFrame {
        @Override public int width() { return this.frame.width(); }
        @Override public int height() { return this.frame.height(); }
        @Override public PixelFormat format() { return this.frame.format(); }
        @Override public int bits() { return this.frame.bits(); }
        @Override public Colorimetry color() { return this.frame.color(); }
        @Override public long timeMs() { return this.frame.timeMs(); }
        @Override public long durationMs() { return this.frame.durationMs(); }
        @Override public Frame download() { return this.frame; }
    }

    private static final class CountingStream extends ByteArrayOutputStream {
        private int closes;

        @Override
        public void close() { this.closes++; }
    }
}
