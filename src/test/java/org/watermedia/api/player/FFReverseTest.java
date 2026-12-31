package org.watermedia.api.player;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.platform.Platform;
import org.watermedia.api.platform.PlatformAPI;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Track;
import org.watermedia.test.support.CountedMedia;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.OpenALContext;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;
import org.watermedia.test.support.ToyFormat;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies an {@link FFMediaPlayer} that plays backwards: where it starts, ends, repeats, seeks, steps and turns, what its sound does and how it follows. */
@DisplayName("FFMediaPlayer backwards")
public class FFReverseTest {

    private static final long MRL_TIMEOUT_MS = 60_000L;
    private static final long TIMEOUT_MS = 15_000L;
    private static final long OBSERVE_MS = 700L;
    private static final long NEAR_MS = 120L;
    private static final int WIDTH = 192;
    private static final int HEIGHT = 64;
    private static final int FPS = 25;
    private static final int FRAME_MS = 1_000 / FPS;
    private static final int FRAMES = 250;
    private static final long LENGTH_MS = (long) FRAMES * FRAME_MS;

    @TempDir
    static Path media;
    private static Path video;
    private static Path sounding;
    private static Path sound;

    private boolean cache; // THE PROCESS-WIDE SWITCHES AS THE CASE FOUND THEM
    private int limit;

    // INTERNAL API

    @BeforeAll
    static void boot() throws Exception {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
        video = CountedMedia.video(media.resolve("video.mp4"), WIDTH, HEIGHT, FPS, FRAMES, 60, 2, false);
        sounding = CountedMedia.video(media.resolve("sounding.mkv"), WIDTH, HEIGHT, FPS, FRAMES, 60, 2, true);
        sound = media.resolve("sound.wav");
        Fixtures.wav(sound, CountedMedia.RATE_HZ, 1, CountedMedia.ramp(0L, CountedMedia.RATE_HZ * 10));
    }

    @BeforeEach
    void configure() {
        this.cache = WaterMediaConfig.codecs.ffmpeg.cache;
        this.limit = WaterMediaConfig.codecs.maxRegisteredSourceSize;
        WaterMediaConfig.codecs.ffmpeg.cache = false;
    }

    @AfterEach
    void restore() {
        WaterMediaConfig.codecs.ffmpeg.cache = this.cache;
        WaterMediaConfig.codecs.maxRegisteredSourceSize = this.limit;
    }

    // NESTED TYPES

    @Nested
    @DisplayName("Picture")
    class Picture {

        @Test
        @DisplayName("A start goes from the last picture to the first, in order and at the pace of the clock, and ends at 0")
        void wholeMedia() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            try (final Screen screen = new Screen(gfx, player)) {
                assertTrue(player.speed(-2f), "before the open nobody knows whether it can");
                assertTrue(player.start());
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                assertTrue(player.time() > LENGTH_MS - 600L, () -> "it starts from the end, at " + player.time());
                final long started = System.nanoTime();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED));
                final long tookMs = (System.nanoTime() - started) / 1_000_000L;
                assertEquals(0L, player.time(), "it ends at the start");
                assertTrue(tookMs > LENGTH_MS / 2 - 700L && tookMs < LENGTH_MS / 2 + 1_000L, () -> "10 s at -2x took " + tookMs);
                final List<int[]> shown = screen.shown();
                // A PICTURE MAY COME UP TO 40 ms EARLY, SO THE FIRST ONE CAN BE GONE BEFORE THE SCREEN LOOKS
                assertTrue(shown.get(0)[0] >= FRAMES - 2, () -> "the last pictures first, not " + shown.get(0)[0]);
                assertEquals(0, number(gfx), "the first one last");
                for (int i = 1; i < shown.size(); i++) assertTrue(shown.get(i)[0] < shown.get(i - 1)[0], "the pictures only go back");
                assertTrue(shown.size() > FRAMES * 8 / 10, () -> shown.size() + " of " + FRAMES + " pictures were seen");
                for (final int[] seen: shown) assertTrue(Math.abs(seen[1] - seen[0] * FRAME_MS) <= NEAR_MS * 2, () -> "picture " + seen[0] + " was up at " + seen[1]);
                assertTrue(player.warnings().isEmpty());

                // IT STARTS FROM THE END AGAIN, AND PAUSED IT SHOWS THE LAST PICTURE
                assertTrue(player.startPaused());
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && number(gfx) == FRAMES - 1, TIMEOUT_MS), () -> "it shows " + number(gfx));
                assertTrue(player.stop());
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.STOPPED));
                assertEquals(0L, player.time());
            } finally {
                player.release();
            }
            noThreads(player);
        }

        @Test
        @DisplayName("With repeat it jumps to the end when it reaches the start")
        void repeats() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            try {
                player.repeat(true);
                player.speed(-1f);
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                assertTrue(player.seek(600L));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 500L, TIMEOUT_MS));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > LENGTH_MS - 1_000L && number(gfx) > FRAMES - 25, TIMEOUT_MS), () -> "it goes on from the end, at " + player.time());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Paused, a seek shows the picture of its instant, the steps go to the ones beside and a turn stays on it")
        void pausedControls() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            try {
                player.startPaused();
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && number(gfx) == 0, TIMEOUT_MS));
                assertTrue(player.seek(5_000L));
                shows(player, gfx, 125);
                assertTrue(player.speed(-1f));
                shows(player, gfx, 125);
                assertEquals(5_000L, player.time());
                for (int i = 1; i <= 4; i++) {
                    assertTrue(player.previousFrame());
                    shows(player, gfx, 125 - i);
                }
                for (int i = 3; i >= 0; i--) {
                    assertTrue(player.nextFrame());
                    shows(player, gfx, 125 - i);
                }
                assertTrue(player.seek(7_210L));
                shows(player, gfx, 180);
                assertTrue(player.speed(1f));
                shows(player, gfx, 180);
                assertTrue(player.nextFrame());
                shows(player, gfx, 181);
                assertTrue(player.seek(0L));
                shows(player, gfx, 0);
                assertTrue(player.speed(-1f));
                assertTrue(player.resume());
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), "from 0 there is nothing before");
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Playing, it turns back and forth from where it is")
        void turnsWhilePlaying() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            try {
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 2_000L, TIMEOUT_MS));
                for (int turn = 0; turn < 6; turn++) {
                    final float speed = turn % 2 == 0 ? -1f : 1f;
                    final long from = player.time();
                    assertTrue(player.speed(speed));
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && (player.time() - from) * speed > 200L, TIMEOUT_MS), () -> "it goes on at " + speed + " from " + from + ", at " + player.time());
                    assertTrue(Math.abs(player.time() - from) < 800L, () -> "it never jumps, from " + from + " to " + player.time());
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS), () -> "the picture is " + number(gfx) + " at " + player.time());
                }
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A decoder too slow for the speed shows fewer pictures and the clock goes on")
        void slowDecoder() throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("slow.toy"), MediaType.VIDEO, 200, 20);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, null);
            ToyFormat.decodeMs = 28L;
            try {
                player.speed(-1f);
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                final long from = player.time(), started = System.nanoTime();
                assertTrue(PlayerWait.awaitCondition(() -> player.time() < 500L, TIMEOUT_MS));
                final long tookMs = (System.nanoTime() - started) / 1_000_000L;
                assertTrue(tookMs < from - 500L + 1_500L, () -> "the clock waited for the decoder: " + (from - 500L) + " ms took " + tookMs);
                assertTrue(gfx.uploadCount() > 10 && gfx.uploadCount() < 190, () -> gfx.uploadCount() + " of 200 pictures");
            } finally {
                ToyFormat.decodeMs = 0L;
                player.release();
            }
            assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
            assertEquals(0, ToyFormat.OPEN.get(), "every decoder was closed");
        }

        // HOW LONG A PICTURE REALLY TAKES IS UP TO THE HOST, SO THE PICTURES SHOWN ARE COUNTED AGAINST THE ONES IT GOT TO DECODE
        @ParameterizedTest(name = "{0} ms per picture")
        @ValueSource(longs = { 24L, 50L })
        @DisplayName("A decoder that needs over twice the time there is still shows pictures all the way, never one alone")
        void hopelessDecoder(final long decodeMs) throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("hopeless.toy"), MediaType.VIDEO, 400, 20);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, null);
            ToyFormat.reset();
            ToyFormat.decodeMs = decodeMs;
            try {
                player.speed(-2f);
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                assertTrue(PlayerWait.awaitCondition(() -> player.time() < 7_000L, TIMEOUT_MS));
                final long uploads = gfx.uploadCount(), started = System.nanoTime();
                final int before = ToyFormat.DECODED.get();
                assertTrue(PlayerWait.awaitCondition(() -> player.time() < 1_000L, TIMEOUT_MS));
                final long shown = gfx.uploadCount() - uploads;
                final int decoded = ToyFormat.DECODED.get() - before;
                final long tookMs = (System.nanoTime() - started) / 1_000_000L;
                assertTrue(tookMs < 4_500L, () -> "6 s at -2x took " + tookMs);
                // THE CLOCK CROSSES A GROUP IN 100 ms. A PICTURE THAT TAKES MOST OF THEM OFTEN LEAVES NOTHING OF ITS GROUP IN TIME, SO FEWER COUNT
                final long share = tookMs < 80L * decoded ? 2L : 4L;
                assertTrue(shown > 1L && shown * share >= decoded, () -> "only " + shown + " of the " + decoded + " pictures it decoded in 3 s, up to " + ToyFormat.slowestMs + " ms each");
            } finally {
                ToyFormat.decodeMs = 0L;
                player.release();
            }
            assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        }

        @Test
        @DisplayName("A registered source that cannot seek plays backwards all the same")
        void registeredWithoutSeek() throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("fixed.toy"), MediaType.VIDEO, 63, 40);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, null);
            try {
                player.speed(-1f);
                player.startPaused();
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && gray(gfx) == 62, TIMEOUT_MS), () -> "it shows " + gray(gfx) + " " + player.status() + " " + player.exception());
                assertTrue(player.resume());
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED));
                assertEquals(0, gray(gfx));
            } finally {
                player.release();
            }
            assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        }

        @Test
        @DisplayName("A registered source over its size limit is refused")
        void registeredTooLarge() throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("large.toy"), MediaType.VIDEO, 50, 40);
            Files.write(file, new byte[2 << 20], StandardOpenOption.APPEND);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, new HeadlessGFXEngine(false), null);
            try {
                WaterMediaConfig.codecs.maxRegisteredSourceSize = 1;
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ERROR), () -> "it must fail, not " + player.status());
                WaterMediaConfig.codecs.maxRegisteredSourceSize = 3;
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING), () -> "it fits now, " + player.status() + " " + player.exception());
            } finally {
                player.release();
            }
            assertEquals(0, ToyFormat.OPEN.get());
        }

        @Test
        @DisplayName("Over an origin without ranges a seek lands by reading again from the start, and it plays backwards too")
        void withoutRanges() throws Exception {
            final Path file = CountedMedia.video(media.resolve("stream.mkv"), WIDTH, HEIGHT, FPS, FRAMES, 50, 0, false);
            final byte[] body = Files.readAllBytes(file);
            try (final LocalHttp http = LocalHttp.start("/", exchange -> LocalHttp.respond(exchange, "video/x-matroska", body, 0L), Executors.newCachedThreadPool())) {
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final FFMediaPlayer player = new FFMediaPlayer(resolve(http.uri("/stream.mkv")), 0, gfx, null);
                try {
                    player.startPaused();
                    shows(player, gfx, 0);
                    assertTrue(player.canSeek());
                    assertTrue(player.seek(6_000L));
                    shows(player, gfx, 150);
                    assertTrue(player.seek(2_000L));
                    shows(player, gfx, 50);
                    assertTrue(player.speed(-1f));
                    shows(player, gfx, 50);
                    assertTrue(player.resume());
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> player.status() + " " + player.exception());
                    assertEquals(0, number(gfx));
                    assertTrue(player.startPaused());
                    shows(player, gfx, FRAMES - 1);
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("A source without a length plays forward at 1x with a warning, and refuses to turn back")
        void liveGoesForward() throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("live.toy"), MediaType.VIDEO, 110, 40);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, null);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                assertTrue(player.speed(-2f));
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 300L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                assertEquals(1f, player.speed());
                assertEquals(1, player.warnings().size());
                assertEquals(WaterMedia.WARN_PLAYER_REVERSE, player.warnings().get(0).code());
                assertEquals(1, count(capture, "FFMediaPlayer started"), "it opens once");
                assertTrue(gray(gfx) > 3 && gray(gfx) < 60, () -> "it plays from the start, not " + gray(gfx));
                assertFalse(player.speed(-1f));
                assertTrue(player.playing());
            } finally {
                player.release();
            }
        }
    }

    @Nested
    @DisplayName("Switches")
    class Switches {

        @Test
        @DisplayName("A quality switch goes on backwards from where it was")
        void quality() throws Exception {
            final Path small = CountedMedia.video(media.resolve("small.mp4"), WIDTH, 48, FPS, FRAMES, 60, 2, false);
            final Platform platform = platform("wmtest-back", MediaType.VIDEO, List.of(new Platform.Quality(video.toUri(), 1_280, 720), new Platform.Quality(small.toUri(), 640, 360)), List.of());
            PlatformAPI.register(platform);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(URI.create("wmtest-back://video/" + System.nanoTime())), 0, gfx, null);
            try {
                player.quality(MediaQuality.MEDIUM);
                player.speed(-1f);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < LENGTH_MS - 1_000L, TIMEOUT_MS));
                assertEquals(HEIGHT, player.sourceHeight());
                final long from = player.time();
                player.quality(MediaQuality.LOW);
                assertTrue(PlayerWait.awaitCondition(() -> player.sourceHeight() == 48 && player.playing() && player.time() < from - 300L, TIMEOUT_MS), () -> "at " + player.time() + " of " + from + " " + player.status());
                assertTrue(player.time() > from - 1_500L, () -> "it did not start over, at " + player.time());
                assertEquals(-1f, player.speed());
            } finally {
                player.release();
                PlatformAPI.unregister(platform);
            }
        }

        @Test
        @DisplayName("The sound switches between the tracks of a video and one apart, always backwards")
        void audioTracks() throws Exception {
            final Path dubbed = media.resolve("dubbed.mka");
            Fixtures.dubbed(dubbed, CountedMedia.RATE_HZ, 10, 0, "eng", "spa");
            final Platform platform = platform("wmtest-tracks", MediaType.VIDEO, List.of(new Platform.Quality(video.toUri(), 0, 0)), List.of(new Track("Apart", "en", dubbed.toUri())));
            PlatformAPI.register(platform);
            try (final OpenALContext al = OpenALContext.open()) {
                final ALEngine engine = PlayerAPI.alEngine();
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final FFMediaPlayer player = new FFMediaPlayer(resolve(URI.create("wmtest-tracks://video/" + System.nanoTime())), 0, gfx, engine);
                try {
                    player.mute(true);
                    assertTrue(player.speed(-1f));
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < LENGTH_MS - 1_000L && engine.pendingMs() > 0L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                    assertEquals(0, player.audioTrack().stream());
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS), "picture and sound stay together");
                    final long from = player.time();
                    assertTrue(player.audioTrack(player.audioTracks().get(1)));
                    assertTrue(PlayerWait.awaitCondition(() -> player.audioTrack().stream() == 1 && player.playing() && player.time() < from - 300L && engine.pendingMs() > 0L, TIMEOUT_MS), () -> "at " + player.time() + " of " + from);
                    assertTrue(player.time() > from - 1_500L, () -> "it did not start over, at " + player.time());
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS), "picture and sound stay together after the switch");
                } finally {
                    player.release();
                }
            } finally {
                PlatformAPI.unregister(platform);
            }
        }
    }

    @Nested
    @DisplayName("Sound")
    class Sound {

        @Test
        @DisplayName("Sound alone drives the clock back at the speed asked, repeats and ends at 0")
        void soundAlone() throws Exception {
            try (final OpenALContext al = OpenALContext.open()) {
                final ALEngine engine = PlayerAPI.alEngine();
                final FFMediaPlayer player = new FFMediaPlayer(resolve(sound.toUri()), 0, null, engine);
                try {
                    player.mute(true);
                    assertTrue(player.speed(-2f));
                    assertEquals(2f, engine.speed(), "the engine plays reversed sound at the absolute speed");
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && engine.pendingMs() > 200L && player.time() < 9_500L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                    final long from = player.time(), started = System.nanoTime();
                    Thread.sleep(2_000L);
                    final double rate = (player.time() - from) / ((System.nanoTime() - started) / 1_000_000.0);
                    assertTrue(rate < -1.85 && rate > -2.15, "the clock runs at " + rate);
                    player.repeat(true);
                    assertTrue(player.seek(700L));
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 8_000L, TIMEOUT_MS), () -> "it goes on from the end, at " + player.time());
                    player.repeat(false);
                    assertTrue(player.seek(700L));
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED));
                    assertEquals(0L, player.time());
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("Picture and sound stay together backwards, through a pause, a seek and a turn")
        void together() throws Exception {
            try (final OpenALContext al = OpenALContext.open()) {
                final ALEngine engine = PlayerAPI.alEngine();
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final FFMediaPlayer player = new FFMediaPlayer(resolve(sounding.toUri()), 0, gfx, engine);
                try {
                    player.mute(true);
                    player.speed(-1f);
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < LENGTH_MS - 800L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS));
                    player.pause();
                    final long held = player.time();
                    Thread.sleep(OBSERVE_MS);
                    assertEquals(held, player.time());
                    player.resume();
                    player.seek(5_000L);
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 4_600L && engine.pendingMs() > 0L, TIMEOUT_MS), () -> "at " + player.time() + " " + player.status());
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS));
                    player.speed(1f);
                    final long turned = player.time();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > turned + 400L && engine.pendingMs() > 0L, TIMEOUT_MS));
                    assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - player.time()) <= NEAR_MS, TIMEOUT_MS));
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("Java Sound refuses to play backwards, and a follower on it goes back in its place all the same")
        void javaSound() {
            final JSEngine engine = PlayerAPI.jsEngine();
            if (!engine.format(SampleType.S16, 1, CountedMedia.RATE_HZ)) {
                engine.release();
                abort("no Java Sound line");
            }
            final FFMediaPlayer player = new FFMediaPlayer(resolve(sounding.toUri()), 0, new HeadlessGFXEngine(false), engine);
            final ServerMediaPlayer session = new ServerMediaPlayer();
            try {
                player.mute(true);
                assertFalse(player.speed(-1f));
                assertEquals(1f, player.speed());
                session.syncDuration(LENGTH_MS);
                session.speed(-2f);
                session.start();
                player.sync(session.snapshot());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < LENGTH_MS - 1_500L && Math.abs(player.drift()) <= 400L, TIMEOUT_MS), () -> "at " + player.time() + " of " + session.time());
                assertEquals(-2f, player.speed());
                assertEquals(0L, engine.pendingMs(), "what it cannot play is silent");
            } finally {
                player.release();
                session.release();
            }
        }
    }

    @Nested
    @DisplayName("Following")
    class Following {

        @Test
        @DisplayName("A follower of a session that runs backwards starts near its place, stays on it up to 0 and is not started again there")
        void nearTheEnds() throws Exception {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, new HeadlessGFXEngine(false), null);
            final ServerMediaPlayer session = new ServerMediaPlayer();
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                session.syncDuration(LENGTH_MS);
                assertTrue(session.speed(-1f));
                assertTrue(session.start());
                player.sync(session.snapshot());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.abs(player.drift()) <= NEAR_MS * 2, TIMEOUT_MS), () -> "drift " + player.drift());
                assertTrue(count(capture, "Seek requested") <= 1, "it starts from the end like its session, at most a slow open is made up for");

                // BEHIND A JUMP BACK IT CATCHES UP, AND AHEAD OF ONE FORWARD IT GOES BACK TO IT
                session.seek(6_000L);
                player.sync(session.snapshot());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 6_100L && Math.abs(player.drift()) <= NEAR_MS * 3, TIMEOUT_MS), () -> "drift " + player.drift());
                session.seek(2_600L);
                player.sync(session.snapshot());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 2_700L && Math.abs(player.drift()) <= NEAR_MS * 3, TIMEOUT_MS), () -> "drift " + player.drift());

                assertTrue(PlayerWait.awaitStatus(session, TIMEOUT_MS, Status.ENDED));
                assertEquals(0L, session.time());
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it ends with its session, " + player.status());
                assertEquals(0L, player.time());
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.ended(), "it stays there");
                assertEquals(1, count(capture, "Start requested"), "it started once");
            } finally {
                player.release();
                session.release();
            }
        }

        @Test
        @DisplayName("A session past 4x is followed, in silence and on the pictures the decoder reaches")
        void fastSession() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            player.tolerance(3_000L);
            try {
                player.repeat(true);
                player.sync(new MediaPlayer.PlayerState(1, Status.PLAYING, 9_000L, LENGTH_MS, -8f, true, false));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.speed() == -8f && player.time() < 6_000L, TIMEOUT_MS));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 8_000L, TIMEOUT_MS), "it loops");
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A clock of the host runs it backwards, turns it, waits at both ends and leaves it on the picture it is held on")
        void hostClock() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final Timeline clock = new Timeline(8_000L, -1f, false);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                assertTrue(player.clock(clock));
                player.start();
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> player.time() < 7_000L, TIMEOUT_MS));
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - clock.timeMs()) <= NEAR_MS, TIMEOUT_MS), () -> "picture " + number(gfx) + " at " + clock.timeMs());
                clock.run(1f);
                near(player, clock);
                clock.run(-1f);
                clock.move(300L);
                assertTrue(PlayerWait.awaitCondition(() -> player.time() == 0L && number(gfx) == 0, TIMEOUT_MS), () -> "it waits at 0, at " + player.time() + " on " + number(gfx));
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.playing(), () -> "the clock decides, not the start: " + player.status());
                clock.move(LENGTH_MS + 1_500L);
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && number(gfx) == FRAMES - 1, TIMEOUT_MS), () -> "past the end the last picture waits, not " + number(gfx));
                assertTrue(PlayerWait.awaitCondition(() -> player.time() < LENGTH_MS - 500L, TIMEOUT_MS), "and it goes on when the clock comes back");
                near(player, clock);

                // HELD, THE PICTURE FOLLOWS A TIMELINE DRAGGED LESS THAN THE TOLERANCE AT A TIME
                clock.run(0f);
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
                for (final long at: new long[] { 5_000L, 5_200L, 5_320L, 4_900L, 4_860L, 9_980L, 20L }) {
                    clock.move(at);
                    assertTrue(PlayerWait.awaitCondition(() -> player.paused() && Math.abs(number(gfx) * FRAME_MS - at) <= FRAME_MS, TIMEOUT_MS), () -> "held at " + at + " it shows " + number(gfx));
                }
                final int asked = count(capture, "Seek requested");
                Thread.sleep(OBSERVE_MS * 2);
                assertEquals(asked, count(capture, "Seek requested"), "a clock that stays costs nothing");
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A held clock dragged back the instant its picture lands gets the one before, not one already passed")
        void draggedAsItLands() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final AtomicLong goal = new AtomicLong(3_000L);
            try {
                player.clock(new SimpleClock(() -> {
                    // READ BY THE PLAYBACK THREAD ITSELF, RIGHT AFTER THE LANDING
                    if (goal.get() == 3_360L && player.paused() && player.time() == 3_360L) goal.set(3_300L);
                    return goal.get();
                }, () -> 0f));
                player.start();
                shows(player, gfx, 75);
                goal.set(3_360L);
                assertTrue(PlayerWait.awaitCondition(() -> goal.get() == 3_300L, TIMEOUT_MS));
                shows(player, gfx, 82);
            } finally {
                player.release();
            }
        }

        @ParameterizedTest(name = "direction {0}")
        @ValueSource(floats = { 1f, -1f })
        @DisplayName("A clock held past the end shows the last picture and one held before the start the first, wherever they come from")
        void heldOutside(final float direction) throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final Timeline clock = new Timeline(5_000L, direction, false);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                player.clock(clock);
                player.start();
                near(player, clock);
                clock.run(0f);
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
                // A PICTURE SHOWS UP TO 40 ms EARLY, SO INSIDE THE MEDIA IT MAY BE ONE MORE AWAY. FROM FAR, FROM INSIDE THE LAST SECOND AND FROM THE PICTURE BESIDE
                for (final long from: new long[] { 5_000L, LENGTH_MS - 600L, LENGTH_MS - FRAME_MS * 3L / 2L }) {
                    clock.move(from);
                    assertTrue(PlayerWait.awaitCondition(() -> player.paused() && Math.abs(number(gfx) * FRAME_MS - from) <= FRAME_MS * 2L, TIMEOUT_MS), () -> "held at " + from + " it shows " + number(gfx));
                    clock.move(LENGTH_MS + 5_000L);
                    shows(player, gfx, FRAMES - 1);
                }
                Thread.sleep(OBSERVE_MS);
                final int asked = count(capture, "Seek ");
                Thread.sleep(OBSERVE_MS * 2);
                assertEquals(asked, count(capture, "Seek "), "a clock that stays costs nothing");
                assertEquals(FRAMES - 1, number(gfx));
                for (final int from: new int[] { 125, 1 }) {
                    clock.move(from * (long) FRAME_MS + FRAME_MS / 2L);
                    shows(player, gfx, from);
                    clock.move(-5_000L);
                    shows(player, gfx, 0);
                }

                // AND IT GOES ON FROM THERE
                clock.move(LENGTH_MS + 5_000L);
                shows(player, gfx, FRAMES - 1);
                clock.move(6_000L);
                clock.run(direction);
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> Math.abs(number(gfx) * FRAME_MS - clock.timeMs()) <= NEAR_MS, TIMEOUT_MS), () -> "picture " + number(gfx) + " at " + clock.timeMs());
            } finally {
                player.release();
            }

            // A RUN THAT STARTS THERE
            final HeadlessGFXEngine other = new HeadlessGFXEngine(false);
            final FFMediaPlayer late = new FFMediaPlayer(resolve(video.toUri()), 0, other, null);
            try {
                late.clock(new Timeline(LENGTH_MS + 1L, 0f, false));
                late.start();
                shows(late, other, FRAMES - 1);
                assertEquals(LENGTH_MS, late.time());
            } finally {
                late.release();
            }
        }

        @Test
        @DisplayName("Forward too, a held clock shows each place it is dragged to")
        void heldForward() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final Timeline clock = new Timeline(3_000L, 0f, false);
            try {
                player.clock(clock);
                player.start();
                for (final long at: new long[] { 3_000L, 3_200L, 3_360L, 3_300L, 2_900L, 7_000L }) {
                    clock.move(at);
                    assertTrue(PlayerWait.awaitCondition(() -> player.paused() && Math.abs(number(gfx) * FRAME_MS - at) <= FRAME_MS, TIMEOUT_MS), () -> "held at " + at + " it shows " + number(gfx) + " " + player.status());
                }
            } finally {
                player.release();
            }
        }
    }

    @Nested
    @DisplayName("Where nothing moves")
    class Still {

        @Test
        @DisplayName("A paused session and a clock past the end reach their place in a long group with one seek and ask for no more")
        void longGroups() throws Exception {
            final Path file = CountedMedia.video(media.resolve("groups.mp4"), WIDTH, HEIGHT, FPS, 500, 125, 0, false);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, null);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                player.sync(new MediaPlayer.PlayerState(1, Status.PAUSED, 8_500L, 20_000L, 1f, false, false));
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && player.time() == 8_480L, TIMEOUT_MS), () -> "at " + player.time());
                Thread.sleep(3_500L);
                assertEquals(1, count(capture, "Seek requested"), "a session that waits asks once");
                assertEquals(212, number(gfx));
            } finally {
                player.release();
            }

            final HeadlessGFXEngine screen = new HeadlessGFXEngine(false);
            final FFMediaPlayer hosted = new FFMediaPlayer(resolve(file.toUri()), 0, screen, null);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                hosted.clock(new Timeline(25_000L, 1f, false));
                hosted.start();
                assertTrue(PlayerWait.awaitCondition(() -> hosted.playing() && hosted.time() >= 20_000L && number(screen) == 499, TIMEOUT_MS), () -> "at " + hosted.time() + " on " + number(screen));
                Thread.sleep(3_500L);
                assertTrue(count(capture, "Seek requested") <= 1, () -> count(capture, "Seek requested") + " seeks past the end");
            } finally {
                hosted.release();
            }
        }

        @Test
        @DisplayName("A media with nothing this player can play fails instead of buffering forever")
        void nothingToPlay() throws Exception {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(sound.toUri()), 0, new HeadlessGFXEngine(false), null);
            try {
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ERROR), () -> "it is " + player.status());
                assertTrue(player.exception().getMessage().contains("neither its picture nor its sound"), () -> "" + player.exception());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Sound past the end of the media keeps neither the last picture from a clock past it nor the playback from one that comes back")
        void soundPastTheEnd() throws Exception {
            ToyFormat.register();
            final Path file = ToyFormat.write(media.resolve("tail.toy"), MediaType.VIDEO, 104, 40);
            try (final OpenALContext al = OpenALContext.open()) {
                // ONE THAT RUNS INTO THE END, ONE THAT STARTS PAST IT AND BOTH SO FAST THAT THE SOUND IS NOT DECODED
                for (final long[] run: new long[][] { { 2_000L, 1L }, { 6_000L, 1L }, { 2_000L, 6L }, { 6_000L, 6L } }) {
                    final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                    final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, PlayerAPI.alEngine());
                    final Timeline clock = new Timeline(run[0], run[1], false);
                    try {
                        player.mute(true);
                        player.clock(clock);
                        player.start();
                        assertTrue(PlayerWait.awaitCondition(() -> player.playing() && gray(gfx) == 103, TIMEOUT_MS), () -> "past the end it shows " + gray(gfx) + " " + player.status());
                        // A LANDING IS NOT CORRECTED FOR A SECOND. AT 1x THAT ONE PASSED, AND THE CLOCK COMES BACK WHILE SOUND IS STILL LEFT
                        if (run[1] != 1L || run[0] != 2_000L) Thread.sleep(1_200L);
                        final long uploads = gfx.uploadCount();
                        clock.run(1f);
                        clock.move(3_250L); // INSIDE THE TOLERANCE
                        assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > uploads + 5, TIMEOUT_MS), () -> "the picture goes on when the clock comes back, at " + player.time());
                    } finally {
                        player.release();
                    }
                }
            }
            assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        }
    }

    // UTILITY

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL must resolve");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        return mrl;
    }

    private static Platform platform(final String scheme, final MediaType type, final List<Platform.Quality> qualities, final List<Track> tracks) {
        return new Platform() {
            @Override public String name() { return "FFReverseTest-" + scheme; }

            @Override
            public Resolution resolve(final URI uri) {
                return scheme.equals(uri.getScheme()) ? new Resolution(null, new Source(type, null, null, new HttpHeaders(), qualities, tracks, null)) : null;
            }
        };
    }

    // THE NUMBER ON THE SCREEN, OR -1 WITHOUT ONE
    private static int number(final HeadlessGFXEngine gfx) {
        final ByteBuffer plane = gfx.lastUpload();
        return plane == null ? -1 : CountedMedia.number(plane.duplicate(), WIDTH, gfx.height());
    }

    private static int gray(final HeadlessGFXEngine gfx) {
        final ByteBuffer plane = gfx.lastUpload();
        return plane == null ? -1 : plane.get(0) & 0xFF;
    }

    private static void shows(final MediaPlayer player, final HeadlessGFXEngine gfx, final int number) {
        assertTrue(PlayerWait.awaitCondition(() -> player.paused() && number(gfx) == number, TIMEOUT_MS), () -> "it must show " + number + ", not " + number(gfx) + " at " + player.time() + " " + player.status());
    }

    private static void near(final MediaPlayer player, final Timeline clock) {
        assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.abs(player.time() - clock.timeMs()) <= NEAR_MS, TIMEOUT_MS),
                () -> "the player must play on the clock, it is " + player.status() + " at " + player.time() + " of " + clock.timeMs());
    }

    private static int count(final LogCapture capture, final String start) {
        return (int) capture.events().stream().filter(event -> event.getMessage().getFormattedMessage().startsWith(start)).count();
    }

    private static void noThreads(final FFMediaPlayer player) {
        assertTrue(PlayerWait.awaitCondition(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.isAlive() && thread.getName().matches("FFThread-\\d+-(video|audio|demux|track|lifecycle)")), TIMEOUT_MS),
                () -> "a thread outlived " + player + ": " + Thread.getAllStackTraces().keySet());
    }

    // WHAT A SCREEN SAW: EACH PICTURE AND WHERE THE PLAYER WAS THEN, READ EVERY MILLISECOND
    private static final class Screen implements AutoCloseable {
        private final ConcurrentLinkedQueue<int[]> seen = new ConcurrentLinkedQueue<>();
        private final Thread thread;

        private Screen(final HeadlessGFXEngine gfx, final MediaPlayer player) {
            this.thread = new Thread(() -> {
                long last = 0L;
                while (!Thread.currentThread().isInterrupted()) {
                    final long uploads = gfx.uploadCount();
                    if (uploads != last) {
                        last = uploads;
                        this.seen.add(new int[] { number(gfx), (int) player.time() });
                    }
                    try { Thread.sleep(1L); }
                    catch (final InterruptedException e) { return; }
                }
            }, "screen");
            this.thread.start();
        }

        private List<int[]> shown() { return List.copyOf(this.seen); }

        @Override
        public void close() throws InterruptedException {
            this.thread.interrupt();
            this.thread.join();
        }
    }
}
