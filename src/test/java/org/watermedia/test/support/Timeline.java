package org.watermedia.test.support;

import org.watermedia.api.player.MasterClock;

import java.util.concurrent.atomic.AtomicInteger;

/** A clock of the host that runs on the system one: a test moves it, holds it and changes its speed, and says whether it takes orders. */
public final class Timeline extends MasterClock {
    /** Orders the player gave it. */
    public final AtomicInteger orders = new AtomicInteger();
    private final boolean obedient;
    // GUARDED BY this
    private long baseMs;
    private long sinceNanos = System.nanoTime();
    private float speed;

    /** Creates a clock at a time and a speed; an obedient one takes every order of the player. */
    public Timeline(final long timeMs, final float speed, final boolean obedient) {
        this.baseMs = timeMs;
        this.speed = speed;
        this.obedient = obedient;
    }

    @Override
    public synchronized long timeMs() { return this.baseMs + (long) ((System.nanoTime() - this.sinceNanos) / 1_000_000.0 * this.speed); }

    @Override
    public synchronized float speed() { return this.speed; }

    /** Moves it to a time. */
    public synchronized void move(final long timeMs) {
        this.baseMs = timeMs;
        this.sinceNanos = System.nanoTime();
    }

    /** Runs it at a speed from where it is, 0 to hold it. */
    public synchronized void run(final float speed) {
        this.move(this.timeMs());
        this.speed = speed;
    }

    @Override
    public boolean seek(final long timeMs) {
        this.orders.incrementAndGet();
        if (this.obedient) this.move(timeMs);
        return this.obedient;
    }

    @Override
    public boolean pause(final boolean paused) {
        this.orders.incrementAndGet();
        if (this.obedient) this.run(paused ? 0f : 1f);
        return this.obedient;
    }

    @Override
    public boolean speed(final float speed) {
        this.orders.incrementAndGet();
        if (this.obedient) this.run(speed);
        return this.obedient;
    }
}
