package org.watermedia.api.codecs.common;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.ThreadTool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Decodes the independent part of upcoming animation frames on shared codec threads while the reader composes the
 * current one. Jobs are offered in frame order and taken back in that order. A frame is located ahead only while a
 * shared thread is idle to decode it, and a job no thread picked up runs on the taking thread, so a busy machine decodes
 * exactly as a single-threaded reader would.
 * <p>
 * The reader thread offers and takes. {@link #clear()} and {@link #close()} return once no job of this lookahead runs, so
 * none reads its source afterwards, and {@link #close()} may come from any thread.
 */
public final class Lookahead<J, R> {
    // A FEW SHARED THREADS, LENT ONLY WHILE IDLE: A JOB NEVER QUEUES FOR ONE, SO MANY READERS AT ONCE SHARE THEM INSTEAD OF
    // WAITING BEHIND EACH OTHER, AND THE HOST KEEPS ITS CORES. EACH JOB RUNS AT THE PRIORITY OF THE THREAD THAT OFFERED IT
    private static final int THREADS = ThreadTool.baseThreads();
    private static final int PRIORITY = Thread.NORM_PRIORITY - 1;
    private static final Semaphore IDLE = new Semaphore(THREADS);
    private static final ExecutorService POOL = Executors.newFixedThreadPool(THREADS, ThreadTool.workerFactory("Codec-Lookahead", PRIORITY));
    // MOST SCRATCH ONE READER MAY HOLD IN FRAMES DECODED AHEAD, AND THE MOST FRAMES AHEAD: MORE ADDS MEMORY FASTER THAN SPEED
    private static final long AHEAD_BYTES = 64L << 20;
    private static final int MAX_DEPTH = 4;

    private final int depth;
    private final Work<J, R> work;
    // EVERY FIELD BELOW IS GUARDED BY THIS INSTANCE
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private int running; // JOBS A THREAD IS DECODING RIGHT NOW, WHETHER QUEUED, TAKEN OR DROPPED
    private boolean closed;

    /** Creates a lookahead that keeps at most {@code depth} jobs ahead, where 0 runs every job on the taking thread. */
    public Lookahead(final int depth, final Work<J, R> work) {
        this.depth = Math.max(0, depth);
        this.work = work;
    }

    /** Returns how many frames ahead a reader should decode when each one needs {@code frameBytes} of scratch. */
    public static int depth(final long frameBytes) {
        return (int) Math.max(0L, Math.min(Math.min(MAX_DEPTH, THREADS), AHEAD_BYTES / Math.max(1L, frameBytes)));
    }

    /** Returns whether a job waits for {@link #take()}. */
    public synchronized boolean pending() {
        return !this.queue.isEmpty();
    }

    /**
     * Returns whether the reader should locate another frame: always for the frame due now, and for one more ahead while
     * the depth allows it and a shared thread is idle to decode it. A closed lookahead wants nothing.
     */
    public synchronized boolean wants() {
        if (this.closed) return false;
        return this.queue.isEmpty() || this.queue.size() <= this.depth && IDLE.availablePermits() > 0;
    }

    /** Queues the job of the next frame and hands it to an idle shared thread when one is free, or drops it once closed. */
    public void offer(final J job) {
        final Task task = new Task(job);
        synchronized (this) {
            if (this.closed) return;
            this.queue.addLast(task);
            // THE FIRST JOB IS THE FRAME DUE NOW, WHICH THE TAKER RUNS ITSELF: ONLY THE ONES BEHIND IT GO TO THE SHARED THREADS
            if (this.depth == 0 || this.queue.size() == 1) return;
        }
        if (!IDLE.tryAcquire()) return;
        final int priority = Thread.currentThread().getPriority();
        POOL.execute(() -> {
            final Thread runner = Thread.currentThread();
            runner.setPriority(priority);
            try {
                task.run();
            } finally {
                runner.setPriority(PRIORITY);
                IDLE.release();
            }
        });
    }

    /** Returns the result of the oldest job, decoding it here unless a shared thread already took it. */
    public R take() throws CodecException {
        final Task head;
        synchronized (this) {
            if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_LOOKAHEAD_CLOSED) + "Failed to take the next frame, the lookahead was closed");
            head = this.queue.removeFirst();
        }
        head.run();
        return head.result();
    }

    /** Drops every queued job for a rewind and returns them in frame order once no job runs, so their scratch is free again. */
    public List<J> clear() {
        synchronized (this) {
            final List<J> dropped = new ArrayList<>(this.queue.size());
            for (final Task task: this.queue) {
                task.cancel();
                dropped.add(task.job);
            }
            this.queue.clear();
            this.awaitIdle();
            return dropped;
        }
    }

    /** Drops every queued job and waits for the running ones, after which offers are dropped and {@link #take()} fails. */
    public void close() {
        synchronized (this) {
            this.closed = true;
            for (final Task task: this.queue) task.cancel();
            this.queue.clear();
            // A SECOND close() WAITS TOO, SO EVERY CALLER RETURNS ONLY ONCE NO JOB READS THE SOURCE
            this.awaitIdle();
        }
    }

    // A RUNNING JOB IS ONE BOUNDED FRAME DECODE, SO AN INTERRUPT WAITS IT OUT AND STAYS SET FOR THE CALLER. CALLED UNDER THE
    // MONITOR, WHICH wait() RELEASES FOR THE JOBS THAT FINISH
    private void awaitIdle() {
        boolean interrupted = false;
        while (this.running > 0) {
            try {
                this.wait();
            } catch (final InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    // NESTED TYPES
    /** The independent part of one frame, which runs on any thread and touches only its own job. */
    @FunctionalInterface
    public interface Work<J, R> {
        /** Decodes the job and returns its result. */
        R apply(J job) throws CodecException;
    }

    // ONE QUEUED JOB: THE FIRST THREAD TO CLAIM IT UNDER THE LOOKAHEAD'S MONITOR RUNS IT, AND result() WAITS FOR THAT RUN AND
    // REPLAYS ITS OUTCOME. A JOB CANCELLED, OR CLAIMED AFTER close(), NEVER RUNS
    private final class Task {
        private final J job;
        private final CountDownLatch finished = new CountDownLatch(1);
        private boolean claimed; // GUARDED BY THE LOOKAHEAD
        private boolean cancelled;
        private R value;
        private Throwable failure;

        Task(final J job) {
            this.job = job;
        }

        void run() {
            synchronized (Lookahead.this) {
                if (this.claimed) return;
                if (Lookahead.this.closed) {
                    this.cancel();
                    return;
                }
                this.claimed = true;
                Lookahead.this.running++;
            }
            try {
                this.value = Lookahead.this.work.apply(this.job);
            } catch (final Throwable t) {
                this.failure = t;
            } finally {
                this.finished.countDown();
                synchronized (Lookahead.this) {
                    if (--Lookahead.this.running == 0) Lookahead.this.notifyAll();
                }
            }
        }

        // CALLED UNDER THE LOOKAHEAD'S MONITOR
        void cancel() {
            if (this.claimed) return;
            this.claimed = true;
            this.cancelled = true;
            this.finished.countDown();
        }

        R result() throws CodecException {
            // A FRAME DECODE IS SHORT AND BOUNDED, SO AN INTERRUPT WAITS IT OUT AND STAYS SET FOR THE CALLER
            boolean interrupted = false;
            while (true) {
                try {
                    this.finished.await();
                    break;
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            // ONLY A close() RACING take() CANCELS THE FRAME DUE NOW
            if (this.cancelled) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_LOOKAHEAD_CANCELLED) + "Failed to take the next frame, the lookahead was closed while it waited");
            if (this.failure instanceof final CodecException codec) throw codec;
            if (this.failure instanceof final RuntimeException runtime) throw runtime;
            if (this.failure instanceof final Error error) throw error;
            return this.value;
        }
    }
}
