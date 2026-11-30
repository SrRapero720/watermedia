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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link Lookahead}: results come back in the order the jobs were offered, a failure surfaces only at its own
 * job, a depth of 0 runs everything on the taking thread, jobs ahead run on the shared threads at the offering thread's
 * priority, clear() hands queued jobs back without running them, and clear() and close() return once no job runs.
 */
@DisplayName("Lookahead")
public class LookaheadTest {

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
        @DisplayName("Cleared jobs that no thread started never run, and clear() hands them back in order")
        void clearCancels() throws CodecException {
            final AtomicInteger runs = new AtomicInteger();
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(0, job -> runs.incrementAndGet());
            for (int i = 0; i < 5; i++) lookahead.offer(i);
            assertEquals(List.of(0, 1, 2, 3, 4), lookahead.clear(), "the dropped jobs");
            assertFalse(lookahead.pending(), "the queue is empty");
            lookahead.offer(9);
            assertEquals(1, lookahead.take(), "only the job offered after clear() ran");
        }

        @Test
        @DisplayName("Each job runs at the priority of the thread that offered it")
        void offererPriority() throws Exception {
            final Set<Integer> priorities = Collections.newSetFromMap(new ConcurrentHashMap<>());
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(2, job -> {
                if (Thread.currentThread().getName().startsWith("Codec-Lookahead")) priorities.add(Thread.currentThread().getPriority());
                spin(1_000_000L);
                return job;
            });
            final Thread reader = new Thread(() -> {
                try {
                    int next = 0;
                    for (int taken = 0; taken < 30; taken++) {
                        while (lookahead.wants() && next < 30) lookahead.offer(next++);
                        lookahead.take();
                    }
                } catch (final CodecException e) {
                    throw new IllegalStateException(e);
                }
            });
            reader.setPriority(Thread.MIN_PRIORITY + 1);
            reader.start();
            reader.join();
            assertEquals(Set.of(Thread.MIN_PRIORITY + 1), priorities, "the shared threads ran the jobs at the reader's priority");
        }
    }

    @Nested
    @DisplayName("Closing")
    class Closing {

        @Test
        @DisplayName("close() from another thread returns only after every running job ended, and nothing runs after it")
        void closeWaitsForRunningJobs() throws Exception {
            for (int round = 0; round < 200; round++) {
                final AtomicInteger running = new AtomicInteger();
                final AtomicInteger late = new AtomicInteger();
                final AtomicBoolean shut = new AtomicBoolean();
                final Lookahead<Integer, Integer> lookahead = new Lookahead<>(3, job -> {
                    if (shut.get()) late.incrementAndGet();
                    running.incrementAndGet();
                    spin(300_000L);
                    running.decrementAndGet();
                    return job;
                });
                final CountDownLatch started = new CountDownLatch(1);
                final Thread reader = new Thread(() -> {
                    try {
                        int next = 0;
                        while (true) {
                            // A CLOSED LOOKAHEAD DROPS OFFERS, SO THE FILL STOPS AT THE DEPTH PLUS THE FRAME DUE NOW
                            for (int i = 0; i < 4 && lookahead.wants(); i++) lookahead.offer(next++);
                            started.countDown();
                            lookahead.take();
                        }
                    } catch (final IllegalStateException | CodecException expected) {
                        // THE CLOSE ENDS THE LOOP
                    }
                });
                reader.start();
                started.await();
                spin(round % 7 * 100_000L);
                lookahead.close();
                shut.set(true);
                assertEquals(0, running.get(), "round " + round + ": a job still ran after close() returned");
                reader.join(5_000L);
                assertFalse(reader.isAlive(), "round " + round + ": the reader loop did not end");
                assertEquals(0, late.get(), "round " + round + ": a job started after close() returned");
            }
        }

        @Test
        @DisplayName("clear() for a rewind returns only after the jobs already running ended, and the lookahead keeps working")
        void clearWaitsForRunningJobs() throws Exception {
            final AtomicInteger running = new AtomicInteger();
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(3, job -> {
                running.incrementAndGet();
                spin(2_000_000L);
                running.decrementAndGet();
                return job;
            });
            for (int round = 0; round < 50; round++) {
                for (int i = 0; i < 4 && lookahead.wants(); i++) lookahead.offer(i);
                spin(round % 5 * 300_000L);
                lookahead.clear();
                assertEquals(0, running.get(), "round " + round + ": a job still ran after clear() returned");
            }
            lookahead.offer(7);
            assertEquals(7, lookahead.take(), "a cleared lookahead serves the next pass");
        }

        @Test
        @DisplayName("After close() nothing is wanted, offers are dropped and take() fails as a state error")
        void closedRefuses() {
            final AtomicInteger runs = new AtomicInteger();
            final Lookahead<Integer, Integer> lookahead = new Lookahead<>(2, job -> runs.incrementAndGet());
            lookahead.offer(1);
            lookahead.close();
            lookahead.close();
            assertFalse(lookahead.wants(), "a closed lookahead wants no frame");
            lookahead.offer(2);
            assertFalse(lookahead.pending(), "a closed lookahead queues nothing");
            assertEquals("(wm_err:5290) Failed to take the next frame, the lookahead was closed",
                    assertThrows(IllegalStateException.class, lookahead::take).getMessage());
            assertEquals(0, runs.get(), "no job ran");
        }
    }

    // UTILITY
    // A JOB LONG ENOUGH FOR THE SHARED THREADS TO PICK UP THE ONES BEHIND IT
    private static void spin(final long nanos) {
        final long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }
}
