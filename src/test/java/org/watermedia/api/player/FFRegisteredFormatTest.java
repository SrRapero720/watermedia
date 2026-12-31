package org.watermedia.api.player;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;
import org.watermedia.test.support.ToyFormat;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies that an {@link FFMediaPlayer} plays the video and sound formats mods register, with and without FFmpeg, and leaves nothing of them open. */
@DisplayName("FFMediaPlayer on registered formats")
public class FFRegisteredFormatTest {

    private static final long MRL_TIMEOUT_MS = 3_000L;
    private static final long TIMEOUT_MS = 15_000L;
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
        ToyFormat.decodeMs = 0L;
        assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        assertEquals(0, ToyFormat.OPEN.get(), "every demuxer and decoder was closed");
    }

    @Test
    @DisplayName("A video over HTTP plays, seeks on its frame, steps, repeats and ends")
    void playsVideo() throws Exception {
        final byte[] body = Files.readAllBytes(ToyFormat.write(media.resolve("video.toy"), MediaType.VIDEO, 100, FRAME_MS));
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine();
        try (final LocalHttp http = LocalHttp.start("/", exchange -> LocalHttp.respond(exchange, "application/octet-stream", body, 0L))) {
            final FFMediaPlayer player = new FFMediaPlayer(resolve(http.uri("/video.toy")), 0, gfx, null);
            try {
                assertTrue(player.start());
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && gfx.uploadCount() > 3, TIMEOUT_MS), () -> "landed " + player.status() + " " + player.exception());
                assertEquals(4_000L, player.duration());
                assertEquals(25f, player.fps());
                assertTrue(player.pause());
                assertTrue(player.seek(2_520L));
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && shown(gfx) == 63, TIMEOUT_MS), () -> "the seek shows its frame, not " + shown(gfx));
                assertTrue(player.nextFrame());
                assertTrue(PlayerWait.awaitCondition(() -> shown(gfx) == 64, TIMEOUT_MS), () -> "the step shows the next one, not " + shown(gfx));
                assertTrue(player.previousFrame());
                assertTrue(PlayerWait.awaitCondition(() -> shown(gfx) == 63, TIMEOUT_MS));
                player.repeat(true);
                player.seek(3_800L);
                player.resume();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 1_000L, TIMEOUT_MS), "it starts over");
                player.repeat(false);
                player.seek(3_800L);
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it ends, not " + player.status());
            } finally {
                player.release();
            }
        }
    }

    @Test
    @DisplayName("A source that cannot seek starts over for a seek and lands on it")
    void restartsWhatCannotSeek() throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine();
        final FFMediaPlayer player = new FFMediaPlayer(resolve(ToyFormat.write(media.resolve("forward.toy"), MediaType.VIDEO, 105, FRAME_MS).toUri()), 0, gfx, null);
        try {
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING), () -> "landed " + player.status() + " " + player.exception());
            player.pause();
            assertTrue(player.seek(3_000L));
            assertTrue(PlayerWait.awaitCondition(() -> player.paused() && shown(gfx) == 75, TIMEOUT_MS), () -> "the seek shows its frame, not " + shown(gfx));
            assertTrue(player.seek(400L));
            assertTrue(PlayerWait.awaitCondition(() -> player.paused() && shown(gfx) == 10, TIMEOUT_MS), () -> "it goes back too, not " + shown(gfx));
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Sound alone plays through the engine and drives the clock")
    void playsSound() throws Exception {
        final JSEngine engine = PlayerAPI.jsEngine();
        final boolean line = engine.format(SampleType.S16, 1, ToyFormat.RATE_HZ);
        if (!line) engine.release();
        assumeTrue(line, "no Java Sound line plays the sound");
        final FFMediaPlayer player = new FFMediaPlayer(resolve(ToyFormat.write(media.resolve("sound.toy"), MediaType.AUDIO, 50, FRAME_MS).toUri()), 0, null, engine);
        player.mute(true);
        try {
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && engine.pendingMs() > 0, TIMEOUT_MS), () -> "landed " + player.status() + " " + player.exception());
            assertEquals(1, player.audioTracks().size());
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it ends, not " + player.status() + " at " + player.time());
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Behind a clock too fast for its decoder the picture leaps between keyframes close to it, and back at 1x every frame shows again")
    void leapsBehindAFastClock() throws Exception {
        // A PICTURE MAY TAKE SEVERAL TIMES AS LONG ON A BUSY HOST. WHATEVER A PICTURE TAKES THERE, IT FITS THREE TIMES IN A FRAME AT 1x AND NEVER IN ONE AT 12x
        ToyFormat.reset();
        ToyFormat.decodeMs = 15L;
        final long started = System.nanoTime();
        for (int i = 0; i < 20; i++) ToyFormat.work();
        final int frameMs = (int) Math.max(FRAME_MS, (System.nanoTime() - started) / 20_000_000L * 3L);

        final HeadlessGFXEngine gfx = new HeadlessGFXEngine();
        final FFMediaPlayer player = new FFMediaPlayer(resolve(ToyFormat.write(media.resolve("long.toy"), MediaType.VIDEO, 1_001 * 3 + 1, frameMs).toUri()), 0, gfx, null);
        final Timeline clock = new Timeline(0L, 1f, false);
        try {
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING), () -> "landed " + player.status() + " " + player.exception());
            clock.run(12f);
            Thread.sleep(1_000L);
            for (int i = 0; i < 20; i++) {
                final long uploads = gfx.uploadCount();
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > uploads, TIMEOUT_MS), "the picture moves");
                // THE PICTURE SAYS ITS NUMBER MODULO 256
                final long behindMs = Math.floorMod(clock.timeMs() / frameMs - shown(gfx), 256L) * frameMs;
                // A KEYFRAME EVERY 10 FRAMES, AND WHAT THE CLOCK RUNS WHILE THE ONE SHOWN AND THE ONE BEHIND IT DECODE
                final long limitMs = Math.max(2_500L, 10L * frameMs + 12L * 2L * ToyFormat.slowestMs);
                assertTrue(behindMs < limitMs, () -> "the picture is " + behindMs + " ms of media behind the clock, over " + limitMs + " with up to " + ToyFormat.slowestMs + " ms per picture");
            }
            clock.run(1f);
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.floorMod(clock.timeMs() / frameMs - shown(gfx), 256L) <= 3L, TIMEOUT_MS), "it is back on the clock");
            final long uploads = gfx.uploadCount();
            Thread.sleep(1_000L);
            assertTrue((gfx.uploadCount() - uploads) * frameMs > 600L, "every frame shows again, not " + (gfx.uploadCount() - uploads) + " in a second");
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A clock of the host only pauses a media without a length, whose time stays its own")
    void clockOnlyPausesLiveMedia() throws Exception {
        final FFMediaPlayer player = new FFMediaPlayer(resolve(ToyFormat.write(media.resolve("live.toy"), MediaType.VIDEO, 220, FRAME_MS).toUri()), 0, new HeadlessGFXEngine(), null);
        final Timeline clock = new Timeline(50_000L, 2f, true);
        try {
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 500L, TIMEOUT_MS), () -> "landed " + player.status() + " " + player.exception());
            assertTrue(player.live());
            assertTrue(player.time() < 5_000L, () -> "its time is its own, not " + player.time());
            assertFalse(player.seek(1_000L), "nothing seeks a live media");
            assertFalse(player.speed(3f), "nor speeds it up");
            assertEquals(0, clock.orders.get(), "so the clock is not asked");
            clock.run(0f);
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
            assertTrue(player.resume(), "the clock takes the order");
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Without FFmpeg a registered video plays all the same")
    void playsWithoutFfmpeg(@TempDir final Path directory) throws Exception {
        MediaBootstrap.runProbe(RegisteredFormatProbe.class, directory, "registered-no-ffmpeg", false);
    }

    // UTILITY

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL must resolve");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        assertFalse(mrl.sources().isEmpty());
        return mrl;
    }

    // THE NUMBER OF THE PICTURE ON THE ENGINE, MODULO 256
    private static int shown(final HeadlessGFXEngine gfx) { return gfx.lastUpload().get(0) & 0xFF; }
}
