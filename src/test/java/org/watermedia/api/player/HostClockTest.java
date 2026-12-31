package org.watermedia.api.player;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies which clock a {@link MediaPlayer} takes, who owns a {@link DefaultClock} and that a clock and a session exclude each other. */
@DisplayName("Clock of a player")
public class HostClockTest {

    private static final long TIMEOUT_MS = 5_000L;

    // INTERNAL API

    @BeforeAll
    static void boot() { MediaBootstrap.client(); }

    @Test
    @DisplayName("Every player starts on a DefaultClock of its own, which answers for the player and passes to no other")
    void defaultClockBelongsToOnePlayer() {
        final TxMediaPlayer first = open();
        final TxMediaPlayer second = open();
        try {
            final MasterClock own = first.clock();
            assertTrue(own instanceof DefaultClock);
            assertNotSame(own, second.clock());
            assertFalse(second.clock(own), "another player uses it");
            assertFalse(first.clock(own), "it already is that one");
            assertFalse(first.clock(null), "it already is on its own");

            final DefaultClock fresh = new DefaultClock();
            assertFalse(fresh.seek(1_000L), "nobody uses it yet");
            assertEquals(0f, fresh.speed());
            assertTrue(first.clock(fresh));
            assertSame(fresh, first.clock());
            assertTrue(second.clock(own), "the clock the first one left is free");

            // IT ANSWERS FOR ITS PLAYER
            first.start();
            assertTrue(PlayerWait.awaitCondition(first::playing, TIMEOUT_MS));
            assertEquals(1f, fresh.speed());
            assertTrue(fresh.pause(true));
            assertTrue(PlayerWait.awaitCondition(first::paused, TIMEOUT_MS));
            assertEquals(0f, fresh.speed(), "a paused player holds it");
            assertTrue(PlayerWait.awaitCondition(() -> fresh.timeMs() == first.time(), TIMEOUT_MS));
            first.release();
            assertFalse(first.clock(new DefaultClock()), "a released player takes none");
            assertTrue(second.clock(fresh), "the release left it free");
        } finally {
            first.release();
            second.release();
        }
    }

    @Test
    @DisplayName("A player on a clock of the host refuses a session, and one that follows a session refuses the clock")
    void clockAndSessionExcludeEachOther() {
        final ServerMediaPlayer session = PlayerAPI.serverPlayer();
        final TxMediaPlayer player = open();
        final Timeline clock = new Timeline(0L, 1f, true);
        try {
            assertTrue(player.clock(clock));
            assertFalse(player.clock(clock), "it already is that one");
            assertThrows(IllegalStateException.class, () -> player.sync(session.snapshot()));
            assertFalse(player.following());
            assertTrue(player.clock(null));
            player.sync(session.snapshot());
            assertFalse(player.clock(clock));
            assertFalse(player.clock(null));
            assertTrue(player.clock() instanceof DefaultClock);
            assertFalse(session.clock(clock), "a session is a clock itself");
        } finally {
            player.release();
            session.release();
        }
    }

    @Test
    @DisplayName("SimpleClock needs both suppliers and takes no order")
    void simpleClock() {
        assertThrows(IllegalArgumentException.class, () -> new SimpleClock(null, () -> 1f));
        assertThrows(IllegalArgumentException.class, () -> new SimpleClock(() -> 0L, null));
        final SimpleClock clock = new SimpleClock(() -> 42L, () -> 0.5f);
        assertEquals(42L, clock.timeMs());
        assertEquals(0.5f, clock.speed());
        assertFalse(clock.seek(1L) || clock.pause(true) || clock.speed(2f));
    }

    // UTILITY

    private static TxMediaPlayer open() {
        final MRL mrl = PlayerAPI.mrl(Fixtures.fileUri(Fixtures.GIF_ANIMATED));
        assertTrue(mrl.await(60_000L), "the MRL resolves");
        final TxMediaPlayer player = new TxMediaPlayer(mrl, 0, new HeadlessGFXEngine(false));
        player.repeat(true);
        return player;
    }

    @Test
    @DisplayName("A speed is asked of the clock as it runs now, not as it last answered")
    void speedAsksTheClockAsItIs() {
        final TxMediaPlayer player = open();
        try {
            final Timeline clock = new Timeline(0L, 1f, true);
            player.clock(clock);
            // NOTHING READS THE CLOCK BETWEEN THESE CALLS: THE PLAYER DOES NOT RUN
            assertTrue(player.speed(2f));
            assertEquals(2f, clock.speed());
            assertEquals(2f, player.speed());
            assertTrue(player.speed(1f));
            assertEquals(1f, clock.speed(), "back at the speed it had when it was last read");
            assertEquals(2, clock.orders.get());
            assertTrue(player.speed(1f));
            assertEquals(2, clock.orders.get(), "what changes nothing is not asked");

            player.clock(new SimpleClock(() -> 0L, () -> 2f));
            assertFalse(player.speed(1f), "it runs at 2x and takes no orders");
            assertEquals(2f, player.speed());
            assertTrue(player.speed(2f));
        } finally {
            player.release();
        }
    }
}
