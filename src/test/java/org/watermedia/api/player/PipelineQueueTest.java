package org.watermedia.api.player;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.PlayerWait;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies {@link PacketQueue} and {@link FrameQueue}: they close all they do not hand over, say how much they hold and wake who waits. */
@DisplayName("Queues of the pipeline")
@Timeout(20)
public class PipelineQueueTest {

    private static final long WAIT_MS = 5_000L;
    private final AtomicInteger open = new AtomicInteger(); // PACKETS AND PICTURES NOBODY CLOSED

    // UTILITY

    private Packet packet(final long timeMs, final long durationMs, final boolean key, final int bytes) {
        this.open.incrementAndGet();
        return new Packet(MediaInfo.Track.video(0, "H264", 16, 16, 25f), ByteBuffer.allocate(bytes), timeMs, durationMs, key) {
            private boolean closed;

            @Override
            public void close() {
                assertFalse(this.closed, "nobody closes a packet twice");
                this.closed = true;
                PipelineQueueTest.this.open.decrementAndGet();
            }
        };
    }

    // NESTED TYPES

    // A PICTURE OF A POOL THAT COUNTS WHAT COMES BACK
    private final class Pooled implements VirtualFrame {
        private Pooled() { PipelineQueueTest.this.open.incrementAndGet(); }

        @Override public int width() { return 16; }
        @Override public int height() { return 16; }
        @Override public PixelFormat format() { return PixelFormat.NV12; }
        @Override public int bits() { return 8; }
        @Override public Colorimetry color() { return Colorimetry.BT709; }
        @Override public long timeMs() { return 0L; }
        @Override public long durationMs() { return 40L; }
        @Override public Frame download() { throw new UnsupportedOperationException(); }
        @Override public void close() { PipelineQueueTest.this.open.decrementAndGet(); }
    }

    @Nested
    @DisplayName("Packets")
    class Packets {

        @Test
        @DisplayName("A flush, a leap to a keyframe, an abort and a late packet all close what nobody takes")
        void closesWhatNobodyTakes() {
            final PacketQueue queue = new PacketQueue();
            for (int i = 0; i < 10; i++) queue.put(packet(i * 40L, 40L, i % 5 == 0, 100), 1);
            assertTrue(queue.skip(230L), "there is a keyframe before 230 ms");
            assertEquals(5, PipelineQueueTest.this.open.get(), "what was before it is closed");
            final PacketQueue.Entry entry = queue.take();
            assertEquals(200L, entry.packet().timeMs(), "the queue goes on at the keyframe");
            entry.packet().close();
            assertFalse(queue.skip(300L), "no keyframe is left before 300 ms");
            assertEquals(4, PipelineQueueTest.this.open.get());
            queue.flush();
            assertEquals(0, PipelineQueueTest.this.open.get());
            assertTrue(queue.empty());
            assertEquals(0L, queue.byteSize());

            queue.put(packet(0L, 40L, true, 10), 2);
            queue.abort();
            assertEquals(0, PipelineQueueTest.this.open.get(), "an abort closes what waits");
            queue.put(packet(40L, 40L, false, 10), 2);
            assertEquals(0, PipelineQueueTest.this.open.get(), "a packet that comes late is closed");
            assertNull(queue.take());
        }

        @Test
        @DisplayName("It says how much media and how many bytes it holds, from the lengths or from the times of its packets")
        void measures() {
            final PacketQueue queue = new PacketQueue();
            assertEquals(0L, queue.durationMs());
            assertEquals(Frame.NO_TIME, queue.lastMs());
            queue.put(packet(1_000L, 0L, true, 100), 0);
            assertEquals(1L, queue.durationMs(), "a packet that waits is something");
            queue.put(packet(1_500L, 0L, false, 100), 0);
            assertEquals(500L, queue.durationMs(), "without lengths the times say it");
            queue.put(packet(1_540L, 60_000L, false, 100), 0);
            assertEquals(PacketQueue.PACKET_LIMIT_MS, queue.durationMs(), "a broken length does not fill it");
            assertEquals(3L * (100 + PacketQueue.ENTRY_BYTES), queue.byteSize());
            assertTrue(queue.holds(300L, 10, 1L), "enough bytes");
            assertFalse(queue.holds(1_000_000L, 3, 1L), "media counts only in more than a few packets");
            assertFalse(queue.closed());
            queue.finish(0);
            assertTrue(queue.closed());
            assertEquals(1_540L, queue.lastMs(), "the end mark is no packet");
            queue.flush();
        }

        @Test
        @DisplayName("Whoever waits for a packet gets it, or null once the queue is aborted")
        void wakesTheDecoder() throws Exception {
            final PacketQueue queue = new PacketQueue();
            final CompletableFuture<PacketQueue.Entry> first = CompletableFuture.supplyAsync(queue::take);
            queue.finish(3);
            assertEquals(3, first.get(WAIT_MS, TimeUnit.MILLISECONDS).generation());
            final CompletableFuture<PacketQueue.Entry> second = CompletableFuture.supplyAsync(queue::take);
            Thread.sleep(20L);
            queue.abort();
            assertNull(second.get(WAIT_MS, TimeUnit.MILLISECONDS));
        }
    }

    @Nested
    @DisplayName("Frames")
    class Frames {

        @Test
        @DisplayName("Every picture goes back to its pool when it is consumed, refused or left behind, and plain ones need nothing")
        void givesEveryPictureBack() throws Exception {
            final FrameQueue<IFrame> queue = new FrameQueue<>(2);
            assertTrue(queue.put(new Pooled(), 0L, 40L, 0));
            assertTrue(queue.put(Frame.of(ByteBuffer.allocate(16), 2, 2, PixelFormat.BGRA), 40L, 40L, 0));
            assertEquals(40L, queue.peekNext().ptsMs());
            queue.next();
            assertEquals(0, PipelineQueueTest.this.open.get(), "a consumed picture is closed");
            queue.next();
            queue.next();
            assertNull(queue.peek());
            assertNull(queue.peekNext());

            queue.put(new Pooled(), 0L, 40L, 0);
            queue.put(new Pooled(), 40L, 40L, 0);
            final CompletableFuture<Boolean> blocked = CompletableFuture.supplyAsync(() -> queue.put(new Pooled(), 80L, 40L, 0));
            assertTrue(PlayerWait.awaitCondition(() -> PipelineQueueTest.this.open.get() == 3, WAIT_MS));
            assertFalse(blocked.isDone(), "a full queue makes its writer wait");
            queue.abort();
            assertFalse(blocked.get(WAIT_MS, TimeUnit.MILLISECONDS), "an abort refuses it");
            assertEquals(2, PipelineQueueTest.this.open.get(), "a refused picture is closed");
            queue.free();
            assertEquals(0, PipelineQueueTest.this.open.get(), "nothing is left behind");
        }
    }
}
