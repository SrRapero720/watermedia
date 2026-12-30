package org.watermedia.api.codecs.dds;

import org.bytedeco.javacpp.BytePointer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.natives.ispc.ISPC;
import org.watermedia.test.support.BcBlocks;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.tools.IOTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link BcEncoder} by decoding its blocks: pixels close to the source in every codec, padded sides, the BC7
 * profile of opaque and transparent pictures, slices, conversions, times and refusals, and the load of its natives by {@link Ispc}.
 */
@DisplayName("BCn encoder")
public class BcEncoderTest {
    // ULTRAFAST BC7 ONLY WRITES THE MODES WITHOUT PARTITIONS THAT BcBlocks DECODES
    private static final Encoding FASTEST = Encoding.DEFAULT.effort(Encoding.Effort.ULTRAFAST);

    @BeforeAll
    static void natives() {
        MediaBootstrap.client();
        assumeTrue(WaterMediaBinaries.class.getResource("/META-INF/ispc-" + IOTool.platformClassifier() + ".properties") != null, "This build has no ISPC natives for the platform");
        assertTrue(Ispc.available(), "the bundled natives load");
    }

    // UTILITY
    private static List<Packet> encode(final String codec, final int width, final int height, final Encoding encoding, final IFrame... pictures) throws IOException {
        final List<Packet> packets = new ArrayList<>();
        try (final BcEncoder encoder = new BcEncoder(MediaInfo.Track.video(0, codec, width, height, 30f), encoding)) {
            for (int f = 0; f <= pictures.length; f++) {
                encoder.frame(f < pictures.length ? pictures[f] : null);
                for (Packet packet; (packet = encoder.packet()) != null;) packets.add(packet);
            }
        }
        return packets;
    }

    private static byte[] blocks(final String codec, final int width, final int height, final Encoding encoding, final byte[] rgba) throws IOException {
        return bytes(encode(codec, width, height, encoding, Frame.of(ByteBuffer.wrap(rgba), width, height, PixelFormat.RGBA)).get(0).data());
    }

    private static byte[] bytes(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    // SMOOTH RAMPS, THE ALPHA ONE ONLY WHEN IT IS NOT OPAQUE
    private static byte[] ramps(final int width, final int height, final boolean opaque) {
        final byte[] rgba = new byte[width * height * 4];
        for (int y = 0, p = 0; y < height; y++) for (int x = 0; x < width; x++, p += 4) {
            rgba[p] = (byte) (x * 255 / width);
            rgba[p + 1] = (byte) (y * 255 / height);
            rgba[p + 2] = (byte) ((x + y) * 255 / (width + height));
            rgba[p + 3] = (byte) (opaque ? 255 : 255 - x * 255 / width);
        }
        return rgba;
    }

    // REPEATS THE LAST COLUMN AND ROW UP TO WHOLE BLOCKS
    private static byte[] pad(final byte[] rgba, final int width, final int height) {
        final int w = (width + 3) / 4 * 4, h = (height + 3) / 4 * 4;
        final byte[] out = new byte[w * h * 4];
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
            System.arraycopy(rgba, (Math.min(y, height - 1) * width + Math.min(x, width - 1)) * 4, out, (y * w + x) * 4, 4);
        return out;
    }

    private static void assertClose(final byte[] expected, final byte[] actual, final int channels, final int tolerance) {
        assertEquals(expected.length, actual.length, "size");
        for (int i = 0; i < expected.length; i++) if (i % 4 < channels && Math.abs((expected[i] & 0xFF) - (actual[i] & 0xFF)) > tolerance)
            throw new AssertionError("Pixel " + i / 4 + " channel " + i % 4 + " is " + (actual[i] & 0xFF) + " instead of " + (expected[i] & 0xFF));
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Pixels")
    class Pixels {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { Codec.BC1, Codec.BC3, Codec.BC7 })
        @DisplayName("Blocks decode close to the picture, transparency included where there is any")
        void close(final String codec) throws IOException {
            final PixelFormat format = PixelFormat.valueOf(codec);
            for (final boolean opaque: new boolean[] { true, false }) {
                final byte[] rgba = ramps(128, 96, opaque);
                final byte[] blocks = blocks(codec, 128, 96, FASTEST, rgba);
                assertEquals(format.frameBytes(128, 96, 8), blocks.length, "one block for every 4x4 pixels");
                assertClose(rgba, BcBlocks.decode(ByteBuffer.wrap(blocks), format, 128, 96), format == PixelFormat.BC1 ? 3 : 4, 16);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { Codec.BC1, Codec.BC3, Codec.BC7 })
        @DisplayName("Sides that are not multiples of 4 repeat their edge")
        void padding(final String codec) throws IOException {
            for (final int[] size: new int[][] { { 1, 1 }, { 3, 9 }, { 37, 22 }, { 40, 23 }, { 41, 24 }, { 301, 299 } }) {
                final byte[] rgba = ramps(size[0], size[1], false), padded = pad(rgba, size[0], size[1]);
                final int width = (size[0] + 3) / 4 * 4, height = (size[1] + 3) / 4 * 4;
                assertArrayEquals(blocks(codec, width, height, FASTEST, padded), blocks(codec, size[0], size[1], FASTEST, rgba), size[0] + "x" + size[1]);
            }
        }

        @Test
        @DisplayName("An opaque BC7 picture takes the RGB profile, and one transparent pixel the RGBA one")
        void profiles() throws IOException {
            // NOISE OVER RAMPS, WHERE BOTH PROFILES DISAGREE
            final byte[] opaque = ramps(64, 64, true);
            for (int i = 0; i < opaque.length; i++) if (i % 4 != 3) opaque[i] ^= (byte) (i * 31 >> 3 & 0x3F);
            final byte[] translucent = opaque.clone();
            translucent[(63 * 64 + 63) * 4 + 3] = 0;
            assertFalse(Arrays.equals(reference(opaque, false), reference(opaque, true)), "the profiles give different blocks");
            assertArrayEquals(reference(opaque, false), blocks(Codec.BC7, 64, 64, Encoding.DEFAULT, opaque), "opaque");
            assertArrayEquals(reference(translucent, true), blocks(Codec.BC7, 64, 64, Encoding.DEFAULT, translucent), "one transparent pixel");
        }

        // THE BLOCKS THE NATIVE GIVES 64x64 PIXELS WITH A PROFILE OF THE DEFAULT EFFORT
        private static byte[] reference(final byte[] rgba, final boolean alpha) {
            final ByteBuffer pixels = ByteBuffer.allocateDirect(rgba.length).put(0, rgba), blocks = ByteBuffer.allocateDirect(64 * 64);
            try (final BytePointer source = new BytePointer(pixels); final ISPC.rgba_surface surface = new ISPC.rgba_surface(); final ISPC.bc7_enc_settings settings = new ISPC.bc7_enc_settings()) {
                if (alpha) ISPC.GetProfile_alpha_veryfast(settings);
                else ISPC.GetProfile_veryfast(settings);
                ISPC.CompressBlocksBC7(surface.ptr(source).width(64).height(64).stride(256), blocks, settings);
            }
            return bytes(blocks);
        }

        @Test
        @DisplayName("A picture cut in slices gives the same blocks as its bands on their own")
        void slices() throws IOException {
            for (final boolean opaque: new boolean[] { true, false }) {
                final byte[] rgba = ramps(256, 1_020, opaque);
                final byte[] whole = blocks(Codec.BC7, 256, 1_020, Encoding.DEFAULT, rgba);
                for (int y = 0; y < 1_020; y += 60) {
                    final byte[] band = new byte[256 * 60 * 4];
                    System.arraycopy(rgba, y * 256 * 4, band, 0, band.length);
                    final byte[] expected = blocks(Codec.BC7, 256, 60, Encoding.DEFAULT, band), actual = new byte[expected.length];
                    System.arraycopy(whole, y / 4 * 64 * 16, actual, 0, actual.length);
                    assertArrayEquals(expected, actual, "rows from " + y);
                }
            }
        }

        @Test
        @DisplayName("Every effort encodes, and they reach the five BC7 profiles")
        void efforts() throws IOException {
            // NOISE OVER RAMPS, WHERE THE PROFILES DISAGREE
            final byte[] rgba = ramps(64, 64, true);
            for (int i = 0; i < rgba.length; i++) if (i % 4 != 3) rgba[i] ^= (byte) (i * 31 >> 3 & 0x3F);
            final Set<ByteBuffer> results = new HashSet<>();
            for (final Encoding.Effort effort: Encoding.Effort.values()) results.add(ByteBuffer.wrap(blocks(Codec.BC7, 64, 64, Encoding.DEFAULT.effort(effort), rgba)));
            assertEquals(5, results.size(), "different results");
        }

        @Test
        @DisplayName("Another layout or size goes through a resampler, and the buffer of the caller stays where it was")
        void conversion() throws IOException {
            final byte[] rgba = ramps(32, 32, false), bgra = rgba.clone();
            for (int i = 0; i < bgra.length; i += 4) {
                bgra[i] = rgba[i + 2];
                bgra[i + 2] = rgba[i];
            }
            final byte[] expected = blocks(Codec.BC3, 32, 32, FASTEST, rgba);
            final ByteBuffer shifted = ByteBuffer.allocateDirect(bgra.length + 9).position(9).put(bgra).position(9);
            assertArrayEquals(expected, bytes(encode(Codec.BC3, 32, 32, FASTEST, Frame.of(shifted, 32, 32, PixelFormat.BGRA)).get(0).data()), "BGRA");
            assertEquals(9, shifted.position(), "the buffer stays");

            final Frame gray = Frame.of(ByteBuffer.wrap(ramps(50, 20, true)), 100, 40, PixelFormat.GRAY);
            final byte[] scaled;
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA, 32, 32)) { scaled = bytes(resampler.frame(gray).pixels()); }
            assertArrayEquals(blocks(Codec.BC1, 32, 32, FASTEST, scaled), bytes(encode(Codec.BC1, 32, 32, FASTEST, gray).get(0).data()), "GRAY of another size");
        }
    }

    @Nested
    @DisplayName("Contract")
    class Contract {

        @Test
        @DisplayName("Packets hold the blocks of their picture, their time and their duration, and all of them are keys")
        void packets() throws IOException {
            final MediaInfo.Track wanted = MediaInfo.Track.video(2, Codec.BC1, 8, 8, 60f);
            try (final BcEncoder encoder = new BcEncoder(wanted, null)) {
                assertEquals(Colorimetry.SRGB, encoder.track().color());
                assertEquals(2, encoder.track().index());
                final byte[][] pictures = new byte[60][];
                for (int f = 0; f < 60; f++) {
                    pictures[f] = ramps(8, 8, true);
                    pictures[f][0] = (byte) (f * 4);
                    encoder.frame(Frame.of(ByteBuffer.wrap(pictures[f]), 8, 8, PixelFormat.RGBA));
                }
                encoder.frame(null);
                encoder.frame(null);
                long end = 0L;
                for (int f = 0; f < 60; f++) {
                    final Packet packet = encoder.packet();
                    assertSame(encoder.track(), packet.track());
                    assertTrue(packet.key());
                    assertEquals(Math.round(f * 1_000 / 60.0), packet.timeMs(), "time of packet " + f);
                    assertEquals(end, packet.timeMs(), "packet " + f + " follows the one before");
                    assertArrayEquals(blocks(Codec.BC1, 8, 8, Encoding.DEFAULT, pictures[f]), bytes(packet.data()), "blocks of packet " + f);
                    end += packet.durationMs();
                }
                assertEquals(1_000L, end, "sixty pictures at 60 fps");
                assertNull(encoder.packet(), "nothing is left");
                assertThrows(IllegalStateException.class, () -> encoder.frame(Frame.of(ByteBuffer.wrap(pictures[0]), 8, 8, PixelFormat.RGBA)), "after the drain");
                encoder.close();
                assertDoesNotThrow(encoder::close, "a second close does nothing");
            }
        }

        @Test
        @DisplayName("The last picture lasts its own duration")
        void lastDuration() throws IOException {
            final ByteBuffer pixels = ByteBuffer.wrap(ramps(4, 4, true));
            final List<Packet> packets = encode(Codec.BC7, 4, 4, FASTEST, new Frame(pixels, 4, 4, PixelFormat.RGBA, 8, Colorimetry.SRGB, 10L, 900L), new Frame(pixels, 4, 4, PixelFormat.RGBA, 8, Colorimetry.SRGB, 60L, 250L));
            assertEquals(List.of(50L, 250L), packets.stream().map(Packet::durationMs).toList());
        }

        @Test
        @DisplayName("Lossless, transparency in BC1, other codecs and sizes a DDS cannot hold are refused")
        void refused() {
            for (final String codec: new String[] { Codec.BC1, Codec.BC3, Codec.BC7 })
                assertThrows(UnsupportedFormatException.class, () -> encode(codec, 4, 4, Encoding.DEFAULT.lossless(true)), codec + " lossless");
            assertThrows(UnsupportedFormatException.class, () -> encode(Codec.BC1, 4, 4, Encoding.DEFAULT.alpha(true)), "BC1 with alpha");
            assertDoesNotThrow(() -> encode(Codec.BC3, 4, 4, Encoding.DEFAULT.alpha(true)), "BC3 with alpha");
            assertDoesNotThrow(() -> encode(Codec.BC7, 4, 4, Encoding.DEFAULT.alpha(true)), "BC7 with alpha");
            assertThrows(IllegalArgumentException.class, () -> encode(Codec.PNG, 4, 4, Encoding.DEFAULT), "PNG");
            assertThrows(IllegalArgumentException.class, () -> encode(Codec.BC7, 0, 4, Encoding.DEFAULT), "no width");
            assertThrows(IllegalArgumentException.class, () -> encode(Codec.BC7, 16_385, 4, Encoding.DEFAULT), "too wide");
        }
    }

    @Nested
    @DisplayName("Natives")
    class Natives {
        @TempDir
        private Path directory;

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { "no-ffmpeg", "early", "missing", "corrupt", "failed-install", "no-binaries" })
        @DisplayName("They load once without FFmpeg or next to it, and any failure only leaves BCn encoding out")
        void load(final String scenario) throws Exception {
            MediaBootstrap.runProbe(IspcProbe.class, this.directory, scenario, false);
        }
    }
}
