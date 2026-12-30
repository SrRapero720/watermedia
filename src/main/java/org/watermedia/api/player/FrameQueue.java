package org.watermedia.api.player;

import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.tools.IOTool;

import java.util.ArrayDeque;

// DECODED PICTURES OR SOUND BETWEEN THE THREAD THAT DECODES THEM AND THE ONE THAT PLAYS THEM, A FEW AT MOST. IT OWNS WHAT IT HOLDS: A PICTURE OF
// FFMPEG OR OF THE GPU GOES BACK TO ITS POOL WHEN IT IS CONSUMED, SKIPPED, FLUSHED OR REFUSED
final class FrameQueue<T> {
    private final int capacity;
    private final ArrayDeque<Slot<T>> slots = new ArrayDeque<>();
    private boolean aborted; // GUARDED BY this

    FrameQueue(final int capacity) { this.capacity = capacity; }

    // WRITER SIDE
    // QUEUES A FRAME, WAITING WHILE THE QUEUE IS FULL, OR CLOSES IT AND RETURNS false ONCE THE QUEUE IS ABORTED OR THE WAIT INTERRUPTED
    boolean put(final T frame, final long ptsMs, final long durationMs, final int generation) { return this.put(frame, ptsMs, durationMs, generation, this.capacity); }

    // THE SAME WITH ANOTHER LIMIT: WHAT PLAYS BACKWARDS COMES MANY AT A TIME
    boolean put(final T frame, final long ptsMs, final long durationMs, final int generation, final int capacity) {
        synchronized (this) {
            boolean interrupted = false;
            while (this.slots.size() >= capacity && !this.aborted && !interrupted) {
                try {
                    this.wait();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interrupted = true;
                }
            }
            if (!this.aborted && !interrupted) {
                this.slots.addLast(new Slot<>(frame, ptsMs, durationMs, generation));
                return true;
            }
        }
        close(frame);
        return false;
    }

    // READER SIDE
    // THE OLDEST FRAME, WHICH STAYS IN THE QUEUE, OR null
    synchronized Slot<T> peek() { return this.slots.peekFirst(); }

    // THE ONE BEHIND IT, OR null
    synchronized Slot<T> peekNext() {
        if (this.slots.size() < 2) return null;
        final var entries = this.slots.iterator();
        entries.next();
        return entries.next();
    }

    // CONSUMES THE OLDEST FRAME, WHICH IS CLOSED
    void next() {
        final Slot<T> slot;
        synchronized (this) {
            slot = this.slots.pollFirst();
            this.notifyAll();
        }
        if (slot != null) close(slot.frame());
    }

    synchronized int remaining() { return this.slots.size(); }
    synchronized boolean empty() { return this.slots.isEmpty(); }

    // WAKES THE WRITER FOR GOOD. WHAT IS QUEUED STAYS FOR THE READER, WHICH MAY BE LOOKING AT IT, UNTIL free()
    synchronized void abort() {
        this.aborted = true;
        this.notifyAll();
    }

    // CLOSES WHAT IS LEFT, ONCE NEITHER SIDE RUNS
    void free() {
        this.abort();
        while (!this.empty()) this.next();
    }

    // UTILITY
    static void close(final Object frame) {
        if (frame instanceof final VirtualFrame virtual) IOTool.closeQuietly(virtual);
    }

    // NESTED TYPES
    // A FRAME, WHEN AND HOW LONG IT PLAYS, AND THE SEEK IT WAS DECODED AFTER: THE READER DROPS WHAT A NEWER ONE LEFT BEHIND
    record Slot<T>(T frame, long ptsMs, long durationMs, int generation) {}
}
