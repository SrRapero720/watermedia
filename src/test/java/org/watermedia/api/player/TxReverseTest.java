package org.watermedia.api.player;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.gif.GifMuxer;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;
import org.watermedia.test.support.ToyFormat;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies a {@link TxMediaPlayer} that plays backwards, with its frames as textures and streaming them: where it starts, ends, repeats, seeks, steps and turns. */
@DisplayName("TxMediaPlayer backwards")
public class TxReverseTest {

    private static final long MRL_TIMEOUT_MS = 10_000L;
    private static final long TIMEOUT_MS = 10_000L;
    private static final long OBSERVE_MS = 400L;
    private static final int FRAMES = 40;
    private static final int FRAME_MS = 60;
    private static final int LEVEL = 6; // HOW MUCH BRIGHTER EACH FRAME IS
    private static final long LENGTH_MS = (long) FRAMES * FRAME_MS;

    @TempDir
    static Path media;
    private static Path animation;

    // INTERNAL API

    @BeforeAll
    static void boot() throws Exception {
        MediaBootstrap.client();
        ToyFormat.register();
        animation = media.resolve("animation.gif");
        try (final GifMuxer muxer = new GifMuxer(Files.newOutputStream(animation), null)) {
            muxer.video(16, 16, 1_000f / FRAME_MS);
            for (int f = 0; f < FRAMES; f++) {
                final ByteBuffer pixels = ByteBuffer.allocate(16 * 16);
                for (int i = 0; i < pixels.capacity(); i++) pixels.put(i, (byte) (f * LEVEL));
                muxer.frame(new Frame(pixels, 16, 16, PixelFormat.GRAY, 8, Colorimetry.SRGB, (long) f * FRAME_MS, FRAME_MS));
            }
        }
    }

    @AfterEach
    void nothingOpen() {
        ToyFormat.decodeMs = 0L;
        assertEquals(0, ToyFormat.PACKETS.get(), "every packet was closed");
        assertEquals(0, ToyFormat.OPEN.get(), "every demuxer and decoder was closed");
        assertTrue(PlayerWait.awaitCondition(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().startsWith("TxPlayer-Stream")), TIMEOUT_MS), "no thread outlives its player");
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A run goes from the last frame to the first, each one in its place, and ends at 0")
    void wholeAnimation(final boolean textures) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(textures);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        try {
            assertTrue(player.speed(-1f));
            final List<Integer> shown = new ArrayList<>();
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> {
                final int number = number(player, gfx);
                if (number >= 0 && (shown.isEmpty() || shown.get(shown.size() - 1) != number)) shown.add(number);
                return player.ended();
            }, TIMEOUT_MS), () -> "at " + player.time() + " " + player.status() + " " + player.exception());
            // A HOST THAT STALLS DROPS A FRAME BACKWARDS AS IT DOES FORWARD
            assertEquals(shown.stream().sorted(Comparator.reverseOrder()).distinct().toList(), shown, "the frames only go back");
            assertEquals(FRAMES - 1, shown.get(0));
            assertEquals(0, shown.get(shown.size() - 1));
            assertTrue(shown.size() > FRAMES / 2, shown::toString);
            assertEquals(0L, player.time());
            assertEquals(textures, gfx.preloadedFrames() != null, "the engine picks the mode under test");
        } finally {
            player.release();
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("It repeats to the end, seeks, steps while paused and turns on the frame it shows")
    void controls(final boolean textures) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(textures);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        try {
            player.repeat(true);
            player.speed(-1f);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == FRAMES - 3, TIMEOUT_MS));
            assertTrue(player.seek(3L * FRAME_MS));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == 1, TIMEOUT_MS), () -> "it shows " + number(player, gfx));
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && number(player, gfx) == FRAMES - 2, TIMEOUT_MS), () -> "it goes on from the end, not " + number(player, gfx) + " " + player.status());

            assertTrue(player.pause());
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
            assertTrue(player.seek(20L * FRAME_MS + 5L));
            shows(player, gfx, 20);
            assertTrue(player.previousFrame());
            shows(player, gfx, 19);
            assertTrue(player.previousFrame());
            shows(player, gfx, 18);
            assertTrue(player.nextFrame());
            shows(player, gfx, 19);
            assertTrue(player.speed(1f));
            Thread.sleep(OBSERVE_MS);
            shows(player, gfx, 19);
            assertTrue(player.nextFrame());
            shows(player, gfx, 20);
            assertTrue(player.speed(-2f));
            Thread.sleep(OBSERVE_MS);
            shows(player, gfx, 20);

            assertTrue(player.resume());
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == 15, TIMEOUT_MS), () -> "it goes on back from 20, not " + number(player, gfx));
            assertTrue(player.speed(1f));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == 18, TIMEOUT_MS), () -> "it turns forward, not " + number(player, gfx));
            assertTrue(player.speed(-1f));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == 13, TIMEOUT_MS), () -> "it turns back, not " + number(player, gfx));
        } finally {
            player.release();
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A clock of the host runs it back, waits at both ends and wraps with repeat")
    void hostClock(final boolean textures) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(textures);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        final Timeline clock = new Timeline(2_000L, -1f, false);
        try {
            player.tolerance(200L);
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() < 1_500L && near(player, gfx, clock), TIMEOUT_MS), () -> number(player, gfx) + " at " + clock.timeMs() + " " + player.status());
            clock.move(150L);
            // ON THE WAY THROUGH 0 THE ROUNDING OF BOTH CLOCKS STILL GOES BETWEEN 0 AND 1
            assertTrue(PlayerWait.awaitCondition(() -> clock.timeMs() < 0L && player.time() == 0L && number(player, gfx) == 0, TIMEOUT_MS), () -> "it waits at 0, on " + number(player, gfx));
            for (int i = 0; i < 40; i++) {
                assertEquals(0L, player.time(), "its time stands while the clock is before it");
                Thread.sleep(OBSERVE_MS / 40L);
            }
            assertTrue(player.playing());
            clock.move(LENGTH_MS + 500L);
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == FRAMES - 1, TIMEOUT_MS), () -> "the last frame waits past the end, not " + number(player, gfx));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) < FRAMES - 4 && near(player, gfx, clock), TIMEOUT_MS), "and goes on");
            player.repeat(true);
            clock.move(120L);
            assertTrue(PlayerWait.awaitCondition(() -> player.time() > 1_500L && player.time() < LENGTH_MS - 200L, TIMEOUT_MS), () -> "it wraps, at " + player.time());
            clock.run(0f);
            for (final long at: new long[] { 1_200L, 1_270L, 1_100L }) {
                clock.move(at);
                assertTrue(PlayerWait.awaitCondition(() -> player.paused() && Math.abs(number(player, gfx) * FRAME_MS - at) <= FRAME_MS, TIMEOUT_MS), () -> "held at " + at + " it shows " + number(player, gfx));
            }
        } finally {
            player.release();
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A clock held past the end shows the last frame and one held before the start the first, wherever they come from")
    void heldOutside(final boolean textures) throws Exception {
        for (final float direction: new float[] { 1f, -1f }) {
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine(textures);
            final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
            final Timeline clock = new Timeline(1_200L, direction, false);
            try {
                player.clock(clock);
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.playing() && near(player, gfx, clock), TIMEOUT_MS));
                clock.run(0f);
                assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PAUSED));
                // FROM FAR AND FROM THE FRAME BESIDE, WHOSE FIRST INSTANT IS ONE FRAME AWAY FROM THE START
                for (final long from: new long[] { 1_200L, LENGTH_MS - FRAME_MS * 3L / 2L }) {
                    clock.move(600L);
                    shows(player, gfx, 10);
                    clock.move(from);
                    shows(player, gfx, (int) (from / FRAME_MS));
                    clock.move(LENGTH_MS + 5_000L);
                    shows(player, gfx, FRAMES - 1);
                }
                for (final long from: new long[] { 1_200L, FRAME_MS * 3L / 2L, FRAME_MS }) {
                    clock.move(600L);
                    shows(player, gfx, 10);
                    clock.move(from);
                    shows(player, gfx, (int) (from / FRAME_MS));
                    clock.move(-5_000L);
                    shows(player, gfx, 0);
                }
            } finally {
                player.release();
            }
        }
    }

    @Test
    @DisplayName("Backwards every streamed frame of a real animation is the one the decoder gives, in parts that fit in memory too")
    void exactFrames() throws Exception {
        final ImageData expected = CodecsAPI.decode(Fixtures.readAll(Fixtures.GIF_ANIMATED));
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.GIF_ANIMATED)), 0, gfx);
        try {
            player.speed(-1f);
            player.startPaused();
            int frame = expected.frames().size() - 1;
            final int last = frame;
            assertTrue(PlayerWait.awaitCondition(() -> player.paused() && same(expected, last, gfx), TIMEOUT_MS), "the last frame first");
            for (int i = 0; i < 25 && frame > 0; i++) {
                final long uploads = gfx.uploadCount();
                assertTrue(player.previousFrame());
                final int wanted = --frame;
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > uploads && same(expected, wanted, gfx), TIMEOUT_MS), () -> "frame " + wanted + " differs");
            }
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A clock of the host that stands exactly at 0 when it wraps goes on from the last frame")
    void wrapsOnZero() throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        // IN STEPS OF 100 MS, AS A GAME COUNTS TICKS
        final Timeline real = new Timeline(600L, -1f, false);
        try {
            player.repeat(true);
            player.clock(new MasterClock() {
                @Override public long timeMs() { return Math.floorDiv(real.timeMs(), 100L) * 100L; }
                @Override public float speed() { return -1f; }
                @Override public boolean seek(final long timeMs) { return false; }
                @Override public boolean pause(final boolean paused) { return false; }
                @Override public boolean speed(final float speed) { return false; }
            });
            player.start();
            for (int lap = 0; lap < 4; lap++) {
                // THE STEPS MAY SKIP THE FIRST FRAME
                assertTrue(PlayerWait.awaitCondition(() -> { final int number = number(player, gfx); return number == 0 || number == 1; }, TIMEOUT_MS));
                assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) > FRAMES * 3 / 4, 900L), () -> "it stays on " + number(player, gfx) + " at " + real.timeMs());
                real.move(400L);
            }
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("After its first frame a clock of the host that jumps inside the tolerance shows the frames there again")
    void backFromZero() throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        final Timeline clock = new Timeline(400L, -1f, false);
        try {
            player.tolerance(2_000L);
            player.clock(clock);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> clock.timeMs() < -200L && number(player, gfx) == 0, TIMEOUT_MS));
            // LET THE COOLDOWN OF A SEEK PASS
            Thread.sleep(2_500L);
            clock.move(1_500L);
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) > 10 && near(player, gfx, clock), 1_000L), () -> "it shows " + number(player, gfx) + " at " + clock.timeMs());
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Laps nobody looked at do not count when it turns or pauses")
    void unseenLaps() throws Exception {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(true));
        try {
            player.repeat(true);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 50L, TIMEOUT_MS));
            for (final float next: new float[] { -1f, 1f }) {
                final long at = player.time();
                this.skipWall(player, 3L * LENGTH_MS + 600L);
                assertTrue(player.speed(next));
                this.isAt(player, at - (long) (next * 600L));
            }
            for (final float next: new float[] { -1f, 1f }) {
                final long at = player.time();
                this.skipWall(player, 3L * LENGTH_MS + 600L);
                assertTrue(player.pause());
                assertTrue(player.speed(next));
                this.isAt(player, at - (long) (next * 600L));
                assertTrue(player.resume());
            }
        } finally {
            player.release();
        }
    }

    // AS IF ms HAD GONE BY WITHOUT ANYONE ASKING
    private void skipWall(final TxMediaPlayer player, final long ms) throws Exception {
        final Field wall = TxMediaPlayer.class.getDeclaredField("wallBase");
        wall.setAccessible(true);
        wall.setLong(player, wall.getLong(player) - ms);
    }

    private void isAt(final TxMediaPlayer player, final long timeMs) {
        final long time = player.time(), away = Math.floorMod(time - timeMs + LENGTH_MS / 2L, LENGTH_MS) - LENGTH_MS / 2L;
        assertTrue(time >= 0L && time <= LENGTH_MS && Math.abs(away) < 200L, "at " + time + " instead of " + Math.floorMod(timeMs, LENGTH_MS));
    }

    @ParameterizedTest(name = "to {0}")
    @ValueSource(floats = { 1f, -1f })
    @DisplayName("Turned while it loads, a stream starts from the end its direction starts from")
    void turnedWhileLoading(final float speed) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        try {
            player.speed(-speed);
            player.onStatus((source, previous, current) -> { if (current == Status.BUFFERING && previous == Status.LOADING) player.speed(speed); });
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && (speed > 0f ? number(player, gfx) > 0 && number(player, gfx) < 10 : number(player, gfx) > FRAMES - 10 && number(player, gfx) < FRAMES - 1), TIMEOUT_MS),
                    () -> player.status() + " on " + number(player, gfx));
            assertTrue(PlayerWait.awaitCondition(() -> speed > 0f ? number(player, gfx) > 12 : number(player, gfx) < FRAMES - 12, TIMEOUT_MS), () -> player.status() + " on " + number(player, gfx));
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A failure of the thread that decodes backwards ends in ERROR, not at the start as if it had played")
    void failsBackwards() throws Exception {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(false));
        try {
            player.speed(-4f);
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
            final Object rewind = field(player, "rewind");
            final Field failure = rewind.getClass().getDeclaredField("failure");
            failure.setAccessible(true);
            final IOException cause = new IOException("broken");
            failure.set(rewind, cause);
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED, Status.ERROR));
            assertEquals(Status.ERROR, player.status());
            assertEquals(cause, player.exception());
        } finally {
            player.release();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(longs = { Long.MAX_VALUE, Long.MAX_VALUE - 10L })
    @DisplayName("A seek past any end shows the last frame and goes back from there when nobody knows the length")
    void seekPastUnknownEnd(final long target) throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, gfx);
        try {
            player.speed(-1f);
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && number(player, gfx) < FRAMES - 3, TIMEOUT_MS));
            final Field length = TxMediaPlayer.class.getDeclaredField("knownDuration");
            length.setAccessible(true);
            length.setLong(player, 0L);
            // A POWER OF TWO, WHICH QUADRUPLED WRAPS TO 0
            final Object rewind = field(player, "rewind");
            final Field average = rewind.getClass().getDeclaredField("averageMs");
            average.setAccessible(true);
            average.setLong(rewind, 64L);
            assertTrue(player.seek(target));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == FRAMES - 1, TIMEOUT_MS), () -> "it shows " + number(player, gfx));
            assertTrue(PlayerWait.awaitCondition(() -> number(player, gfx) == FRAMES - 5, TIMEOUT_MS), () -> "it goes on back, at " + player.time());
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("The thread that decodes backwards does nothing before it is told where from")
    void waitsForItsFirstPlace() throws Exception {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(false));
        final Class<?> type = Class.forName(TxMediaPlayer.class.getName() + "$Rewind");
        final Constructor<?> create = type.getDeclaredConstructor(TxMediaPlayer.class, Demuxer.class);
        create.setAccessible(true);
        // WITHOUT A SOURCE ANY READ FAILS
        final Object rewind = create.newInstance(player, null);
        try {
            final Thread thread = (Thread) field(rewind, "thread");
            thread.start();
            assertTrue(PlayerWait.awaitCondition(() -> thread.getState() == Thread.State.WAITING || !thread.isAlive(), TIMEOUT_MS));
            assertNull(field(rewind, "failure"));
        } finally {
            final Method close = type.getDeclaredMethod("close");
            close.setAccessible(true);
            close.invoke(rewind);
            player.release();
        }
    }

    private static Object field(final Object owner, final String name) throws Exception {
        final Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    @Test
    @DisplayName("One that cannot seek opens again for each part and still plays back whole")
    void withoutSeek() throws Exception {
        final HeadlessGFXEngine gfx = new HeadlessGFXEngine(false);
        final TxMediaPlayer player = new TxMediaPlayer(resolve(ToyFormat.write(media.resolve("fixed.toy"), MediaType.IMAGE, 21, 40).toUri()), 0, gfx);
        try {
            player.speed(-1f);
            // THE FORMAT STATES NO LENGTH
            player.start();
            assertTrue(PlayerWait.awaitCondition(() -> player.time() > 400L, TIMEOUT_MS), () -> player.status() + " " + player.exception());
            assertEquals(1f, player.speed(), "there is no end to start from");
            assertEquals(WaterMedia.WARN_PLAYER_REVERSE, player.warnings().get(0).code());
            assertTrue(player.speed(-1f), "from where it is it can");
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED));
            assertEquals(0, number(player, gfx));

            // NOR DOES A CLOCK OF THE HOST TURN IT BACK BEFORE ITS END IS KNOWN
            player.clock(new Timeline(0L, -1f, false));
            assertTrue(player.start());
            assertTrue(PlayerWait.awaitCondition(() -> player.playing() && player.time() > 200L, TIMEOUT_MS), () -> "it plays forward, " + player.status() + " at " + player.time());
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("A still plays forward at 1x with a warning, and refuses to turn back")
    void still() throws Exception {
        final TxMediaPlayer player = new TxMediaPlayer(resolve(Fixtures.fileUri(Fixtures.PNG_STATIC)), 0, new HeadlessGFXEngine(false));
        try {
            player.displayTime(500L);
            assertTrue(player.speed(-1f));
            player.start();
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
            assertEquals(1f, player.speed());
            assertEquals(WaterMedia.WARN_PLAYER_REVERSE, player.warnings().get(0).code());
            assertFalse(player.speed(-1f));
            assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED));
        } finally {
            player.release();
        }
    }

    @Test
    @DisplayName("Released while it decodes backwards, nothing of it stays")
    void releaseMidway() throws Exception {
        ToyFormat.decodeMs = 10L;
        final TxMediaPlayer player = new TxMediaPlayer(resolve(animation.toUri()), 0, new HeadlessGFXEngine(false));
        player.repeat(true);
        player.speed(-4f);
        player.start();
        assertTrue(PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.PLAYING));
        Thread.sleep(OBSERVE_MS);
        player.release();
        assertEquals(Status.STOPPED, player.status());
    }

    // UTILITY

    private static MRL resolve(final URI uri) {
        final MRL mrl = PlayerAPI.mrl(uri);
        assertTrue(mrl.await(MRL_TIMEOUT_MS), "the MRL resolves");
        assertEquals(MRL.Status.LOADED, mrl.status(), () -> "the MRL failed: " + mrl.exception());
        return mrl;
    }

    // THE NUMBER OF THE FRAME ON SCREEN, OR -1 WITHOUT ONE
    private static int number(final TxMediaPlayer player, final HeadlessGFXEngine gfx) {
        player.texture();
        if (gfx.preloadedFrames() != null) return player.playing() || player.paused() || player.ended() ? gfx.activeFrame() : -1;
        final ByteBuffer plane = gfx.lastUpload();
        return plane == null ? -1 : Math.round((plane.get(plane.position()) & 0xFF) / (float) LEVEL);
    }

    private static void shows(final TxMediaPlayer player, final HeadlessGFXEngine gfx, final int number) {
        assertTrue(PlayerWait.awaitCondition(() -> player.paused() && number(player, gfx) == number, TIMEOUT_MS), () -> "it must show " + number + ", not " + number(player, gfx) + " at " + player.time() + " " + player.status());
    }

    private static boolean near(final TxMediaPlayer player, final HeadlessGFXEngine gfx, final Timeline clock) {
        return Math.abs(player.time() - clock.timeMs()) <= 60L && Math.abs(number(player, gfx) * FRAME_MS + FRAME_MS / 2 - clock.timeMs()) <= FRAME_MS * 2;
    }

    private static boolean same(final ImageData expected, final int frame, final HeadlessGFXEngine gfx) {
        final ByteBuffer plane = gfx.lastUpload();
        return plane != null && expected.frames().get(frame).pixels().equals(plane.duplicate());
    }
}
