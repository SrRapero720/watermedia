package org.watermedia.api.codecs.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.UnsupportedFormatException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link Lookahead}: results come back in the order the jobs were offered, a failure surfaces only at its own
 * job, a depth of 0 runs everything on the taking thread, jobs ahead run on the shared threads, and clear() keeps queued
 * jobs from ever running.
 */
@DisplayName("Lookahead")
public class LookaheadTest {

    // A JOB LONG ENOUGH FOR THE SHARED THREADS TO PICK UP THE ONES BEHIND IT
    private static void spin(final long nanos) {
        final long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }

    @Nested
    @DisplayName("Order and failures")
    class Order {

        @Test
        @DisplayName("Results come back in the order the jobs were offered, whichever thread ran them")
        void inOrder() throws CodecException {
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(3, job -> {
                spin(200_000L * (5 - job % 5));
                return job * 10;
            });
            int next = 0;
            final List<Integer> results = new ArrayList<>();
            for (int taken = 0; taken < 40; taken++) {
                while (lookahead.wants() && next < 40) lookahead.offer(next++);
                results.add(lookahead.take());
            }
            for (int i = 0; i < 40; i++) assertEquals(i * 10, results.get(i), "result " + i);
            assertFalse(lookahead.pending(), "every job was taken");
        }

        @Test
        @DisplayName("A failing job throws at its own take, after the results before it")
        void failureInPlace() throws CodecException {
            final UnsupportedFormatException broken = new UnsupportedFormatException("broken frame");
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(2, job -> {
                if (job == 2) throw broken;
                return job;
            });
            for (int i = 0; i < 3; i++) lookahead.offer(i);
            assertEquals(0, lookahead.take());
            assertEquals(1, lookahead.take());
            assertSame(broken, assertThrows(CodecException.class, lookahead::take), "the job's own exception surfaces");
        }
    }

    @Nested
    @DisplayName("Threads")
    class Threads {

        @Test
        @DisplayName("A depth of 0 runs every job on the taking thread")
        void depthZeroInline() throws CodecException {
            final Thread caller = Thread.currentThread();
            final Lookahead<Integer, Thread> lookahead = new Lookahead<>(0, job -> Thread.currentThread());
            for (int i = 0; i < 8; i++) {
                assertTrue(lookahead.wants(), "a depth of 0 still wants the frame due now");
                lookahead.offer(i);
                assertFalse(lookahead.wants(), "a depth of 0 wants nothing ahead");
                assertSame(caller, lookahead.take(), "job " + i + " ran on another thread");
            }
        }

        @Test
        @DisplayName("Jobs ahead of the frame due now run on the shared threads")
        void aheadOnSharedThreads() throws CodecException {
            final Set<String> threads = Collections.newSetFromMap(new ConcurrentHashMap<>());
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(2, job -> {
                threads.add(Thread.currentThread().getName());
                spin(2_000_000L);
                return job;
            });
            int next = 0;
            for (int taken = 0; taken < 30; taken++) {
                while (lookahead.wants() && next < 30) lookahead.offer(next++);
                lookahead.take();
            }
            assertTrue(threads.stream().anyMatch(name -> name.startsWith("Codec-Lookahead")), () -> "no job ran on a shared thread: " + threads);
        }

        @Test
        @DisplayName("Cleared jobs that no thread started never run")
        void clearCancels() throws CodecException {
            final AtomicInteger runs = new AtomicInteger();
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(0, job -> runs.incrementAndGet());
            for (int i = 0; i < 5; i++) lookahead.offer(i);
            lookahead.clear();
            assertFalse(lookahead.pending(), "the queue is empty");
            lookahead.offer(9);
            assertEquals(1, lookahead.take(), "only the job offered after clear() ran");
        }
    }
}
