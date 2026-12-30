package org.watermedia.api.player;

/**
 * Where a player reads its time from, set with {@link MediaPlayer#clock(MasterClock)}. With any clock but a
 * {@link DefaultClock} the host owns the time and the player follows it: a speed of 0 holds the playback, and a difference
 * past {@link MediaPlayer#tolerance()} is a seek.
 * <p>
 * The player calls it from any thread, the render one included, and holds no lock of its own meanwhile. Answer fast: what
 * takes long delays the picture. When it throws or answers no number the player goes on from the last good answer.
 */
public abstract class MasterClock {
    // PUBLIC API
    /** Returns the media time in milliseconds. */
    public abstract long timeMs();

    /** Returns how fast that time runs: 1 is normal, 0 is held and a negative one runs backwards. */
    public abstract float speed();

    /** Asks to move to timeMs, false when this clock refuses. */
    public boolean seek(final long timeMs) { return false; }

    /** Asks to hold or resume, false when this clock refuses. */
    public boolean pause(final boolean paused) { return false; }

    /** Asks for another speed, false when this clock refuses. */
    public boolean speed(final float speed) { return false; }
}
