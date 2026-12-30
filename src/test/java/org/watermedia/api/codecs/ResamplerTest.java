package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.MediaBootstrap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies the {@link Resampler} contract: layouts, area scaling, the buffer of the caller and the tail of the sound. */
@DisplayName("Resampler")
public class ResamplerTest {

    @Nested
    @DisplayName("Layout")
    class Layout {

        @Test
        @DisplayName("BGRA and RGBA swap red and blue and keep the alpha")
        void swap() throws IOException {
            final int[] source = { 10, 20, 30, 40, 250, 128, 1, 255 }, swapped = { 30, 20, 10, 40, 1, 128, 250, 255 };
            try (final Resampler rgba = Resampler.frames(PixelFormat.RGBA); final Resampler bgra = Resampler.frames(PixelFormat.BGRA)) {
                assertArrayEquals(swapped, bytes(rgba.frame(frame(PixelFormat.BGRA, 2, 1, source))));
                assertArrayEquals(swapped, bytes(bgra.frame(frame(PixelFormat.RGBA, 2, 1, source))));
            }
        }

        @Test
        @DisplayName("The same layout comes out as it came in")
        void same() throws IOException {
            final int[] source = { 10, 20, 30, 40, 250, 128, 1, 255 };
            for (final PixelFormat format: new PixelFormat[] { PixelFormat.BGRA, PixelFormat.RGBA }) {
                try (final Resampler resampler = Resampler.frames(format)) {
                    assertArrayEquals(source, bytes(resampler.frame(frame(format, 2, 1, source))), format.name());
                }
            }
        }

        @Test
        @DisplayName("GRAY spreads to opaque color and a neutral color goes back to its GRAY")
        void gray() throws IOException {
            for (final PixelFormat format: new PixelFormat[] { PixelFormat.BGRA, PixelFormat.RGBA }) {
                try (final Resampler color = Resampler.frames(format); final Resampler gray = Resampler.frames(PixelFormat.GRAY)) {
                    final Frame spread = color.frame(frame(PixelFormat.GRAY, 3, 1, 0, 100, 255));
                    assertArrayEquals(new int[] { 0, 0, 0, 255, 100, 100, 100, 255, 255, 255, 255, 255 }, bytes(spread), format.name());
                    assertNear(new int[] { 0, 100, 255 }, bytes(gray.frame(spread)), 1);
                }
            }
        }

        @Test
        @DisplayName("GRAY weighs green over red over blue, in both orders of channels")
        void luma() throws IOException {
            try (final Resampler gray = Resampler.frames(PixelFormat.GRAY)) {
                final int[] rgba = bytes(gray.frame(frame(PixelFormat.RGBA, 3, 1, 255, 0, 0, 255, 0, 255, 0, 255, 0, 0, 255, 255)));
                final int[] bgra = bytes(gray.frame(frame(PixelFormat.BGRA, 3, 1, 0, 0, 255, 255, 0, 255, 0, 255, 255, 0, 0, 255)));
                assertNear(rgba, bgra, 1);
                assertTrue(rgba[1] > rgba[0] && rgba[0] > rgba[2], "green, red, blue: " + rgba[1] + ", " + rgba[0] + ", " + rgba[2]);
            }
        }

        @Test
        @DisplayName("Time, duration and size survive a change of layout, and the source does not move")
        void keeps() throws IOException {
            final ByteBuffer pixels = ByteBuffer.allocateDirect(4 + 8).position(4);
            final Frame source = new Frame(pixels, 2, 1, PixelFormat.BGRA, 8, Colorimetry.SRGB, 120L, 40L);
            pixels.put(4, (byte) 77);
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) {
                final Frame out = resampler.frame(source);
                assertEquals(2, out.width());
                assertEquals(1, out.height());
                assertEquals(PixelFormat.RGBA, out.format());
                assertEquals(8, out.bits());
                assertEquals(120L, out.timeMs());
                assertEquals(40L, out.durationMs());
                assertEquals(77, bytes(out)[2], "pixels start at the position of the buffer");
                assertEquals(4, pixels.position());
            }
        }
    }

    @Nested
    @DisplayName("Scaling")
    class Scaling {

        @Test
        @DisplayName("An integer factor averages the area of each pixel")
        void area() throws IOException {
            final int[] gray = {
                    0, 20, 100, 120,
                    40, 60, 140, 160,
                    200, 200, 0, 0,
                    220, 220, 0, 255 };
            final int[] expected = { 30, 130, 210, 64 };
            try (final Resampler resampler = Resampler.frames(PixelFormat.GRAY, 2, 2)) {
                final Frame out = resampler.frame(frame(PixelFormat.GRAY, 4, 4, gray));
                assertEquals(2, out.width());
                assertEquals(2, out.height());
                assertNear(expected, bytes(out), 1);
            }
            // THE SAME AREAS IN COLOR, WITH A CHANGE OF LAYOUT: BLUE CARRIES THE PATTERN
            final int[] bgra = new int[gray.length * 4];
            for (int i = 0; i < gray.length; i++) { bgra[i * 4] = gray[i]; bgra[i * 4 + 1] = 50; bgra[i * 4 + 3] = 255; }
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA, 2, 2)) {
                final int[] out = bytes(resampler.frame(frame(PixelFormat.BGRA, 4, 4, bgra)));
                for (int i = 0; i < expected.length; i++)
                    assertNear(new int[] { 0, 50, expected[i], 255 }, new int[] { out[i * 4], out[i * 4 + 1], out[i * 4 + 2], out[i * 4 + 3] }, 1);
            }
        }

        @Test
        @DisplayName("Any factor keeps a flat color, up and down")
        void flat() throws IOException {
            final int[] source = new int[7 * 5 * 4];
            for (int i = 0; i < source.length; i += 4) { source[i] = 12; source[i + 1] = 90; source[i + 2] = 200; source[i + 3] = 255; }
            for (final int[] size: new int[][] { { 3, 2 }, { 1, 1 }, { 13, 11 }, { 7, 2 } }) {
                try (final Resampler resampler = Resampler.frames(PixelFormat.BGRA, size[0], size[1])) {
                    final int[] out = bytes(resampler.frame(frame(PixelFormat.BGRA, 7, 5, source)));
                    assertEquals(size[0] * size[1] * 4, out.length);
                    for (int i = 0; i < out.length; i += 4)
                        assertNear(new int[] { 12, 90, 200, 255 }, new int[] { out[i], out[i + 1], out[i + 2], out[i + 3] }, 1);
                }
            }
        }

        @Test
        @DisplayName("One resampler adapts to pictures of other sizes and layouts")
        void adapts() throws IOException {
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA, 1, 1)) {
                assertNear(new int[] { 3, 2, 1, 255 }, bytes(resampler.frame(frame(PixelFormat.BGRA, 1, 1, 1, 2, 3, 255))), 1);
                assertNear(new int[] { 60, 60, 60, 255 }, bytes(resampler.frame(frame(PixelFormat.GRAY, 2, 2, 50, 70, 50, 70))), 1);
                assertNear(new int[] { 9, 8, 7, 255 }, bytes(resampler.frame(frame(PixelFormat.RGBA, 2, 1, 9, 8, 7, 255, 9, 8, 7, 255))), 1);
            }
        }
    }

    @Nested
    @DisplayName("Your buffer")
    class Into {

        @Test
        @DisplayName("It writes from the position and nowhere else, direct or heap")
        void offset() throws IOException {
            for (final ByteBuffer into: new ByteBuffer[] { ByteBuffer.allocateDirect(20), ByteBuffer.allocate(20) }) {
                for (int i = 0; i < 20; i++) into.put(i, (byte) 0x55);
                into.position(5);
                try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) {
                    final Frame out = resampler.frame(frame(PixelFormat.BGRA, 2, 1, 1, 2, 3, 4, 5, 6, 7, 8), into);
                    assertArrayEquals(new int[] { 3, 2, 1, 4, 7, 6, 5, 8 }, bytes(out));
                }
                for (int i = 0; i < 20; i++)
                    assertEquals(i < 5 || i >= 13 ? 0x55 : new int[] { 3, 2, 1, 4, 7, 6, 5, 8 }[i - 5], into.get(i), "byte " + i);
            }
        }

        @Test
        @DisplayName("Scaling respects the position too")
        void scaledOffset() throws IOException {
            final ByteBuffer into = ByteBuffer.allocateDirect(9);
            for (int i = 0; i < 9; i++) into.put(i, (byte) 0x55);
            into.position(3);
            try (final Resampler resampler = Resampler.frames(PixelFormat.GRAY, 2, 1)) {
                assertNear(new int[] { 25, 75 }, bytes(resampler.frame(frame(PixelFormat.GRAY, 4, 1, 20, 30, 70, 80), into)), 1);
            }
            for (final int i: new int[] { 0, 1, 2, 5, 6, 7, 8 }) assertEquals(0x55, into.get(i), "byte " + i);
        }

        @Test
        @DisplayName("A buffer that is too small is refused")
        void small() throws IOException {
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) {
                assertThrows(IllegalArgumentException.class, () -> resampler.frame(frame(PixelFormat.BGRA, 2, 1, 1, 2, 3, 4, 5, 6, 7, 8), ByteBuffer.allocateDirect(10).position(4)));
            }
        }
    }

    @Nested
    @DisplayName("Ownership and misuse")
    class Misuse {

        @Test
        @DisplayName("A picture outside RAM is downloaded and stays of the caller")
        void virtual() throws IOException {
            final AtomicInteger closes = new AtomicInteger();
            final Frame ram = frame(PixelFormat.BGRA, 1, 1, 1, 2, 3, 4);
            try (final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) {
                assertArrayEquals(new int[] { 3, 2, 1, 4 }, bytes(resampler.frame(new Remote(ram, closes))));
            }
            assertEquals(0, closes.get());
        }

        @Test
        @DisplayName("A size of zero is refused")
        void badSize() {
            assertThrows(IllegalArgumentException.class, () -> Resampler.frames(PixelFormat.RGBA, 0, 10));
            assertThrows(IllegalArgumentException.class, () -> Resampler.frames(PixelFormat.RGBA, 10, -1));
        }

        @Test
        @DisplayName("Closing twice does nothing")
        void doubleClose() throws IOException {
            final Resampler resampler = Resampler.frames(PixelFormat.RGBA);
            resampler.frame(frame(PixelFormat.BGRA, 1, 1, 1, 2, 3, 4));
            resampler.close();
            resampler.close();
        }
    }

    @Nested
    @DisplayName("Sound")
    class Sound {

        @Test
        @DisplayName("null gives the tail, so a second of sound stays a second")
        void tail() throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            try (final Resampler resampler = Resampler.samples(SampleType.FLT, 44_100, 1)) {
                int count = 0;
                for (int i = 0; i < 10; i++) {
                    final Samples out = resampler.samples(silence(4_800));
                    assertEquals(SampleType.FLT, out.type());
                    assertEquals(44_100, out.sampleRate());
                    assertEquals(1, out.channels());
                    count += out.count();
                }
                assertTrue(count < 44_100, "a change of rate holds some samples back");
                count += resampler.samples((Samples) null).count();
                assertEquals(44_100, count, 2);
            }
        }

        @Test
        @DisplayName("flush drops what it holds")
        void flush() throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            try (final Resampler resampler = Resampler.samples(SampleType.S16, 44_100, 2)) {
                resampler.samples(silence(4_800));
                resampler.flush();
                assertEquals(0, resampler.samples((Samples) null).count());
            }
        }
    }

    // UTILITY
    private static Frame frame(final PixelFormat format, final int width, final int height, final int... bytes) {
        final ByteBuffer pixels = ByteBuffer.allocateDirect(bytes.length);
        for (int i = 0; i < bytes.length; i++) pixels.put(i, (byte) bytes[i]);
        return Frame.of(pixels, width, height, format);
    }

    private static Samples silence(final int count) {
        return Samples.of(ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()), SampleType.S16, 48_000, 2);
    }

    private static int[] bytes(final Frame frame) {
        final ByteBuffer pixels = frame.pixels().duplicate();
        final int[] bytes = new int[pixels.remaining()];
        for (int i = 0; i < bytes.length; i++) bytes[i] = pixels.get() & 0xFF;
        return bytes;
    }

    private static void assertNear(final int[] expected, final int[] actual, final int tolerance) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) assertEquals(expected[i], actual[i], (double) tolerance, "byte " + i);
    }

    // FAKES
    public record Remote(Frame ram, AtomicInteger closes) implements VirtualFrame {
        @Override public int width() { return this.ram.width(); }
        @Override public int height() { return this.ram.height(); }
        @Override public PixelFormat format() { return this.ram.format(); }
        @Override public int bits() { return this.ram.bits(); }
        @Override public Colorimetry color() { return this.ram.color(); }
        @Override public long timeMs() { return this.ram.timeMs(); }
        @Override public long durationMs() { return this.ram.durationMs(); }
        @Override public Frame download() { return this.ram; }
        @Override public void close() { this.closes.incrementAndGet(); }
    }
}
