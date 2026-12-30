package org.watermedia.api.player;

import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.AudioCodec;
import org.watermedia.api.codecs.Container;
import org.watermedia.api.codecs.VideoCodec;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies how an {@link FFMediaPlayer} follows a clock of the host: where it starts, jumps, pauses, repeats and ends, and what its sound does. */
@DisplayName("FFMediaPlayer on a clock of the host")
public class FFHostClockTest {

    // TIMEOUTS
    private static final long MRL_TIMEOUT_MS = 3_000L;
    private static final long LOAD_TIMEOUT_MS = 15_000L;
    private static final long OBSERVE_MS = 700L;
    // MEDIA
    private static final int WIDTH = 96;
    private static final int HEIGHT = 64;
    private static final int FPS = 25;
    private static final int SECONDS = 12;
    private static final int RATE_HZ = 48_000;
    private static final long NEAR_MS = 120L;       // HOW FAR THE PLAYER MAY BE FROM A CLOCK IT FOLLOWS, WITH THE TWO READINGS APART
    private static final long SLOW_REPLY_MS = 400L; // WHAT EACH REQUEST OF THE SLOW ORIGIN TAKES
    private static final int SLOW_SEEKS = 4;        // THE JUMP AND A FEW CORRECTIONS, WHERE A LOOP ASKS FOR ONE A SECOND
    private static final long SLOW_WATCH_MS = 8_000L;

    @TempDir
    static Path media;
    private static Path video;
    private static Path sound;

    private boolean cache; // THE PROCESS-WIDE CACHE SWITCH AS THE CASE FOUND IT

    // INTERNAL API

    @BeforeAll
    static void boot() throws Exception {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping the clock tests of FFMediaPlayer");
        video = media.resolve("video.mkv");
        Fixtures.clip(video, Container.MKV, VideoCodec.H264, null, WIDTH, HEIGHT, FPS, SECONDS);
        sound = media.resolve("sound.wav");
        Fixtures.wav(sound, RATE_HZ, 1, Fixtures.tone((short) 7_000, RATE_HZ * SECONDS));
    }

    @BeforeEach
    void configure() {
        this.cache = WaterMediaConfig.codecs.ffmpeg.cache;
        WaterMediaConfig.codecs.ffmpeg.cache = false;
    }

    @AfterEach
    void restore() { WaterMediaConfig.codecs.ffmpeg.cache = this.cache; }

    // NESTED TYPES

    @Nested
    @DisplayName("Video")
    class Video {

        @Test
        @DisplayName("A run starts where the clock is, a jump past the tolerance is a seek and a smaller one is not")
        void followsJumps() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final Timeline clock = new Timeline(6_000L, 1f, false);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                assertTrue(player.clock(clock));
                assertSame(clock, player.clock());
                assertTrue(player.start());
                near(player, clock);
                assertEquals(1, seeks(capture), "the run goes to the clock with one seek");

                clock.move(clock.timeMs() - 3_000L);
                near(player, clock);
                assertEquals(2, seeks(capture), "a jump back is one seek");
                clock.move(clock.timeMs() + 400L);
                near(player, clock);
                final long shown = gfx.uploadCount();
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > shown + 5, LOAD_TIMEOUT_MS), "the picture goes on");
                assertEquals(2, seeks(capture), "a jump inside the tolerance is no seek");
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A held clock pauses the player and one that runs again resumes it, at the speed it says")
        void followsPauseAndSpeed() throws Exception {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, new HeadlessGFXEngine(false), null);
            final Timeline clock = new Timeline(0L, 1f, false);
            try {
                player.clock(clock);
                player.start();
                near(player, clock);
                clock.run(0f);
                assertTrue(PlayerWait.awaitStatus(player, LOAD_TIMEOUT_MS, Status.PAUSED), "a held clock pauses");
                final long held = player.time();
                Thread.sleep(OBSERVE_MS);
                assertEquals(held, player.time(), "nothing moves while it is held");
                clock.run(2f);
                near(player, clock);
                assertEquals(2f, player.speed(), "the player reports the speed of the clock");

                // BACK ON ITS OWN CLOCK IT GOES ON FROM THERE AT ITS OWN SPEED
                final long left = player.time();
                assertTrue(player.clock(null));
                assertTrue(player.clock() instanceof DefaultClock);
                assertEquals(1f, player.speed());
                clock.move(0L);
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.playing() && player.time() > left, () -> "the player goes on alone, at " + player.time() + " " + player.status());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A clock that only reads refuses the controls, and one that takes orders is asked only for what changes something")
        void asksTheClock() {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, new HeadlessGFXEngine(false), null);
            final Timeline deaf = new Timeline(1_000L, 1f, false);
            final Timeline clock = new Timeline(1_000L, 1f, true);
            try {
                player.clock(new SimpleClock(deaf::timeMs, deaf::speed));
                player.start();
                near(player, deaf);
                assertFalse(player.pause());
                assertFalse(player.seek(5_000L));
                assertFalse(player.speed(2f));
                assertTrue(player.playing(), "a refused order changes nothing");

                player.clock(clock);
                near(player, clock);
                assertFalse(player.resume(), "it already plays");
                assertEquals(0, clock.orders.get(), "what changes nothing is not asked");
                assertTrue(player.pause());
                assertFalse(player.pause(), "it is already paused");
                assertEquals(1, clock.orders.get());
                assertEquals(0f, clock.speed(), "the clock took the pause");
                assertTrue(player.seek(8_000L));
                assertEquals(8_000L, clock.timeMs());
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && player.time() == 8_000L, LOAD_TIMEOUT_MS), () -> "the seek lands paused, " + player.status() + " at " + player.time());
                assertTrue(player.nextFrame());
                assertEquals(8_040L, clock.timeMs(), "a step moves the clock too");
                assertTrue(player.resume());
                near(player, clock);
                // THE LOOP READS THE CLOCK WHILE THE ORDER IS STILL ON ITS WAY, AND THE CALL STILL ANSWERS THAT IT CHANGED SOMETHING
                player.clock(new MasterClock() {
                    @Override public long timeMs() { return clock.timeMs(); }
                    @Override public float speed() { return clock.speed(); }

                    @Override
                    public boolean pause(final boolean paused) {
                        clock.run(paused ? 0f : 1f);
                        return PlayerWait.awaitCondition(() -> player.paused() == paused, LOAD_TIMEOUT_MS);
                    }
                });
                near(player, clock);
                assertTrue(player.pause());
                assertTrue(player.resume());
                player.clock(clock);
                near(player, clock);
                assertTrue(player.speed(6f), "a clock of the host has no range");
                near(player, clock);
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Past the end the last picture stays without ENDED, and the player goes on as soon as the clock comes back")
        void staysAtTheEnd() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            final Timeline clock = new Timeline(2_000L, 1f, false);
            try {
                player.clock(clock);
                player.start();
                near(player, clock);
                final long duration = player.duration();
                clock.move(duration + 60_000L);
                assertTrue(PlayerWait.awaitCondition(() -> player.time() == duration, LOAD_TIMEOUT_MS), () -> "the player waits at its end, at " + player.time());
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.playing(), () -> "the clock decides, not the end: " + player.status());
                final long shown = gfx.uploadCount();
                Thread.sleep(OBSERVE_MS);
                assertEquals(shown, gfx.uploadCount(), "the last picture stays");

                // CLOSER TO THE END THAN THE TOLERANCE, WHERE ONLY A SEEK HAS PICTURES AGAIN
                clock.move(duration - 900L);
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > shown, LOAD_TIMEOUT_MS), "the picture goes on");
                clock.move(-3_000L);
                assertTrue(PlayerWait.awaitCondition(() -> player.time() == 0L && player.playing(), LOAD_TIMEOUT_MS), () -> "before the start it waits at 0, at " + player.time());
                near(player, clock);
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("With repeat the time of the clock wraps around the media, and the loop costs no seek of the correction")
        void repeats() {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, gfx, null);
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                player.repeat(true);
                final Timeline clock = new Timeline(5L * SECONDS * 1_000L + 9_500L, 1f, false);
                player.clock(clock);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 9_000L, LOAD_TIMEOUT_MS), () -> "the run starts inside the media, at " + player.time());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 500L && player.time() < 3_000L, LOAD_TIMEOUT_MS), () -> "the media starts over, at " + player.time());
                final long duration = player.duration();
                assertTrue(Math.abs(MediaPlayer.circular(clock.timeMs() - player.time(), duration)) <= NEAR_MS, "it stays on the clock");
                assertEquals(1, seeks(capture), "only the start was a seek");

                // 200 ms BEFORE THE WRAP THE START OF THE MEDIA IS CLOSER THAN THE TOLERANCE
                assertTrue(player.stop());
                assertTrue(PlayerWait.awaitStatus(player, LOAD_TIMEOUT_MS, Status.STOPPED));
                clock.move(duration * 3L - 200L);
                assertTrue(player.start());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 500L && player.time() < 3_000L, LOAD_TIMEOUT_MS), () -> "the run goes on, at " + player.time());
                assertEquals(1, seeks(capture), "the short way around needs no seek");
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A clock that throws or has no speed leaves the player on its last answer, with one warning")
        void survivesABrokenClock() throws Exception {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(video.toUri()), 0, new HeadlessGFXEngine(false), null);
            final Timeline clock = new Timeline(1_000L, 1f, false);
            final AtomicBoolean broken = new AtomicBoolean();
            final AtomicBoolean unspeakable = new AtomicBoolean();
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                player.clock(new SimpleClock(() -> {
                    if (broken.get()) throw new IllegalStateException("no timeline");
                    return clock.timeMs();
                }, () -> unspeakable.get() ? Float.NaN : clock.speed()));
                player.start();
                near(player, clock);
                broken.set(true);
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.playing());
                assertTrue(Math.abs(player.time() - clock.timeMs()) <= NEAR_MS, "it goes on at the last speed");
                assertEquals(WaterMedia.WARN_PLAYER_CLOCK, player.warnings().get(0).code());
                assertEquals(1, player.warnings().size());
                broken.set(false);
                unspeakable.set(true);
                Thread.sleep(OBSERVE_MS);
                assertTrue(player.playing());
                assertEquals(1L, capture.events().stream().filter(event -> event.getMessage().getFormattedMessage().contains("(wm_warn:1130)")).count(), "it is reported once");
                unspeakable.set(false);
                near(player, clock);
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A source that answers slowly lands on the clock and is never sought in a loop")
        void slowSourceSettles() throws Exception {
            final byte[] body = Files.readAllBytes(video);
            try (final LocalHttp http = LocalHttp.start("/", exchange -> slow(exchange, body), Executors.newCachedThreadPool())) {
                final FFMediaPlayer player = new FFMediaPlayer(resolve(http.uri("/clip.mkv")), 0, new HeadlessGFXEngine(false), null);
                final Timeline clock = new Timeline(0L, 1f, false);
                player.tolerance(200L); // LESS THAN A REQUEST TAKES
                try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                    player.clock(clock);
                    player.start();
                    assertTrue(PlayerWait.awaitStatus(player, LOAD_TIMEOUT_MS, Status.PLAYING), () -> "the video starts, landed " + player.status());
                    clock.move(1_000L);
                    clock.run(0.25f);
                    clock.move(6_000L);
                    final int before = seeks(capture);
                    Thread.sleep(SLOW_WATCH_MS);
                    final int asked = seeks(capture) - before;
                    assertTrue(asked <= SLOW_SEEKS, "the player asked for " + asked + " seeks");
                    assertTrue(player.playing() && Math.abs(player.time() - clock.timeMs()) <= NEAR_MS, () -> "it plays on the clock, at " + player.time() + " of " + clock.timeMs() + " " + player.status());
                } finally {
                    player.release();
                }
            }
        }

        private void slow(final HttpExchange exchange, final byte[] body) {
            try {
                Thread.sleep(SLOW_REPLY_MS);
                LocalHttp.respondRange(exchange, "video/x-matroska", body);
            } catch (final Exception e) {
                exchange.close();
            }
        }
    }

    @Nested
    @DisplayName("Sound alone")
    class Sound {

        @Test
        @DisplayName("The sound starts on the clock, starts over after a jump and what is heard stays by it")
        void followsTheClock() throws Exception {
            final JSEngine engine = engine();
            final FFMediaPlayer player = new FFMediaPlayer(resolve(sound.toUri()), 0, null, engine);
            final Timeline clock = new Timeline(3_000L, 1f, false);
            player.mute(true);
            try {
                player.clock(clock);
                player.start();
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> engine.pendingMs() > 0, LOAD_TIMEOUT_MS), "the sound plays");
                // INSIDE THE TOLERANCE ONLY THE SOUND STARTS OVER: WHAT WAS QUEUED FOR THE OLD PLACE IS NOT HEARD
                assertTrue(PlayerWait.awaitCondition(() -> engine.pendingMs() > 200L, LOAD_TIMEOUT_MS), "the engine has sound ahead");
                try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                    clock.move(clock.timeMs() + 500L);
                    assertTrue(PlayerWait.awaitCondition(() -> capture.events().stream().anyMatch(event -> event.getMessage().getFormattedMessage().startsWith("The sound starts over")), LOAD_TIMEOUT_MS), "the old sound was played to its end");
                }
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> engine.pendingMs() > 0, LOAD_TIMEOUT_MS), "the sound goes on after the jump");
                clock.move(9_000L);
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> engine.pendingMs() > 0, LOAD_TIMEOUT_MS), "the sound goes on after the seek");
                clock.run(0f);
                assertTrue(PlayerWait.awaitStatus(player, LOAD_TIMEOUT_MS, Status.PAUSED));
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A speed the engine cannot play is silent but goes on, and the sound comes back in its place")
        void silentWhenTheEngineCannot() {
            final JSEngine engine = engine();
            final FFMediaPlayer player = new FFMediaPlayer(resolve(sound.toUri()), 0, null, engine);
            final Timeline clock = new Timeline(0L, 1f, false);
            player.mute(true);
            try {
                player.clock(clock);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && engine.pendingMs() > 0, LOAD_TIMEOUT_MS), "the sound plays");
                clock.run(2f);
                near(player, clock);
                assertTrue(PlayerWait.awaitCondition(() -> player.speed() == 2f && engine.pendingMs() == 0L, LOAD_TIMEOUT_MS), "what was queued is dropped");
                assertFalse(PlayerWait.awaitCondition(() -> engine.pendingMs() > 0L, OBSERVE_MS), "nothing sounds at a speed the engine lacks");
                near(player, clock);
                clock.run(1f);
                assertTrue(PlayerWait.awaitCondition(() -> engine.pendingMs() > 0, LOAD_TIMEOUT_MS), "the sound comes back");
                near(player, clock);
            } finally {
                player.release();
            }
        }

        // A JAVA SOUND ENGINE, WHICH ONLY PLAYS AT 1x, OR AN ABORTED TEST WHERE NO LINE TAKES THE SOUND
        private JSEngine engine() {
            final JSEngine engine = PlayerAPI.jsEngine();
            if (engine.format(SampleType.S16, 1, RATE_HZ)) return engine;
            engine.release();
            return abort("no Java Sound line plays mono S16 at " + RATE_HZ + " Hz");
        }
    }

    // UTILITY

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL must resolve");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        return mrl;
    }

    // WAITS UNTIL THE PLAYER PLAYS WHERE THE CLOCK IS
    private static void near(final MediaPlayer player, final Timeline clock) {
        assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.abs(player.time() - clock.timeMs()) <= NEAR_MS, LOAD_TIMEOUT_MS),
                () -> "the player must play on the clock, it is " + player.status() + " at " + player.time() + " of " + clock.timeMs());
    }

    private static int seeks(final LogCapture capture) {
        int count = 0;
        for (final LogEvent event: capture.events()) if (event.getMessage().getFormattedMessage().startsWith("Seek requested")) count++;
        return count;
    }
}
