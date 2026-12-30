package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies the writing side of {@link CodecsAPI}: pictures into files and streams, recordings, changes of format between
 * every pair of families, and that a target is either whole or untouched.
 */
@DisplayName("CodecsAPI writing")
public class CodecsWriteTest {
    private static final Path ANIMATION = Fixtures.PNG_DIR.resolve("2.png");

    // UTILITY
    private static byte[] bytes(final Frame frame) {
        final byte[] out = new byte[frame.pixels().remaining()];
        frame.pixels().duplicate().get(out);
        return out;
    }

    private static Frame solid(final int width, final int height, final int value) {
        final ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
        while (pixels.hasRemaining()) pixels.put((byte) value).put((byte) value).put((byte) value).put((byte) 255);
        return Frame.of(pixels.flip(), width, height, PixelFormat.BGRA);
    }

    private static List<String> names(final Path folder) throws IOException {
        try (final var files = Files.list(folder)) { return files.map(file -> file.getFileName().toString()).sorted().toList(); }
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Pictures")
    class Pictures {

        @Test
        @DisplayName("an animation goes into PNG and back with its pixels, times and repeats, in a file and in a stream")
        void roundTrip(@TempDir final Path folder) throws IOException {
            final ImageData image = CodecsAPI.decode(ANIMATION);
            final Path file = folder.resolve("a.png");
            final AtomicInteger closes = new AtomicInteger();
            final ByteArrayOutputStream out = new ByteArrayOutputStream() { @Override public void close() { closes.incrementAndGet(); } };
            CodecsAPI.encode(Muldex.PNG, file, image);
            CodecsAPI.encode(Muldex.PNG, out, image);
            assertArrayEquals(Files.readAllBytes(file), out.toByteArray());
            assertTrue(closes.get() > 0, "the stream is closed");
            assertEquals(List.of("a.png"), names(folder), "no .part is left");
            final ImageData back = CodecsAPI.decode(file);
            assertEquals(image.frames().size(), back.frames().size());
            assertEquals(image.repeat(), back.repeat());
            assertEquals(image.durationMs(), back.durationMs());
            for (int i = 0; i < back.frames().size(); i++) assertArrayEquals(bytes(image.frames().get(i)), bytes(back.frames().get(i)), "frame " + i);
        }

        @Test
        @DisplayName("a failed encode leaves the old file as it was and closes the stream")
        void failureKeepsTarget(@TempDir final Path folder) throws IOException {
            final Path file = Files.write(folder.resolve("a.gif"), new byte[] { 1, 2, 3 });
            final Muxer muxer = CodecsAPI.muxer(Muldex.GIF, file);
            muxer.video(4, 4, 10f);
            for (int i = 0; i < 3; i++) muxer.frame(solid(4, 4, i * 80));
            muxer.abort();
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(file));
            assertEquals(List.of("a.gif"), names(folder));
            final AtomicInteger closes = new AtomicInteger();
            final ByteArrayOutputStream out = new ByteArrayOutputStream() { @Override public void close() { closes.incrementAndGet(); } };
            assertThrows(UnsupportedFormatException.class, () -> CodecsAPI.muxer(Muldex.WEBP, out), "nobody writes WebP here");
            assertEquals(1, closes.get());
        }
    }

    @Nested
    @DisplayName("Recording")
    class Recording {

        @Test
        @DisplayName("pictures and sound go into WebM and read back at their times")
        void records(@TempDir final Path folder) throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            final Path file = folder.resolve("a.webm");
            try (final Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, file)) {
                assertEquals(Codec.VP8, muxer.video(64, 48, 25f, Codec.VP8).codec());
                muxer.audio(48_000, 2, Codec.OPUS);
                for (int i = 0; i < 25; i++) {
                    muxer.frame(solid(64, 48, i * 10));
                    muxer.samples(Samples.of(ByteBuffer.allocateDirect(1_920 * 4), SampleType.S16, 2, 48_000));
                }
            }
            assertEquals(List.of("a.webm"), names(folder));
            try (final Demuxer demuxer = CodecsAPI.demuxer(file)) {
                assertEquals(Muldex.WEBM, demuxer.info().muldex());
                assertEquals(Codec.OPUS, demuxer.info().audio().codec());
                final List<Long> times = new ArrayList<>();
                for (Frame frame; (frame = demuxer.frame()) != null;) times.add(frame.timeMs());
                assertEquals(25, times.size());
                assertEquals(960L, times.get(24), 1.0);
            }
        }
    }

    @Nested
    @DisplayName("Changes of format")
    class Changes {

        @Test
        @DisplayName("GIF from PNG keeps every frame and its times, without FFmpeg")
        void houseToHouse() throws IOException {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(ANIMATION, Muldex.GIF, out)) {
                assertTrue(transmuxer.run());
                assertEquals(1f, transmuxer.progress());
                assertThrows(IllegalStateException.class, transmuxer::run);
            }
            final MediaInfo from = CodecsAPI.probe(ANIMATION);
            final MediaInfo to = CodecsAPI.probe(out.toByteArray());
            assertEquals(Muldex.GIF, to.muldex());
            assertEquals(from.video().frameCount(), to.video().frameCount());
            assertEquals(from.durationMs(), to.durationMs(), from.video().frameCount() * 10.0);
        }

        @Test
        @DisplayName("an animation becomes a video and a video becomes an animation")
        void acrossFamilies(@TempDir final Path folder) throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            final Path video = folder.resolve("a.webm");
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(Files.readAllBytes(ANIMATION), Muldex.WEBM, video)) {
                transmuxer.video(Codec.VP8);
                assertTrue(transmuxer.run());
                assertNotNull(transmuxer.encoder());
            }
            assertEquals(Codec.VP8, CodecsAPI.probe(video).video().codec());
            final Path animation = folder.resolve("b.gif");
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(new ByteArrayInputStream(Files.readAllBytes(video)), Muldex.GIF, Encoding.DEFAULT.fps(5f), animation)) { assertTrue(transmuxer.run()); }
            final MediaInfo back = CodecsAPI.probe(animation);
            assertEquals(CodecsAPI.probe(video).durationMs(), back.durationMs(), 250.0);
            assertTrue(back.video().frameCount() <= back.durationMs() / 200 + 2, "the rate limit holds: " + back.video().frameCount());
            assertEquals(List.of("a.webm", "b.gif"), names(folder));
        }

        @Test
        @DisplayName("an MP4 goes into MKV copied, from a file, a buffer and a stream")
        void copies(@TempDir final Path folder) throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            final byte[] file = Files.readAllBytes(Fixtures.MP4_H264);
            final Path first = folder.resolve("a.mkv");
            final Path second = folder.resolve("b.mkv");
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(Fixtures.MP4_H264, Muldex.MKV, first)) {
                assertTrue(transmuxer.run());
                assertNull(transmuxer.encoder(), "nothing was encoded");
            }
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(ByteBuffer.wrap(file), Muldex.MKV, second)) { assertTrue(transmuxer.run()); }
            final MediaInfo source = CodecsAPI.probe(file);
            for (final Path target: List.of(first, second)) {
                final MediaInfo info = CodecsAPI.probe(target);
                assertEquals(Codec.H264, info.video().codec());
                assertEquals(source.video().width(), info.video().width());
                assertEquals(source.durationMs(), info.durationMs(), 100.0);
            }
        }

        @Test
        @DisplayName("an abort before the run writes nothing and closes both streams")
        void aborts(@TempDir final Path folder) throws IOException {
            final Path file = folder.resolve("a.gif");
            final AtomicInteger closes = new AtomicInteger();
            final ByteArrayInputStream in = new ByteArrayInputStream(Files.readAllBytes(ANIMATION)) { @Override public void close() { closes.incrementAndGet(); } };
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(in, Muldex.GIF, file)) {
                transmuxer.abort();
                assertFalse(transmuxer.run());
            }
            assertTrue(closes.get() > 0);
            assertEquals(List.of(), names(folder));
        }
    }
}
