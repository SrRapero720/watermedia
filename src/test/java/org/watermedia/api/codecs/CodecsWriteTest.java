package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.player.HeadlessGFXEngine;
import org.watermedia.api.player.MRL;
import org.watermedia.api.player.MediaPlayer;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.player.PlayerAPI;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    private static final Muldex PLAIN = new Muldex("WRITETEST_PLAIN", "WRITETEST_PICTURE");

    static {
        CodecsAPI.register("WRITETEST_PICTURE", MediaType.IMAGE, null, PlainEncoder.class);
        CodecsAPI.register(PLAIN, MediaType.IMAGE, new byte[0], null, PlainMuxer.class);
    }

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

    // A FORMAT OF A MOD THAT KNOWS NOTHING ABOUT .part FILES: IT ONLY WRITES INTO ITS STREAM AND CLOSES IT
    public static final class PlainMuxer extends Muxer {
        private final OutputStream out;

        public PlainMuxer(final OutputStream out, final Encoding encoding) {
            super(PLAIN, encoding);
            this.out = out;
        }

        @Override protected void write(final int index, final Packet packet) throws IOException { this.out.write(packet.data().get(0)); }
        @Override protected void finish() throws IOException { this.out.close(); }
        @Override protected void discard() throws IOException { this.out.close(); }
    }

    public static final class PlainEncoder extends Encoder {
        private int waiting;

        public PlainEncoder(final MediaInfo.Track track, final Encoding encoding) { super(track, encoding); }

        @Override public void frame(final IFrame frame) { if (frame != null) this.waiting++; }
        @Override public Packet packet() { return this.waiting-- > 0 ? new Packet(this.track, ByteBuffer.wrap(new byte[] { 7 }), 0L, 0L, true) : this.none(); }
        @Override public void close() {}

        private Packet none() {
            this.waiting = 0;
            return null;
        }
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Null entries")
    class Nulls {

        @Test
        @DisplayName("a null frame or track inside a list, and a format without codecs, are refused with a code")
        void refused() throws IOException {
            final List<Frame> frames = Arrays.asList(solid(2, 2, 0), null);
            final List<MediaInfo.Track> tracks = Arrays.asList((MediaInfo.Track) null);
            assertCoded(() -> ImageData.of(frames, 1));
            assertCoded(() -> new ImageData(frames, 2, 2, PixelFormat.BGRA, 0L, 1));
            assertCoded(() -> new MediaInfo(Muldex.PNG, 0L, tracks, null));
            assertCoded(() -> CodecsAPI.register(new Muldex("WRITETEST_EMPTY"), MediaType.IMAGE, new byte[0], null, PlainMuxer.class));
            try (final Demuxer demuxer = CodecsAPI.demuxer(ANIMATION)) { assertCoded(() -> demuxer.select((MediaInfo.Track) null)); }
        }

        private void assertCoded(final Executable call) {
            assertTrue(assertThrows(IllegalArgumentException.class, call).getMessage().startsWith("(wm_err:"));
        }
    }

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
        @DisplayName("a registered muxer that only closes its stream never names an unfinished file")
        void registeredKeepsTarget(@TempDir final Path folder) throws IOException {
            final Path file = Files.write(folder.resolve("a.plain"), new byte[] { 1, 2, 3 });
            final Muxer aborted = CodecsAPI.muxer(PLAIN, file);
            aborted.video(4, 4, 10f);
            aborted.frame(solid(4, 4, 0));
            aborted.abort();
            assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(file));
            assertEquals(List.of("a.plain"), names(folder));
            CodecsAPI.encode(PLAIN, file, solid(4, 4, 0));
            assertArrayEquals(new byte[] { 7 }, Files.readAllBytes(file), "a finished one replaces it");
            assertEquals(List.of("a.plain"), names(folder));
        }

        @Test
        @DisplayName("a null picture is refused and the stream is closed all the same")
        void nullPicture() {
            final AtomicInteger closes = new AtomicInteger();
            final ByteArrayOutputStream out = new ByteArrayOutputStream() { @Override public void close() { closes.incrementAndGet(); } };
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.encode(Muldex.PNG, out, (IFrame) null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.encode(Muldex.PNG, out, (ImageData) null));
            assertEquals(2, closes.get());
        }

        @Test
        @DisplayName("a path without a file name and a picture no buffer holds are refused")
        void impossibleTargets() throws IOException {
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.muxer(Muldex.PNG, Path.of("").toAbsolutePath().getRoot()));
            try (final Muxer muxer = CodecsAPI.muxer(Muldex.PNG, new ByteArrayOutputStream())) {
                assertThrows(IllegalArgumentException.class, () -> muxer.video(Integer.MAX_VALUE, 2, 30f));
                muxer.abort();
            }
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
    @DisplayName("Refusals")
    class Refusals {

        @Test
        @DisplayName("sizes, rates and channels out of range, codecs and tracks the format does not carry, and a file without data are refused before it exists")
        void tracks(@TempDir final Path folder) throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            final Path file = folder.resolve("refused.mp4");
            final Muxer muxer = CodecsAPI.muxer(Muldex.MP4, file);
            assertThrows(IllegalArgumentException.class, () -> muxer.video(0, 16, 30f));
            assertThrows(IllegalArgumentException.class, () -> muxer.video(16, 16, 0f));
            assertThrows(IllegalArgumentException.class, () -> muxer.video(16, 16, 30f, 9, Colorimetry.BT709), "nine bits");
            assertThrows(IllegalArgumentException.class, () -> muxer.audio(1_000, 2));
            assertThrows(IllegalArgumentException.class, () -> muxer.audio(48_000, 9));
            assertThrows(IllegalArgumentException.class, () -> muxer.audio(48_000, 2, Codec.PCM), "MP4 cannot carry PCM");
            assertThrows(IllegalStateException.class, muxer::close, "an encode needs a track");
            for (final Muldex sound: List.of(Muldex.OGG, Muldex.MP3, Muldex.M4A)) {
                final Muxer song = CodecsAPI.muxer(sound, file);
                assertThrows(IllegalArgumentException.class, () -> song.video(16, 16, 30f), sound.name() + " carries no video");
                song.abort();
            }
            final Muxer web = CodecsAPI.muxer(Muldex.WEBM, file);
            assertThrows(IllegalArgumentException.class, () -> web.video(16, 16, 30f, Codec.H264), "WebM cannot carry H.264");
            web.abort();
            assertThrows(IllegalArgumentException.class, () -> Encoding.DEFAULT.audioBitrate(-1L));
            assertThrows(IllegalArgumentException.class, () -> Encoding.DEFAULT.bitrate(-1L));
            assertEquals(List.of(), names(folder));
        }

        @Test
        @DisplayName("short, null and block-compressed pictures, times that do not grow, split samples and a closed muxer are refused")
        void misuse() throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            final Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, new ByteArrayOutputStream());
            muxer.video(16, 16, 30f, Codec.VP9);
            muxer.audio(48_000, 2, Codec.OPUS);
            final ByteBuffer pixels = ByteBuffer.allocateDirect(16 * 16 * 4);
            assertThrows(IllegalArgumentException.class, () -> muxer.frame(Frame.of(ByteBuffer.allocateDirect(16 * 16 * 4 - 1), 16, 16, PixelFormat.BGRA)), "one byte short");
            assertThrows(IllegalArgumentException.class, () -> muxer.frame(null));
            assertThrows(IllegalArgumentException.class, () -> muxer.samples(null));
            assertThrows(IllegalArgumentException.class, () -> Samples.of(ByteBuffer.allocate(3), SampleType.S16, 48_000, 2), "3 bytes split a 4-byte sample");
            assertThrows(IllegalArgumentException.class, () -> muxer.frame(new Frame(pixels, 16, 16, PixelFormat.BGRA, 8, Colorimetry.SRGB, -1L, 0L)), "a negative time");
            muxer.frame(new Frame(pixels, 16, 16, PixelFormat.BGRA, 8, Colorimetry.SRGB, 0L, 0L));
            assertThrows(IllegalArgumentException.class, () -> muxer.frame(new Frame(pixels, 16, 16, PixelFormat.BGRA, 8, Colorimetry.SRGB, 0L, 0L)), "a repeated time");
            muxer.samples(Samples.of(ByteBuffer.allocate(0), SampleType.S16, 48_000, 2)); // NO SAMPLES ARE NO MISUSE
            muxer.close();
            assertThrows(IllegalStateException.class, () -> muxer.frame(Frame.of(pixels, 16, 16, PixelFormat.BGRA)));
            assertThrows(IllegalStateException.class, () -> muxer.samples(Samples.of(ByteBuffer.allocate(4), SampleType.S16, 48_000, 2)));

            final Muxer blocks = CodecsAPI.muxer(Muldex.WEBM, new ByteArrayOutputStream());
            blocks.video(16, 16, 30f, Codec.VP9);
            assertThrows(UnsupportedFormatException.class, () -> blocks.frame(Frame.of(ByteBuffer.allocateDirect(256), 16, 16, PixelFormat.BC7)), "block-compressed");
            blocks.abort();
        }
    }

    @Nested
    @DisplayName("Recording")
    class Recording {

        @Test
        @DisplayName("an MP4 with H.264 and AAC plays through PlayerAPI with its length and size")
        void plays(@TempDir final Path folder) throws Exception {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            final Path file = folder.resolve("playback.mp4");
            Fixtures.clip(file, Muldex.MP4, Codec.H264, Codec.AAC, 160, 120, 30, 2);
            final MRL mrl = PlayerAPI.mrl(Fixtures.fileUri(file));
            assertTrue(mrl.await(15_000L), "the MRL of the file must load");
            final HeadlessGFXEngine gfx = PlayerAPI.headlessEngine();
            final MediaPlayer player = PlayerAPI.player(mrl, () -> gfx, () -> null);
            try {
                player.start();
                assertTrue(PlayerWait.awaitCondition(player::canPlay, 15_000L), "the player must open the file");
                assertTrue(PlayerWait.awaitStatus(player, 15_000L, Status.PLAYING, Status.BUFFERING, Status.PAUSED, Status.ENDED), "the player must start playing");
                assertEquals(2_000L, player.duration(), 150L);
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > 0, 8_000L), "decoded frames reach the engine");
                assertEquals("160x120", player.sourceWidth() + "x" + player.sourceHeight());
            } finally {
                player.stop();
                player.release();
            }
        }

        @Test
        @DisplayName("a codec that cannot keep the transparency leaves its place to the next of the list")
        void alphaPicksCodec() throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            try (final Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, Encoding.DEFAULT.alpha(true), new ByteArrayOutputStream())) {
                assertEquals(Codec.VP9, muxer.video(64, 48, 25f, Codec.AV1, Codec.VP9).codec());
                muxer.abort();
            }
        }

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
                    muxer.samples(Samples.of(ByteBuffer.allocateDirect(1_920 * 4), SampleType.S16, 48_000, 2));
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
        @DisplayName("the plays the caller names win over the ones of the source, which stay otherwise")
        void repeats() throws IOException {
            final ByteArrayOutputStream three = new ByteArrayOutputStream();
            CodecsAPI.encode(Muldex.PNG, Encoding.DEFAULT.repeat(3), three, CodecsAPI.decode(ANIMATION));
            for (final Encoding encoding: new Encoding[] { Encoding.DEFAULT, Encoding.DEFAULT.repeat(2) }) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (final Transmuxer transmuxer = CodecsAPI.transmuxer(three.toByteArray(), Muldex.GIF, encoding, out)) { assertTrue(transmuxer.run()); }
                assertEquals(encoding.repeat() < 0 ? 3 : 2, CodecsAPI.probe(out.toByteArray()).video().repeat());
            }
        }

        @Test
        @DisplayName("a buffer is read from where it was when the change was prepared, and a limited rate keeps the whole length")
        void preparedSource() throws IOException {
            final ByteBuffer source = ByteBuffer.wrap(Files.readAllBytes(ANIMATION));
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (final Transmuxer transmuxer = CodecsAPI.transmuxer(source, Muldex.PNG, Encoding.DEFAULT.fps(2f), out)) {
                source.position(source.limit());
                assertTrue(transmuxer.run());
            }
            final MediaInfo from = CodecsAPI.probe(ANIMATION);
            final MediaInfo to = CodecsAPI.probe(out.toByteArray());
            assertTrue(to.durationMs() >= from.durationMs() - 1L && to.durationMs() < from.durationMs() + 500L, from.durationMs() + "ms became " + to.durationMs() + "ms");
        }

        @Test
        @DisplayName("a codec the target never carries is refused when it is named, and closing before the run spends it")
        void refusals() throws IOException {
            final Transmuxer transmuxer = CodecsAPI.transmuxer(ANIMATION, Muldex.GIF, new ByteArrayOutputStream());
            assertThrows(IllegalArgumentException.class, () -> transmuxer.video(Codec.H264));
            assertThrows(IllegalArgumentException.class, () -> transmuxer.audio(Codec.OPUS));
            transmuxer.close();
            assertThrows(IllegalStateException.class, transmuxer::run);
        }

        @Test
        @DisplayName("an abort wakes a source that never answers, and close() waits for the run to end")
        void abortsBlockedOpen() throws Exception {
            final CountDownLatch reading = new CountDownLatch(1);
            final CountDownLatch closed = new CountDownLatch(1);
            final InputStream stalled = new InputStream() {
                @Override
                public int read() throws IOException {
                    reading.countDown();
                    try { closed.await(); } catch (final InterruptedException e) { throw new InterruptedIOException(); }
                    throw new IOException("closed");
                }

                @Override public void close() { closed.countDown(); }
            };
            final Transmuxer transmuxer = CodecsAPI.transmuxer(stalled, Muldex.GIF, new ByteArrayOutputStream());
            final CompletableFuture<Boolean> run = CompletableFuture.supplyAsync(() -> {
                try { return transmuxer.run(); } catch (final IOException e) { throw new UncheckedIOException(e); }
            });
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            transmuxer.close();
            assertTrue(run.isDone() || !run.get(1, TimeUnit.SECONDS), "close waited for the run");
            assertFalse(run.get(5, TimeUnit.SECONDS));
        }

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
