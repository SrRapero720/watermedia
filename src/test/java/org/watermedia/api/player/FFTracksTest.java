package org.watermedia.api.player;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.CountedMedia;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.OpenALContext;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;
import org.watermedia.test.support.ToyFormat;

import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies an {@link FFMediaPlayer} whose tracks do not match, whose decoder fails, whose source turns out live or a still, and whose speed changes at an awkward time. */
@DisplayName("FFMediaPlayer on uneven media")
public class FFTracksTest {

    private static final long MRL_TIMEOUT_MS = 60_000L;
    private static final long TIMEOUT_MS = 15_000L;
    private static final long NEAR_MS = 200L;
    private static final int FRAME_MS = 40;

    @TempDir
    static Path media;

    // INTERNAL API

    @BeforeAll
    static void boot() {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
        ToyFormat.register();
    }

    @AfterEach
    void nothingOpen() {
        ToyFormat.reset();
        assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        assertEquals(0, ToyFormat.OPEN.get(), "every demuxer and decoder was closed");
    }

    // NESTED TYPES

    @Nested
    @DisplayName("Sound shorter than the picture")
    class Uneven {

        @Test
        @DisplayName("Backwards from past the end of a short sound the picture starts at once, and the sound joins in its place")
        void shortSoundBackwards() throws Exception {
            ToyFormat.soundUntil = 100;       // 4 s OF 16
            ToyFormat.padding = 200_000;      // THE PICTURES IN BETWEEN PASS WHAT A QUEUE HOLDS
            ToyFormat.decodeMs = 20L;         // AND TAKE 6 s TO DECODE
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            try (final OpenALContext al = OpenALContext.open()) {
                final ALEngine engine = PlayerAPI.alEngine();
                final FFMediaPlayer player = new FFMediaPlayer(toy("short.toy", MediaType.VIDEO, 400, FRAME_MS), 0, gfx, engine);
                try {
                    player.mute(true);
                    player.speed(-1f);
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && gfx.uploadCount() > 3, 3_500L), () -> "it waits for a sound that is not there, " + player.status());
                    ToyFormat.decodeMs = 0L;
                    assertTrue(player.time() > 14_000L, () -> "at " + player.time());
                    assertTrue(player.seek(12_000L));
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 11_900L, TIMEOUT_MS));
                    assertTrue(player.time() > 10_500L, () -> "the seek lands where it was sent, not at " + player.time());
                    assertEquals(0L, engine.pendingMs());

                    assertTrue(player.seek(5_000L));
                    joins(player, engine, 4_000L);
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("Forward to before a late sound the picture starts where the seek went, and the sound joins in its place")
        void lateSoundForward() throws Exception {
            ToyFormat.soundFrom = 100;
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            try (final OpenALContext al = OpenALContext.open()) {
                final ALEngine engine = PlayerAPI.alEngine();
                final FFMediaPlayer player = new FFMediaPlayer(toy("late.toy", MediaType.VIDEO, 250, FRAME_MS), 0, gfx, engine);
                try {
                    player.mute(true);
                    player.start();
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING), () -> "it is " + player.status());
                    assertTrue(player.seek(3_000L));
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 3_050L, TIMEOUT_MS));
                    assertTrue(player.time() < 3_700L, () -> "the seek lands where it was sent, not at " + player.time());
                    joins(player, engine, 4_000L);
                } finally {
                    player.release();
                }
            }
        }

        // THE CLOCK GOES ON AT ITS PACE UNTIL THE SOUND STARTS AT edgeMs, NEITHER BEFORE NOR WITH A JUMP
        private void joins(final FFMediaPlayer player, final ALEngine engine, final long edgeMs) throws InterruptedException {
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
            long last = player.time(), at = System.nanoTime();
            while (engine.pendingMs() == 0L) {
                final long time = player.time(), now = System.nanoTime();
                final long passed = (now - at) / 1_000_000L;
                assertTrue(Math.abs(time - last) <= passed + 150L, "the clock went from " + last + " to " + time + " in " + passed);
                last = time;
                at = now;
                Thread.sleep(2L);
            }
            final long joined = last;
            assertTrue(Math.abs(joined - edgeMs) <= NEAR_MS, () -> "the sound joins at " + joined);
            Thread.sleep(300L);
            assertTrue(player.playing() && Math.abs(player.time() - edgeMs) < 900L, () -> "at " + player.time());
        }

        @Test
        @DisplayName("Paused with sound, a step goes to the picture beside, whatever sound the engine already took")
        void stepsWithSound() throws Exception {
            final Path file = CountedMedia.video(media.resolve("steps.mkv"), 192, 64, 25, 250, 25, 2, true);
            try (final OpenALContext al = OpenALContext.open()) {
                for (final float speed: new float[] { 1f, -1f }) {
                    final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                    final ALEngine engine = PlayerAPI.alEngine();
                    final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, gfx, engine);
                    try {
                        player.mute(true);
                        player.speed(speed);
                        player.start();
                        assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.abs(player.time() - (speed > 0f ? 0L : 10_000L)) > 600L && engine.pendingMs() > 120L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                        assertTrue(player.pause());
                        assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
                        final long from = player.time();
                        for (int step = 1; step <= 3; step++) {
                            assertTrue(speed > 0f ? player.nextFrame() : player.previousFrame());
                            assertTrue(PlayerWait.awaitCondition(player::paused, TIMEOUT_MS));
                            final long moved = Math.abs(player.time() - from);
                            final int steps = step;
                            assertTrue(moved <= steps * 40L + 80L, () -> steps + " steps went " + moved + " ms from " + from);
                        }
                    } finally {
                        player.release();
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("Speeds")
    class Speeds {

        @Test
        @DisplayName("A follower whose engine cannot play the speed of its session goes quiet at once, with what was already decoded too")
        void quietFollower() throws Exception {
            final JSEngine engine = PlayerAPI.jsEngine();
            if (!engine.format(SampleType.S16, 1, 48_000)) {
                engine.release();
                abort("no Java Sound line");
            }
            final Path file = media.resolve("follow.wav");
            Fixtures.wav(file, 48_000, 1, Fixtures.tone((short) 5_000, 48_000 * 20));
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, null, engine);
            try {
                player.mute(true);
                player.sync(new MediaPlayer.PlayerState(1, Status.PLAYING, 0L, 20_000L, 1f, false, false));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && engine.pendingMs() > 200L, TIMEOUT_MS));
                player.sync(new MediaPlayer.PlayerState(2, Status.PLAYING, player.time(), 20_000L, 2f, false, false));
                assertTrue(PlayerWait.awaitCondition(() -> player.speed() == 2f && engine.pendingMs() == 0L, TIMEOUT_MS));
                Thread.sleep(50L);
                for (int i = 0; i < 100; i++) {
                    assertEquals(0L, engine.pendingMs(), "sound at the wrong speed");
                    Thread.sleep(5L);
                }
                assertTrue(Math.abs(player.drift()) <= NEAR_MS, () -> "drift " + player.drift());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("In silence backwards over the start, a media that repeats follows its clock on every round")
        void silentRounds() throws Exception {
            try (final OpenALContext al = OpenALContext.open()) {
                final FFMediaPlayer player = new FFMediaPlayer(toy("rounds.toy", MediaType.VIDEO, 100, FRAME_MS), 0, new HeadlessGFXEngine(false), PlayerAPI.alEngine());
                final Timeline clock = new Timeline(3_900L, -6f, false);
                try {
                    player.mute(true);
                    player.repeat(true);
                    player.tolerance(1_900L); // ONLY THE REPEAT BRINGS IT BACK SOONER
                    player.clock(clock);
                    player.start();
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                    // ABOUT FIVE ROUNDS OF 4 s. ONE THAT WAITS AT 0 FOR THE TOLERANCE IS OVER 500 ms AWAY FOR A THIRD OF IT
                    int far = 0, all = 0;
                    final long until = System.nanoTime() + 3_300_000_000L;
                    while (System.nanoTime() < until) {
                        all++;
                        if (Math.abs(MediaPlayer.circular(clock.timeMs() - player.time(), 4_000L)) > 500L) far++;
                        Thread.sleep(5L);
                    }
                    final int away = far * 100 / all;
                    assertTrue(away < 15, () -> away + "% of the time it was over 500 ms away");
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("In silence and slowly over the start, the repeat comes at once and not when the clock is out of tolerance")
        void slowSilentRound() throws Exception {
            final JSEngine engine = PlayerAPI.jsEngine();
            if (!engine.format(SampleType.S16, 1, 48_000)) {
                engine.release();
                abort("no Java Sound line");
            }
            // JAVA SOUND ONLY PLAYS AT 1x, AND AT -0.05x THE CLOCK IS NEVER A WHOLE MILLISECOND BELOW 0 BEFORE IT IS PUT THERE AGAIN
            final FFMediaPlayer player = new FFMediaPlayer(toy("slow.toy", MediaType.VIDEO, 100, FRAME_MS), 0, new HeadlessGFXEngine(false), engine);
            final Timeline clock = new Timeline(60L, -0.05f, false);
            try {
                player.mute(true);
                player.repeat(true);
                player.tolerance(1_500L);
                player.clock(clock);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 500L, TIMEOUT_MS));
                assertTrue(PlayerWait.awaitCondition(() -> clock.timeMs() < 0L, TIMEOUT_MS));
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 3_000L, 1_000L), () -> "it stands at " + player.time() + " with the clock at " + clock.timeMs());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Back from a clock too fast to follow backwards, every picture shows again at once")
        void slowsDownBackwards() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            // GROUPS OF 10 PICTURES OF 600 ms
            final FFMediaPlayer player = new FFMediaPlayer(toy("fast.toy", MediaType.VIDEO, 100, 600), 0, gfx, null);
            final Timeline clock = new Timeline(59_000L, -8f, false);
            ToyFormat.decodeMs = 120L;
            try {
                player.clock(clock);
                player.start();
                // INSIDE A GROUP OF WHICH ONLY THE KEYFRAME WAS DECODED, WHICH IS STILL FAR
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && gray(gfx) % 10 == 0 && clock.timeMs() - gray(gfx) * 600L > 2_400L && ((Pipeline) field(player, "decoder")).leapt(), TIMEOUT_MS), () -> "it never leapt, on " + gray(gfx) + " at " + clock.timeMs());
                ToyFormat.decodeMs = 0L;
                clock.run(-1f);
                assertTrue(PlayerWait.awaitCondition(() -> gray(gfx) % 10 != 0 && Math.abs(gray(gfx) * 600L - clock.timeMs()) <= 1_400L, 1_800L), () -> "it stands on " + gray(gfx) + " at " + clock.timeMs());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A keyframe whose decoder fails while it drains costs that one, and back at 1x the pictures go on")
        void failedDrain() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(toy("drain.toy", MediaType.VIDEO, 250, FRAME_MS), 0, gfx, null);
            final Timeline clock = new Timeline(0L, 6f, false);
            ToyFormat.decodeMs = 45L;
            ToyFormat.drainFails = true;
            try {
                player.clock(clock);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 6_000L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                ToyFormat.decodeMs = 0L;
                clock.run(1f);
                assertTrue(PlayerWait.awaitCondition(() -> player.speed() == 1f, TIMEOUT_MS));
                final long uploads = gfx.uploadCount();
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > uploads + 10, 2_500L), () -> (gfx.uploadCount() - uploads) + " pictures since");
            } finally {
                player.release();
            }
        }

        @ParameterizedTest(name = "to {0}")
        @ValueSource(floats = { 1f, -1f })
        @DisplayName("A speed turned while the source opens starts from the end it plays from")
        void turnedWhileLoading(final float speed) throws Exception {
            final byte[] body = Files.readAllBytes(CountedMedia.video(media.resolve("turn.mp4"), 192, 64, 25, 100, 25, 0, false));
            final AtomicReference<CountDownLatch> hold = new AtomicReference<>(new CountDownLatch(0));
            final boolean cache = WaterMediaConfig.codecs.ffmpeg.cache;
            WaterMediaConfig.codecs.ffmpeg.cache = false;
            try (final LocalHttp http = LocalHttp.start("/", exchange -> {
                try { hold.get().await(); } catch (final InterruptedException e) { Thread.currentThread().interrupt(); }
                LocalHttp.respondRange(exchange, "video/mp4", body);
            }, Executors.newCachedThreadPool())) {
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final MRL mrl = resolve(http.uri("/turn.mp4"));
                final FFMediaPlayer player = new FFMediaPlayer(mrl, 0, gfx, null);
                try {
                    // THE RUN PICKED ITS DIRECTION AND ITS SOURCE DOES NOT ANSWER UNTIL THE SPEED CHANGED
                    player.speed(-speed);
                    hold.set(new CountDownLatch(1));
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> field(player, "decoder") != null, TIMEOUT_MS));
                    assertTrue(player.speed(speed));
                    hold.get().countDown();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() || player.ended() || player.error(), TIMEOUT_MS));
                    assertTrue(player.playing(), () -> "it is " + player.status() + " " + player.exception());
                    assertTrue(speed > 0f ? player.time() < 1_000L : player.time() > 3_000L, () -> "at " + speed + " it starts at " + player.time());
                    assertEquals(speed, player.speed());
                } finally {
                    hold.get().countDown();
                    player.release();
                }
            } finally {
                WaterMediaConfig.codecs.ffmpeg.cache = cache;
            }
        }
    }

    @Nested
    @DisplayName("Sources that turn out to be something else")
    class Surprises {

        @Test
        @DisplayName("A source without a length asked to play backwards is not sought, which would open a live one again")
        void liveIsNotSought() throws Exception {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
            final FFMediaPlayer player = new FFMediaPlayer(toy("edge.toy", MediaType.VIDEO, 110, FRAME_MS), 0, gfx, null);
            ToyFormat.SEEKS.set(0);
            try {
                player.speed(-1f);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && gfx.uploadCount() > 5, TIMEOUT_MS), () -> player.status() + " " + player.exception());
                assertEquals(0, ToyFormat.SEEKS.get());
            } finally {
                player.release();
            }
        }

        @ParameterizedTest(name = "at {0}")
        @ValueSource(floats = { 8f, -8f, -1f })
        @DisplayName("One a clock of the host drove until it turned out live goes on at 1x with every picture and its sound")
        void turnsLiveUnderAClock(final float speed) throws Exception {
            try (final OpenALContext al = OpenALContext.open(); final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final ALEngine engine = PlayerAPI.alEngine();
                final FFMediaPlayer player = new FFMediaPlayer(toy("turned.toy", MediaType.VIDEO, 1_000, FRAME_MS), 0, gfx, engine);
                final Timeline clock = new Timeline(20_000L, speed, false);
                try {
                    player.mute(true);
                    player.clock(clock);
                    player.start();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.speed() == speed && Math.abs(player.time() - 20_000L) > 400L, TIMEOUT_MS));
                    final Field live = FFMediaPlayer.class.getDeclaredField("hlsLiveSource");
                    live.setAccessible(true);
                    // AS THE PROBE OF A PLAYLIST SAYS IT, AFTER THE START. A NEW PIPELINE ASKS AGAIN AND GETS THE SAME ANSWER
                    live.set(player, true);
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && engine.pendingMs() > 0L && !(boolean) field(player, "reversed"), TIMEOUT_MS), () -> "no sound, " + player.status() + " " + player.exception());
                    // WHAT PLAYED BACKWARDS OPENS AGAIN AT THE EDGE, SINCE A LIVE SOURCE IS NOT SOUGHT, AND WHAT PLAYED FORWARD GOES ON
                    assertEquals(speed < 0f ? 2L : 1L, capture.events().stream().filter(event -> event.getMessage().getFormattedMessage().startsWith("FFMediaPlayer started")).count(), "how many times it opened");
                    final long uploads = gfx.uploadCount(), started = System.nanoTime();
                    Thread.sleep(1_500L);
                    final long took = (System.nanoTime() - started) / 1_000_000L;
                    final long shown = gfx.uploadCount() - uploads;
                    assertTrue(player.playing(), () -> player.status() + " " + player.exception());
                    assertTrue(shown >= took / FRAME_MS / 2L, () -> shown + " pictures in " + took + " ms");
                } finally {
                    player.release();
                }
            }
        }

        @Test
        @DisplayName("A single picture in a video plays backwards no more than any still: it goes to 1x and its display time ends it")
        void stillVideo() throws Exception {
            final Path file = media.resolve("still.webm");
            try (final Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, file)) {
                muxer.video(64, 48, 1f, Codec.VP8);
                muxer.frame(Frame.of(ByteBuffer.allocateDirect(64 * 48 * 4), 64, 48, PixelFormat.BGRA));
            }
            final FFMediaPlayer player = new FFMediaPlayer(resolve(file.toUri()), 0, new HeadlessGFXEngine(false), null);
            try {
                player.displayTime(1_500L);
                player.speed(-1f);
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
                final long started = System.nanoTime();
                assertTrue(PlayerWait.awaitCondition(() -> player.speed() == 1f, TIMEOUT_MS));
                assertFalse(player.speed(-1f), "nor does it take it again, as a session would insist");
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it is " + player.status() + " at " + player.time());
                final long took = (System.nanoTime() - started) / 1_000_000L;
                assertTrue(took >= 1_000L && took < 4_000L, () -> "it was shown for " + took);
                assertEquals(1f, player.speed());
                assertEquals(WaterMedia.WARN_PLAYER_REVERSE, player.warnings().get(0).code());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("Backwards without a known length there is no end to repeat from, so it ends")
        void repeatWithoutLength() throws Exception {
            final FFMediaPlayer player = new FFMediaPlayer(toy("unknown.toy", MediaType.VIDEO, 100, FRAME_MS), 0, new HeadlessGFXEngine(false), null);
            try {
                player.repeat(true);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 300L, TIMEOUT_MS));
                // A PLAYLIST THAT SEEKS AND SAYS NO LENGTH
                set(player, "hlsLiveSource", false);
                set(player, "mediaDurationMs", 0L);
                assertTrue(player.speed(-1f));
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it is " + player.status() + " at " + player.time());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A follower plays a clip shorter than its tolerance once, not again and again while the session goes on")
        void shortClipOnce() throws Exception {
            for (final float speed: new float[] { 1f, -1f }) {
                final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
                final FFMediaPlayer player = new FFMediaPlayer(toy("clip.toy", MediaType.VIDEO, 20, FRAME_MS), 0, gfx, null);
                try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                    // THE SESSION BELIEVES IT IS LONGER, AS ONE THAT TOOK ANOTHER QUALITY'S LENGTH DOES, SO IT GOES ON
                    // A TICKER THAT WAKES LATE FINDS LESS THAN HALF OF IT LEFT, SO THE SESSION SAYS IT AGAIN UNTIL THE PLAYER STARTS
                    assertTrue(PlayerWait.awaitCondition(() -> {
                        if (player.waiting()) player.sync(new MediaPlayer.PlayerState(1, Status.PLAYING, speed > 0f ? 0L : 800L, 800L, speed, false, false));
                        return !player.waiting();
                    }, TIMEOUT_MS), "it never started");
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it never played, " + player.status());
                    Thread.sleep(1_500L);
                    assertTrue(player.ended(), () -> "it is " + player.status());
                    assertEquals(1L, capture.events().stream().filter(event -> event.getMessage().getFormattedMessage().startsWith("Start requested")).count(), "it starts once");
                } finally {
                    player.release();
                }
            }
        }
    }

    // UTILITY

    private static MRL toy(final String name, final MediaType kind, final int frames, final int frameMs) throws Exception {
        return resolve(ToyFormat.write(media.resolve(name), kind, frames, frameMs).toUri());
    }

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL must resolve");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        return mrl;
    }

    private static int gray(final HeadlessGFXEngine gfx) {
        final ByteBuffer plane = gfx.lastUpload();
        return plane == null ? -1 : plane.get(0) & 0xFF;
    }

    private static Object field(final FFMediaPlayer player, final String name) {
        try {
            final Field field = FFMediaPlayer.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(player);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void set(final FFMediaPlayer player, final String name, final Object value) throws ReflectiveOperationException {
        final Field field = FFMediaPlayer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(player, value);
    }
}
