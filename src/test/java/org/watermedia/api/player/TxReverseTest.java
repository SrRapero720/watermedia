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

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
            assertTrue(PlayerWait.awaitCondition(() -> player.time() == 0L && number(player, gfx) == 0, TIMEOUT_MS), () -> "it waits at 0, on " + number(player, gfx));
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
