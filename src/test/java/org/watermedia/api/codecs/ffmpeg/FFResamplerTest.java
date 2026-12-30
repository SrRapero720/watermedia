package org.watermedia.api.codecs.ffmpeg;

import org.bytedeco.javacpp.BytePointer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.watermedia.api.codecs.Container;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.VideoCodec;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.YuvFrames;
import org.watermedia.tools.Warnings;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.watermedia.natives.ffmpeg.global.avutil.AV_PIX_FMT_GRAY8;
import static org.watermedia.natives.ffmpeg.global.avutil.av_frame_alloc;
import static org.watermedia.natives.ffmpeg.global.avutil.av_frame_free;

/**
 * Verifies {@link FFResampler}: pictures of every layout and depth into the 8-bit ones by their matrix and range, whole factors
 * averaged, any size written without touching a byte past the picture, a picture still in FFmpeg's memory converted as its packed
 * copy, and sound of any rate, type and channels whose length, tail and time hold over a change of input.
 */
@DisplayName("FFResampler")
public class FFResamplerTest {
    private static final Colorimetry BT601 = new Colorimetry(Colorimetry.Matrix.BT601, false, true, false, Colorimetry.Transfer.SDR, false);
    private static final Colorimetry BT709_FULL = new Colorimetry(Colorimetry.Matrix.BT709, true, true, false, Colorimetry.Transfer.SDR, false);
    private static final Colorimetry BT2020 = new Colorimetry(Colorimetry.Matrix.BT2020, false, true, false, Colorimetry.Transfer.PQ, true);

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    // A UNIFORM PICTURE: EVERY SAMPLE OF PLANE p IS values[p]
    private static Frame uniform(final PixelFormat format, final int width, final int height, final int bits, final Colorimetry color, final int... values) {
        final ByteBuffer pixels = ByteBuffer.allocateDirect((int) format.frameBytes(width, height, bits)).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = 0; p < format.planes(); p++) {
            final int samples = format.planeWidth(p, width) * format.planeHeight(p, height) * format.texelBytes(p, bits) / (bits == 8 ? 1 : 2);
            for (int i = 0; i < samples; i++) {
                final int value = format.planes() == 2 && p == 1 ? values[1 + i % 2] : values[p];
                if (bits == 8) pixels.put((byte) value);
                else pixels.putShort((short) value);
            }
        }
        return new Frame(pixels.flip(), width, height, format, bits, color, 40L, 20L);
    }

    private static Samples tone(final int rate, final int channels, final int count, final short value, final long timeMs) {
        final ByteBuffer pcm = ByteBuffer.allocate(count * channels * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (pcm.hasRemaining()) pcm.putShort(value);
        return new Samples(pcm.flip(), SampleType.S16, channels, rate, timeMs);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Pictures")
    class Pictures {
        @ParameterizedTest(name = "{displayName}: {0} {1}-bit")
        @DisplayName("YUV of every layout and depth turns into RGB by its own matrix and range")
        @CsvSource({ "YUV420P, 8", "YUV422P, 8", "YUV444P, 8", "YUVA420P, 8", "NV12, 8", "YUV420P, 10", "YUV422P, 12", "YUV444P, 16", "YUVA444P, 10", "NV12, 16" })
        void matrices(final PixelFormat format, final int bits) throws IOException {
            final double[][] weights = { { 0.299, 0.114 }, { 0.2126, 0.0722 }, { 0.2627, 0.0593 } };
            final Colorimetry[] colors = { BT601, BT709_FULL, BT2020 };
            try (final FFResampler resampler = new FFResampler()) {
                for (int i = 0; i < colors.length; i++) {
                    final int scale = 1 << bits - 8;
                    final int y = 110 * scale, cb = 100 * scale, cr = 160 * scale;
                    final Frame source = uniform(format, 66, 34, bits, colors[i], y, cb, cr, 255 * scale);
                    final Frame rgba = resampler.frame(source, PixelFormat.RGBA, 66, 34, ByteBuffer.allocateDirect(66 * 34 * 4));
                    final int[] expected = YuvFrames.rgb(weights[i][0], weights[i][1], colors[i].full(), bits, y, cb, cr);
                    final int middle = (17 * 66 + 33) * 4;
                    for (int c = 0; c < 3; c++) assertEquals(expected[c], rgba.pixels().get(middle + c) & 0xFF, 3, "channel " + c + " of " + colors[i]);
                    assertEquals(new Colorimetry(Colorimetry.Matrix.RGB, true, false, false, colors[i].transfer(), colors[i].wide()), rgba.color(), "HDR keeps its transfer");
                    assertEquals(40L, rgba.timeMs());
                    assertEquals(20L, rgba.durationMs());
                }
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every raw layout comes out at any size, in direct or heap memory, without a byte written past it")
        @EnumSource(value = PixelFormat.class, names = { "GRAY", "RGB", "RGBA", "BGRA", "YUYV", "UYVY", "NV12", "NV21", "YUV420P", "YUV422P", "YUV444P", "YUVA420P", "YUVA422P", "YUVA444P" })
        void bounds(final PixelFormat format) throws IOException {
            try (final FFResampler resampler = new FFResampler()) {
                for (final int width: new int[] { 1, 7, 33, 64, 130 }) for (final boolean direct: new boolean[] { true, false }) {
                    final int height = width / 2 + 1;
                    final int bytes = (int) format.frameBytes(width, height, 8);
                    final ByteBuffer out = direct ? ByteBuffer.allocateDirect(bytes + 128) : ByteBuffer.allocate(bytes + 128);
                    for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) 0x77);
                    final Frame result = resampler.frame(uniform(PixelFormat.YUV420P, 90, 50, 8, BT601, 235, 128, 128), format, width, height, out.position(64));
                    assertEquals(64, out.position(), "the position stays");
                    assertEquals(bytes, result.pixels().remaining());
                    for (int i = 0; i < 64; i++) assertTrue(out.get(i) == 0x77 && out.get(64 + bytes + i) == 0x77, "byte " + i + " around " + width + "x" + height);
                    // WHITE STAYS WHITE: FULL IN RGB AND GRAY, 235 IN LIMITED YUV
                    final boolean full = format == PixelFormat.GRAY || format == PixelFormat.RGB || format == PixelFormat.RGBA || format == PixelFormat.BGRA;
                    assertEquals(full ? 255 : 235, result.pixels().get(result.pixels().position() + (format == PixelFormat.UYVY ? 1 : 0)) & 0xFF, 2, width + "x" + height);
                    assertEquals(full, result.color().full());
                }
            }
        }

        @Test
        @DisplayName("A picture on the heap reads and writes as one in direct memory, row by row, also when it is stored upside down")
        void heap() throws IOException {
            final int width = 67, height = 41;
            final ByteBuffer direct = ByteBuffer.allocateDirect((int) PixelFormat.YUV420P.frameBytes(width, height, 8));
            for (int i = 0; i < direct.capacity(); i++) direct.put(i, (byte) (i * 37 + i / 67 * 11));
            final ByteBuffer heap = ByteBuffer.allocate(direct.capacity() + 5).position(5).put(direct.duplicate()).position(5);
            try (final FFResampler resampler = new FFResampler()) {
                final Frame expected = resampler.frame(new Frame(direct, width, height, PixelFormat.YUV420P, 8, BT601, 0, 0), PixelFormat.BGRA, width, height, ByteBuffer.allocateDirect(width * height * 4));
                final Frame found = resampler.frame(new Frame(heap, width, height, PixelFormat.YUV420P, 8, BT601, 0, 0), PixelFormat.BGRA, width, height, ByteBuffer.allocate(width * height * 4));
                assertEquals(expected.pixels(), found.pixels());
            }
            // THE LAST ROW FIRST: ITS PLANE STARTS AT THE END AND ITS STRIDE IS NEGATIVE
            final AVFrame frame = av_frame_alloc();
            try (final BytePointer data = new BytePointer(direct)) {
                frame.format(AV_PIX_FMT_GRAY8).width(width).height(height).data(0, data.getPointer((height - 1L) * width)).linesize(0, -width);
                for (final ByteBuffer out: new ByteBuffer[] { ByteBuffer.allocate(width * height), ByteBuffer.allocateDirect(width * height) }) {
                    FFFrame.pack(frame, PixelFormat.GRAY, 8, out);
                    for (int y = 0; y < height; y++) assertEquals(direct.slice((height - 1 - y) * width, width), out.slice(y * width, width), "row " + y);
                }
            } finally {
                av_frame_free(frame);
            }
        }

        @Test
        @DisplayName("Whole factors average their pixels")
        void average() throws IOException {
            final ByteBuffer checkers = ByteBuffer.allocate(128 * 128);
            for (int i = 0; i < checkers.capacity(); i++) checkers.put(i, (byte) ((i + i / 128) % 2 == 0 ? 200 : 100));
            try (final FFResampler resampler = new FFResampler()) {
                final Frame half = resampler.frame(new Frame(checkers, 128, 128, PixelFormat.GRAY, 8, Colorimetry.guess(PixelFormat.GRAY, 128, 128), 0, 0), PixelFormat.GRAY, 64, 64, ByteBuffer.allocateDirect(64 * 64));
                for (int i = 0; i < 64 * 64; i++) assertEquals(150, half.pixels().get(i) & 0xFF, 1, "pixel " + i);
            }
        }

        @Test
        @DisplayName("Red and blue never swap, deep RGB comes down to 8 bits and float gray to its codes")
        void depths() throws IOException {
            try (final FFResampler resampler = new FFResampler()) {
                final ByteBuffer deep = ByteBuffer.allocateDirect(64 * 4 * 8).order(ByteOrder.LITTLE_ENDIAN);
                while (deep.hasRemaining()) deep.putShort((short) 0xFFFF).putShort((short) 0x8080).putShort((short) 0).putShort((short) 0xFFFF);
                final ByteBuffer bgra = resampler.frame(new Frame(deep.flip(), 64, 4, PixelFormat.RGBA, 16, Colorimetry.SRGB, 0, 0), PixelFormat.BGRA, 64, 4, ByteBuffer.allocateDirect(1_024)).pixels();
                assertEquals(0, bgra.get(0) & 0xFF, 1);
                assertEquals(128, bgra.get(1) & 0xFF, 1);
                assertEquals(255, bgra.get(2) & 0xFF, 1);
                final ByteBuffer floats = ByteBuffer.allocateDirect(64 * 4 * 4).order(ByteOrder.LITTLE_ENDIAN);
                while (floats.hasRemaining()) floats.putFloat(0.5f);
                final Frame gray = resampler.frame(new Frame(floats.flip(), 64, 4, PixelFormat.GRAY, 32, Colorimetry.guess(PixelFormat.GRAY, 64, 4), 0, 0), PixelFormat.GRAY, 64, 4, ByteBuffer.allocateDirect(256));
                assertEquals(128, gray.pixels().get(0) & 0xFF, 1);
                assertThrows(UnsupportedFormatException.class, () -> resampler.frame(uniform(PixelFormat.NV12, 64, 4, 10, BT601, 1, 1, 1), PixelFormat.BGRA, 64, 4, ByteBuffer.allocateDirect(1_024)));
            }
        }

        @Test
        @DisplayName("A picture still in FFmpeg's memory converts into the pixels of its packed copy")
        void inPlace(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("clip.mp4");
            Fixtures.clip(file, Container.MP4, VideoCodec.H264, null, 178, 130, 25, 1);
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null)); final FFResampler resampler = new FFResampler();
                 final FFDecoder decoder = FFDecoder.open(demuxer.info().video(), new FFDecoder.Target(true, false, 1, null), new Warnings())) {
                IFrame frame;
                while ((frame = decoder.frame()) == null) decoder.packet(demuxer.packet());
                try (final FFFrame own = (FFFrame) frame) {
                    final Frame direct = resampler.frame(own, PixelFormat.BGRA, 89, 65, ByteBuffer.allocateDirect(89 * 65 * 4));
                    final Frame packed = resampler.frame(own.download(), PixelFormat.BGRA, 89, 65, ByteBuffer.allocateDirect(89 * 65 * 4));
                    assertEquals(packed.pixels(), direct.pixels());
                    assertEquals(Colorimetry.SRGB, direct.color());
                }
            }
        }
    }

    @Nested
    @DisplayName("Sound")
    class Sound {
        @ParameterizedTest(name = "{displayName}: {0} to {1} Hz")
        @DisplayName("Another rate keeps the length to the sample once drained, and the blocks follow each other")
        @CsvSource({ "44100, 48000", "48000, 44100", "8000, 48000", "96000, 8000" })
        void rates(final int from, final int to) throws IOException {
            try (final FFResampler resampler = new FFResampler()) {
                long count = 0L;
                for (int i = 0; i < 11; i++) {
                    final Samples block = resampler.samples(i == 10 ? null : tone(from, 2, from / 10, (short) 5_000, 1_000L + i * 100L), SampleType.S16, to, 2);
                    if (block.count() > 0) assertEquals(1_000L + count * 1_000L / to, block.timeMs(), 2L, "block " + i);
                    count += block.count();
                }
                assertEquals(to, count, 2, "one second stays one second");
                assertEquals(0, resampler.samples(null, SampleType.S16, to, 2).count(), "the tail comes once");
            }
        }

        @Test
        @DisplayName("Empty blocks between the others change nothing")
        void empty() throws IOException {
            final ByteBuffer[] results = new ByteBuffer[2];
            for (int pass = 0; pass < 2; pass++) try (final FFResampler resampler = new FFResampler()) {
                final ByteBuffer all = ByteBuffer.allocate(48_000 * 8).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i <= 10; i++) {
                    final Samples block = resampler.samples(i == 10 ? null : tone(44_100, 2, 4_410, (short) (i * 900), i * 100L), SampleType.S16, 48_000, 2);
                    all.put(block.pcm().duplicate());
                    if (pass == 1 && i < 10) assertEquals(0, resampler.samples(tone(44_100, 2, 0, (short) 0, Frame.NO_TIME), SampleType.S16, 48_000, 2).count(), "after block " + i);
                }
                results[pass] = all.flip();
            }
            assertEquals(results[0], results[1]);
        }

        @Test
        @DisplayName("Sound that already is as asked passes as it is, and anything else changes type and channels")
        void layouts() throws IOException {
            try (final FFResampler resampler = new FFResampler()) {
                final Samples own = tone(48_000, 2, 100, (short) 1, 0L);
                assertSame(own, resampler.samples(own, SampleType.S16, 48_000, 2));
                final Samples floats = resampler.samples(tone(48_000, 1, 480, (short) 16_384, 70L), SampleType.FLT, 48_000, 2);
                assertEquals(480, floats.count());
                assertEquals(70L, floats.timeMs());
                assertTrue(floats.pcm().getFloat(0) > 0.3f && floats.pcm().getFloat(0) == floats.pcm().getFloat(4), "mono plays on both sides");
                // QUAD: THE BACK PAIR OF THE INPUT NEVER TURNS INTO A CENTER
                final ByteBuffer back = ByteBuffer.allocateDirect(4 * 2 * 480).order(ByteOrder.LITTLE_ENDIAN);
                while (back.hasRemaining()) back.putShort((short) 0).putShort((short) 0).putShort((short) 9_000).putShort((short) 0);
                final Samples quad = resampler.samples(new Samples(back.flip(), SampleType.S16, 4, 48_000, 0L), SampleType.S32, 48_000, 4);
                assertEquals(0, quad.pcm().getInt(0));
                assertEquals(9_000 << 16, quad.pcm().getInt(8), 1 << 16);
            }
        }

        @Test
        @DisplayName("An input that changes gives what the one before left first, and a flush forgets it")
        void changes() throws IOException {
            try (final FFResampler resampler = new FFResampler()) {
                long count = resampler.samples(tone(44_100, 2, 44_100, (short) 5_000, 0L), SampleType.S16, 48_000, 2).count();
                assertTrue(count < 48_000, "the resampler holds a tail: " + count);
                final Samples second = resampler.samples(tone(32_000, 1, 32_000, (short) 5_000, 1_000L), SampleType.S16, 48_000, 2);
                assertEquals(count * 1_000L / 48_000, second.timeMs(), 2L, "the tail starts where the block before ended");
                count += second.count();
                final Samples third = resampler.samples(tone(48_000, 2, 48_000, (short) 5_000, 2_000L), SampleType.S16, 48_000, 2);
                count += third.count();
                assertEquals(3 * 48_000, count, 4, "nothing is lost between them");

                resampler.samples(tone(44_100, 2, 4_410, (short) 5_000, 0L), SampleType.S16, 48_000, 2);
                resampler.flush();
                assertEquals(0, resampler.samples(null, SampleType.S16, 48_000, 2).count());
                assertEquals(Frame.NO_TIME, resampler.samples(Samples.of(tone(44_100, 2, 4_410, (short) 1, 0L).pcm(), SampleType.S16, 2, 44_100), SampleType.S16, 48_000, 2).timeMs(), "untimed sound stays untimed");
            }
        }
    }
}
