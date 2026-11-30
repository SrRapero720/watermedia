package org.watermedia.api.codecs.common;

import org.watermedia.api.codecs.CodecException;
import org.watermedia.tools.ThreadTool;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Decodes the independent part of upcoming animation frames on shared codec threads while the reader composes the
 * current one. Jobs are offered in frame order and taken back in that order. A job no idle thread picked up runs on the
 * taking thread, so a busy machine decodes exactly as a single-threaded reader would.
 */
public final class Lookahead<J, R> {
    // ONE SHARED THREAD PER CORE BEYOND THE CALLER'S, LENT ONLY WHILE IDLE: A JOB NEVER QUEUES FOR ONE, SO MANY READERS AT
    // ONCE SHARE THE CORES INSTEAD OF WAITING BEHIND EACH OTHER
    private static final int THREADS = Math.max(1, ThreadTool.processors() - 1);
    private static final Semaphore IDLE = new Semaphore(THREADS);
    private static final ExecutorService POOL = Executors.newFixedThreadPool(THREADS, ThreadTool.workerFactory("Codec-Lookahead", Thread.NORM_PRIORITY - 1));
    // SCRATCH ONE READER MAY HOLD IN FRAMES DECODED AHEAD, AND THE FRAMES AHEAD PAST WHICH NO MEASURED FORMAT GAINS
    private static final long AHEAD_BYTES = 64L << 20;
    private static final int MAX_DEPTH = 4;

    private final int depth;
    private final Work<J, R> work;
    private final ArrayDeque<Task<J, R>> queue = new ArrayDeque<>();

    /** Creates a lookahead that keeps at most {@code depth} jobs ahead; 0 runs every job on the taking thread. */
    public Lookahead(final int depth, final Work<J, R> work) {
        this.depth = Math.max(0, depth);
        this.work = work;
    }

    /** Returns how many frames ahead a reader should decode when each one needs {@code frameBytes} of scratch. */
    public static int depth(final long frameBytes) {
        return (int) Math.max(0L, Math.min(Math.min(MAX_DEPTH, THREADS), AHEAD_BYTES / Math.max(1L, frameBytes)));
    }

    /** Returns whether a job waits for {@link #take()}. */
    public boolean pending() {
        return !this.queue.isEmpty();
    }

    /** Returns whether the reader should locate another frame: fewer jobs wait than the current one plus the depth. */
    public boolean wants() {
        return this.queue.size() <= this.depth;
    }

    /** Queues the job of the next frame and hands it to an idle shared thread when one is free. */
    public void offer(final J job) {
        final Task<J, R> task = new Task<>(job, this.work);
        this.queue.addLast(task);
        // THE FIRST JOB IS THE FRAME DUE NOW, WHICH THE TAKER RUNS ITSELF: ONLY THE ONES BEHIND IT GO TO THE SHARED THREADS
        if (this.depth == 0 || this.queue.size() == 1 || !IDLE.tryAcquire()) return;
        POOL.execute(() -> {
            try {
                task.run();
            } finally {
                IDLE.release();
            }
        });
    }

    /** Returns the result of the oldest job, decoding it here unless a shared thread already took it. */
    public R take() throws CodecException {
        final Task<J, R> head = this.queue.removeFirst();
        head.run();
        // WHILE A SHARED THREAD STILL DECODES THE FRAME DUE NOW, THE TAKER DECODES THE NEXT UNCLAIMED ONE INSTEAD OF IDLING
        for (final Task<J, R> next: this.queue) {
            if (head.done()) break;
            next.run();
        }
        return head.result();
    }

    /** Forgets every queued job: one already running finishes on its thread and its result is dropped. */
    public void clear() {
        for (final Task<J, R> task: this.queue) task.cancel();
        this.queue.clear();
    }

    // NESTED TYPES
    /** The independent part of one frame; it runs on any thread and touches only its own job. */
    @FunctionalInterface
    public interface Work<J, R> {
        /** Decodes the job and returns its result. */
        R apply(J job) throws CodecException;
    }

    // ONE QUEUED JOB: THE FIRST THREAD TO CLAIM IT RUNS IT, AND result() WAITS FOR THAT RUN AND REPLAYS ITS OUTCOME
    private static final class Task<J, R> {
        private final J job;
        private final Work<J, R> work;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CountDownLatch finished = new CountDownLatch(1);
        private R value;
        private Throwable failure;

        Task(final J job, final Work<J, R> work) {
            this.job = job;
            this.work = work;
        }

        void run() {
            if (!this.claimed.compareAndSet(false, true)) return;
            try {
                this.value = this.work.apply(this.job);
            } catch (final Throwable t) {
                this.failure = t;
            } finally {
                this.finished.countDown();
            }
        }

        // A CANCELLED JOB THAT NO THREAD STARTED NEVER RUNS
        void cancel() {
            if (this.claimed.compareAndSet(false, true)) this.finished.countDown();
        }

        boolean done() {
            return this.finished.getCount() == 0;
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
            if (this.failure instanceof final CodecException codec) throw codec;
            if (this.failure instanceof final RuntimeException runtime) throw runtime;
            if (this.failure instanceof final Error error) throw error;
            return this.value;
        }
    }
}
