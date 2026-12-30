package org.watermedia.api.player;

/**
 * The clock every player starts with: the system clock, corrected by the sound. It belongs to one player, and what is asked
 * of it is asked of that player. Without a player its time is 0 and it stands still.
 */
public final class DefaultClock extends MasterClock {
    private volatile MediaPlayer player;

    /** Creates a clock no player uses yet. */
    public DefaultClock() {}

    // PUBLIC API
    @Override
    public long timeMs() {
        final MediaPlayer player = this.player;
        return player == null ? 0L : player.time();
    }

    @Override
    public float speed() {
        final MediaPlayer player = this.player;
        return player == null || !player.playing() ? 0f : player.speed();
    }

    @Override
    public boolean seek(final long timeMs) {
        final MediaPlayer player = this.player;
        return player != null && player.seek(timeMs);
    }

    @Override
    public boolean pause(final boolean paused) {
        final MediaPlayer player = this.player;
        return player != null && player.pause(paused);
    }

    @Override
    public boolean speed(final float speed) {
        final MediaPlayer player = this.player;
        return player != null && player.speed(speed);
    }

    // INTERNAL API
    // GIVES THE CLOCK TO A PLAYER, FALSE WHEN ANOTHER ONE HAS IT
    synchronized boolean claim(final MediaPlayer player) {
        if (this.player != null) return this.player == player;
        this.player = player;
        return true;
    }

    synchronized void free() { this.player = null; }
}
