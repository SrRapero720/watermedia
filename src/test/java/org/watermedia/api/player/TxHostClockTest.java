package org.watermedia.api.player;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.MediaType;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;
import org.watermedia.test.support.ToyFormat;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies how a {@link TxMediaPlayer} follows a clock of the host with textures and streaming, drops what is late and plays registered images. */
@DisplayName("TxMediaPlayer on a clock of the host")
public class TxHostClockTest {

    private static final long MRL_TIMEOUT_MS = 10_000L;
    private static final long TIMEOUT_MS = 10_000L;
    private static final long OBSERVE_MS = 400L;
    private static final long NEAR_MS = 60L;
    private static final int FRAMES = 40;
    private static final int FRAME_MS = 100;
    private static final long LENGTH_MS = (long) FRAMES * FRAME_MS;

    @TempDir
    static Path media;
    private static Path animation;

    // INTERNAL API

    @BeforeAll
    static void boot() throws Exception {
        MediaBootstrap.client();
        ToyFormat.register();
        animation = ToyFormat.write(media.resolve("animation.toy"), MediaType.IMAGE, FRAMES, FRAME_MS);
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("An animation starts, jumps, pauses, wraps and waits at its ends where the clock says")
    void followsTheClock(final boolean textures) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(textures);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.GIF_ANIMATED)), 0, gfx);
        final Timeline clock = new Timeline(1_000L, 1f, false);
        try {
            if (textures) player.scale(64, 64);
            player.tolerance(150L);
            assertTrue(player.clock(clock));
            assertTrue(player.start());
            near(player, clock, 0L);
            assertEquals(textures, gfx.preloadedFrames() != null, "the engine picks the mode under test");
            final long length = player.duration();
            clock.move(length / 2);
            near(player, clock, 0L);
            clock.move(200L);
            near(player, clock, 0L);

            clock.run(0f);
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
            assertFalse(player.resume(), "the clock only reads");
            clock.run(1f);
            near(player, clock, 0L);

            // PAST THE END IT NEVER ENDS
            clock.move(length + 5_000L);
            assertTrue(PlayerWait.awaitCondition(() -> player.time() >= length - 1L, TIMEOUT_MS), () -> "it waits at its end, at " + player.time() + " of " + length);
            Thread.sleep(OBSERVE_MS);
            assertTrue(player.playing(), () -> "the clock decides, not the end: " + player.status());
            clock.move(length - 700L);
            near(player, clock, 0L);
            clock.move(-5_000L);
            assertTrue(PlayerWait.awaitCondition(() -> player.time() == 0L, TIMEOUT_MS), "before the start it waits at 0");
            for (int i = 0; i < 40; i++) {
                assertEquals(0L, player.time(), "its time stands while the clock is before it");
                Thread.sleep(OBSERVE_MS / 40L);
            }

            player.repeat(true);
            clock.move(length * 3L + 300L);
            near(player, clock, length);
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A clock that takes orders moves with a seek and with each step")
    void stepsMoveTheClock() {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.GIF_ANIMATED)), 0, new HeadlessGFXEngine(false));
        final Timeline clock = new Timeline(0L, 1f, true);
        try {
            player.clock(clock);
            player.start();
            near(player, clock, 0L);
            assertTrue(player.pause());
            assertFalse(player.pause());
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
            assertTrue(player.seek(1_000L));
            assertEquals(1_000L, clock.timeMs());
            assertTrue(PlayerWait.awaitCondition(() -> player.time() == 1_000L, TIMEOUT_MS));
            assertTrue(player.nextFrame());
            final long next = clock.timeMs();
            assertTrue(next > 1_000L, "the step moved the clock to " + next);
            assertTrue(PlayerWait.awaitCondition(() -> player.time() == next, TIMEOUT_MS));
            assertTrue(player.previousFrame());
            assertTrue(clock.timeMs() < next);
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A registered image plays from what its format states, streams on its time and leaves nothing open")
    void playsRegisteredImages() throws Exception {
        final int open = ToyFormat.OPEN.get();
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        try {
            assertTrue(player.start());
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING), () -> "landed " + player.status() + " " + player.exception());
            assertTrue(PlayerWait.awaitCondition(() -> player.time() == 500L, TIMEOUT_MS));
            assertEquals(5, gfx.lastUpload().get(gfx.lastUpload().position()), "the picture is the one of its time");
            assertTrue(player.seek(3_700L));
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it ends, at " + player.time());
            assertEquals(LENGTH_MS, player.duration(), "the length is learned at the end");
        } finally {
            player.release();
        }
        assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        assertEquals(open, ToyFormat.OPEN.get(), "everything was closed");

        final TxMediaPlayer still = new TxMediaPlayer(resolve(ToyFormat.write(media.resolve("still.toy"), MediaType.IMAGE, 1, FRAME_MS).toUri()), 0, new HeadlessGFXEngine(true));
        try {
            still.start();
            assertTrue(PlayerWait.awaitStatus(still, TIMEOUT_MS, Status.PLAYING), () -> "landed " + still.status() + " " + still.exception());
            assertFalse(still.canSeek(), "one frame is a still");
        } finally {
            still.release();
        }
        assertEquals(open, ToyFormat.OPEN.get(), "everything was closed");
    }

    @Test
    @DisplayName("A still only takes the pause from the clock: its display time runs at its own speed, ends and survives the clock leaving")
    void stillOnlyPauses() {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.PNG_STATIC)), 0, new HeadlessGFXEngine(false));
        final Timeline clock = new Timeline(100_000L, 4f, false);
        try {
            player.displayTime(1_000L);
            player.speed(-1f);
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
            final long started = System.nanoTime();
            clock.run(0f);
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
            final long held = player.time();
            assertTrue(held < 1_000L, "not the time of the clock, " + held);
            assertFalse(PlayerWait.awaitCondition(() -> player.time() != held, OBSERVE_MS), "it holds");
            clock.run(-2f);
            clock.move(-50_000L);
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED), () -> "it ends, " + player.status() + " at " + player.time());
            assertTrue(System.nanoTime() - started >= (900L + OBSERVE_MS - held) * 1_000_000L, "after its display time, not the one of the clock");

            player.displayTime(60_000L);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 300L, TIMEOUT_MS));
            player.clock(null);
            assertTrue(player.time() > 300L, () -> "it goes on when the clock leaves, at " + player.time());
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Decoding that falls behind the clock shows only the latest frame of each batch it finishes")
    void stallKeepsTheClock() throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(ToyFormat.write(media.resolve("stall.toy"), MediaType.IMAGE, 25, FRAME_MS).toUri()), 0, gfx);
        final Timeline clock = new Timeline(0L, 1f, false);
        try {
            player.repeat(true);
            player.tolerance(60_000L);
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.duration() > 0L && player.time() < 300L, TIMEOUT_MS), "the first lap tells the length");
            final AtomicInteger batches = new AtomicInteger();
            final AtomicLong first = new AtomicLong(), last = new AtomicLong();
            player.onStatus((source, previous, current) -> {
                if (current != Status.BUFFERING) return;
                final int batch = batches.incrementAndGet();
                if (batch == 1) first.set(gfx.uploadCount());
                if (batch == 6) last.set(gfx.uploadCount());
            });
            // THREE FRAMES OF 100 MS EVERY 600 MS
            ToyFormat.decodeMs = 200L;
            assertTrue(PlayerWait.awaitCondition(() -> batches.get() >= 6, TIMEOUT_MS), "it falls behind each time");
            // ONE FOR EACH, AND THE FIRST ONE OF A NEW LAP
            assertTrue(last.get() - first.get() <= 7L, () -> (last.get() - first.get()) + " frames in 5 batches, half of them late");
        } finally {
            ToyFormat.decodeMs = 0L;
            player.release();
        }
    }

    @Test
    @DisplayName("A pause while it buffers goes to PAUSED without a moment of PLAYING, and a resume right after it still plays")
    void pausedWhileBuffering() throws Exception {
        for (final boolean resumed: new boolean[] { false, true }) {
            final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(false));
            final List<Status> heard = Collections.synchronizedList(new ArrayList<>());
            final AtomicBoolean asked = new AtomicBoolean();
            try {
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 0L, TIMEOUT_MS));
                player.onStatus((source, previous, current) -> {
                    heard.add(current);
                    if (current != Status.BUFFERING || !asked.compareAndSet(false, true)) return;
                    ToyFormat.decodeMs = 0L;
                    player.pause();
                    if (resumed) player.resume();
                });
                ToyFormat.decodeMs = 250L;
                assertTrue(PlayerWait.awaitCondition(asked::get, TIMEOUT_MS), "it falls behind");
                if (resumed) {
                    final long at = player.time();
                    assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > at + 300L, TIMEOUT_MS), () -> "it plays on, " + player.status() + " at " + player.time());
                } else {
                    assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
                    assertEquals(List.of(Status.BUFFERING, Status.PAUSED), List.copyOf(heard));
                }
            } finally {
                ToyFormat.decodeMs = 0L;
                player.release();
            }
        }
    }

    @Test
    @DisplayName("A clock that runs again before the player saw the pause it took while buffering does not leave it buffering")
    void resumedByTheClock() {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(false));
        final Timeline clock = new Timeline(0L, 1f, true);
        final AtomicBoolean asked = new AtomicBoolean();
        try {
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 0L, TIMEOUT_MS));
            player.onStatus((source, previous, current) -> {
                if (current != Status.BUFFERING || !asked.compareAndSet(false, true)) return;
                ToyFormat.decodeMs = 0L;
                player.pause();
                clock.run(1f);
            });
            ToyFormat.decodeMs = 250L;
            assertTrue(PlayerWait.awaitCondition(asked::get, TIMEOUT_MS), "it falls behind");
            final long at = player.time();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > at + 300L, TIMEOUT_MS), () -> "it plays on, " + player.status() + " at " + player.time());
        } finally {
            ToyFormat.decodeMs = 0L;
            player.release();
        }
    }

    @Test
    @DisplayName("Streaming drops the frames the clock left behind instead of uploading each one")
    void dropsLateFrames() {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.GIF_ANIMATED)), 0, gfx);
        final Timeline clock = new Timeline(0L, 0.01f, false); // NEARLY STILL, SO THE FRAMES AHEAD ARE READY
        try {
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
            assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() == 1L, TIMEOUT_MS));
            final long frameMs = Math.round(1_000f / player.fps());
            assertFalse(PlayerWait.awaitCondition(() -> gfx.uploadCount() > 1L, OBSERVE_MS), "the clock hardly moves");
            clock.move(frameMs * 4L + frameMs / 2L); // INSIDE THE TOLERANCE, WITH FOUR FRAMES OVER
            assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > 1L, TIMEOUT_MS));
            assertFalse(PlayerWait.awaitCondition(() -> gfx.uploadCount() > 2L, OBSERVE_MS), () -> "only the frame of the clock is uploaded, not " + (gfx.uploadCount() - 1L));
        } finally {
            player.release();
        }
    }

    // UTILITY

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL resolves");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        return mrl;
    }

    private static void near(final MediaPlayer player, final Timeline clock, final long loopMs) {
        assertTrue(PlayerWait.awaitCondition(() -> player.playing() && Math.abs(MediaPlayer.circular(clock.timeMs() - player.time(), loopMs)) <= NEAR_MS, TIMEOUT_MS),
                () -> "the player must play on the clock, it is " + player.status() + " at " + player.time() + " of " + clock.timeMs());
    }
}
