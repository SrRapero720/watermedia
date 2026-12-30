package org.watermedia.api.codecs.ffmpeg;

import org.bytedeco.javacpp.Pointer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.codecs.AudioCodec;
import org.watermedia.api.codecs.Container;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.VideoCodec;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.natives.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int;
import org.watermedia.natives.ffmpeg.avformat.Seek_Pointer_long_int;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVDictionaryEntry;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.Origin;
import org.watermedia.test.support.PlayerWait;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_free;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_get;

/**
 * Verifies {@link FFSource} and {@link FFAbort}: a file, a direct or heap buffer and a stream give the same packets, a stream
 * that fails hands its own exception over as the cause, whatever fails to open closes its stream and leaves no Java reader
 * behind, an abort cuts a blocked open or read short from any thread, a playlist in memory reaches nothing else and addresses open
 * with the transport policy of the players.
 */
@DisplayName("FFSource")
public class FFSourceTest {
    private static final long OPEN_TIMEOUT_MS = 15_000L;
    private static final long ABORT_MS = 5_000L; // HALF THE 10 s I/O TIMEOUT AN OPEN THE ABORT MISSED WAITS FOR

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    @AfterEach
    void nothingLeft() throws Exception { if (MediaBootstrap.ffmpegAvailable()) assertEquals(0, readers().size(), "every Java reader must be gone"); }

    // UTILITY
    @SuppressWarnings("unchecked")
    private static Map<Long, ?> readers() throws Exception {
        final Field field = FFSource.class.getDeclaredField("INPUTS");
        field.setAccessible(true);
        return (Map<Long, ?>) field.get(null);
    }

    // EVERY PACKET OF THE MAIN TRACKS AS TEXT
    private static List<String> packets(final FFSource source) throws IOException {
        final List<String> packets = new ArrayList<>();
        try (final FFDemuxer demuxer = new FFDemuxer(source)) {
            for (Packet packet; (packet = demuxer.packet()) != null; packet.close())
                packets.add(packet.track().index() + " " + packet.timeMs() + " " + packet.decodeMs() + " " + packet.durationMs() + " " + packet.key() + " " + packet.data().hashCode());
        }
        return packets;
    }

    private static Thread run(final ThrowingRunnable task, final AtomicReference<Throwable> failure) {
        final Thread thread = new Thread(() -> {
            try { task.run(); }
            catch (final Throwable e) { failure.set(e); }
        }, "FFSourceTest");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void assertEndsSoon(final Thread thread) throws InterruptedException {
        final long started = System.nanoTime();
        thread.join(ABORT_MS);
        assertFalse(thread.isAlive(), "the abort must end the call, it still runs after " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Kinds of source")
    class Kinds {
        @Test
        @DisplayName("A file, a direct buffer, a heap buffer in the middle of another and a stream give the same packets, and the buffer keeps its position")
        void samePackets(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("clip.webm");
            Fixtures.clip(file, Container.WEBM, VideoCodec.VP9, AudioCodec.OPUS, 160, 120, 30, 2);
            final byte[] bytes = Files.readAllBytes(file);
            final List<String> expected = packets(FFSource.open(file, null));
            assertTrue(expected.size() > 100, "both tracks must be read, packets: " + expected.size());

            final ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length).put(bytes).flip();
            assertEquals(expected, packets(FFSource.open(direct, null)), "a direct buffer");
            assertEquals(0, direct.position(), "the position of the buffer stays");
            final ByteBuffer heap = ByteBuffer.allocate(bytes.length + 32).position(17).put(bytes).position(17).limit(17 + bytes.length);
            assertEquals(expected, packets(FFSource.open(heap.asReadOnlyBuffer(), null)), "a heap buffer from its position");
            final Watched stream = new Watched(new ByteArrayInputStream(bytes));
            assertEquals(expected, packets(FFSource.open(stream, null)), "a stream");
            assertTrue(stream.closed, "the stream closes with its source");
        }

        @Test
        @DisplayName("A stream that gives a few bytes at a time, or none, reads the same")
        void shortReads(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("clip.webm");
            Fixtures.clip(file, Container.WEBM, VideoCodec.VP9, null, 64, 64, 30, 1);
            final byte[] bytes = Files.readAllBytes(file);
            final InputStream slow = new FilterInputStream(new ByteArrayInputStream(bytes)) {
                private int calls;
                @Override public int read(final byte[] into, final int offset, final int length) throws IOException {
                    return this.calls++ % 3 == 0 ? 0 : super.read(into, offset, Math.min(length, 7));
                }
            };
            assertEquals(packets(FFSource.open(file, null)), packets(FFSource.open(slow, null)));
        }

        @Test
        @DisplayName("A format forced on its own bytes opens, one FFmpeg does not read is refused and another one fails")
        void forced() throws Exception {
            assertFalse(packets(FFSource.open(Fixtures.MP4_H264, Muldex.MP4)).isEmpty(), "an MP4 as MP4");
            assertThrows(UnsupportedFormatException.class, () -> FFSource.open(Fixtures.MP4_H264, new Muldex("NOTHING")));
            assertThrows(IOException.class, () -> FFSource.open(Fixtures.MP4_H264, Muldex.OGG));
        }

        @Test
        @DisplayName("An MP4 with its index at the end fails from a stream saying what to use, and reads from a buffer")
        void indexAtTheEnd(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("late.mp4");
            Fixtures.rotated(Fixtures.MP4_H264, file, 0);
            final byte[] bytes = Files.readAllBytes(file);
            assertFalse(packets(FFSource.open(ByteBuffer.wrap(bytes), null)).isEmpty(), "a buffer goes back");
            final IOException refused = assertThrows(IOException.class, () -> packets(FFSource.open(new ByteArrayInputStream(bytes), null)));
            assertTrue(refused.getMessage().contains("ByteBuffer or a Path"), refused.getMessage());
        }

        @Test
        @DisplayName("A playlist in memory opens neither files nor addresses")
        void playlistInMemory(@TempDir final Path directory) throws Exception {
            final Path segment = Fixtures.transportSegments(directory, 64, 64, 25, 1, 1, 8).get(0);
            final String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\n" + segment.toUri() + "\n#EXT-X-ENDLIST\n";
            assertThrows(IOException.class, () -> packets(FFSource.open(ByteBuffer.wrap(playlist.getBytes(StandardCharsets.UTF_8)), null)));
        }
    }

    @Nested
    @DisplayName("Failures")
    class Failures {
        @Test
        @DisplayName("A stream that breaks in the middle gives what it had and then its own exception as the cause")
        void brokenStream(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("clip.webm");
            Files.write(file, Fixtures.webm(320, 240, 300, 30));
            final byte[] bytes = Files.readAllBytes(file);
            for (final Throwable failure: new Throwable[] { new IOException("pulled out"), new IllegalStateException("bug"), new StackOverflowError("deep") }) {
                final Watched stream = new Watched(new ByteArrayInputStream(bytes, 0, bytes.length / 2)) {
                    @Override public int read(final byte[] into, final int offset, final int length) throws IOException {
                        final int read = super.read(into, offset, length);
                        if (read >= 0) return read;
                        if (failure instanceof final IOException io) throw io;
                        if (failure instanceof final Error error) throw error;
                        throw (RuntimeException) failure;
                    }
                };
                int count = 0;
                try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(stream, null))) {
                    IOException thrown = null;
                    while (thrown == null) {
                        try (final Packet packet = demuxer.packet()) {
                            assertNotNull(packet, "a broken stream must not pass for the end");
                            count++;
                        } catch (final IOException e) {
                            thrown = e;
                        }
                    }
                    assertSame(failure, thrown.getCause(), "the cause is what the stream threw");
                    assertSame(failure, assertThrows(IOException.class, demuxer::packet).getCause(), "and it stays broken");
                }
                assertTrue(count > 0, "what came before the break is read");
                assertTrue(stream.closed, "the stream closes");
            }
        }

        @Test
        @DisplayName("What cannot open closes its stream, keeps the cause and leaves nothing behind")
        void failedOpen() {
            final byte[] garbage = new byte[100_000];
            Arrays.fill(garbage, (byte) 'z');
            for (int i = 0; i < 20; i++) {
                assertThrows(IOException.class, () -> FFSource.open(ByteBuffer.wrap(garbage), null));
                final Watched stream = new Watched(new ByteArrayInputStream(garbage));
                assertThrows(IOException.class, () -> FFSource.open(stream, null));
                assertTrue(stream.closed, "a refused stream closes");
            }
            final IOException failure = new IOException("no route");
            final Watched broken = new Watched(new ByteArrayInputStream(new byte[0])) {
                @Override public int read(final byte[] into, final int offset, final int length) throws IOException { throw failure; }
            };
            assertSame(failure, assertThrows(IOException.class, () -> FFSource.open(broken, null)).getCause());
            assertTrue(broken.closed, "a broken stream closes");
            assertThrows(IOException.class, () -> FFSource.open(Path.of("missing.mp4"), null), "a missing file");
            assertThrows(IOException.class, () -> FFSource.open(ByteBuffer.allocate(0), null), "an empty buffer");
        }

        @Test
        @DisplayName("Sources open and close by the hundred without keeping native memory")
        void leaksNothing() throws Exception {
            final byte[] bytes = Fixtures.webm(64, 64, 10, 30);
            for (int i = 0; i < 50; i++) packets(FFSource.open(ByteBuffer.wrap(bytes), null));
            final long before = Pointer.physicalBytes();
            for (int i = 0; i < 400; i++) packets(FFSource.open(ByteBuffer.wrap(bytes), null));
            final long grown = Pointer.physicalBytes() - before;
            // EACH KEPT READER ALONE WOULD LEAVE 64 KiB, 25 MiB IN ALL, AND ITS CONTEXT MORE
            assertTrue(grown < 20L << 20, "400 sources grew the process by " + (grown >> 10) + " KiB");
        }

        @Test
        @DisplayName("Nothing the native callbacks run into ever crosses the C of FFmpeg")
        void callbacks() throws Exception {
            final Class<?> input = Class.forName(FFSource.class.getName() + "$Input");
            final Field read = input.getDeclaredField("READ"), seek = input.getDeclaredField("SEEK");
            read.setAccessible(true);
            seek.setAccessible(true);
            assertTrue(((Read_packet_Pointer_BytePointer_int) read.get(null)).call(null, null, 10) < 0, "a read without its source");
            assertTrue(((Seek_Pointer_long_int) seek.get(null)).call(null, 0L, 0) < 0L, "a seek without its source");
            assertEquals(1, FFAbort.INTERRUPT.call(null), "a poll without its flag cuts the call");
        }

        @Test
        @DisplayName("A stream cannot open again, a buffer can, and a closed source cannot")
        void reopen() throws Exception {
            final byte[] bytes = Fixtures.webm(64, 64, 10, 30);
            try (final FFSource stream = FFSource.open(new ByteArrayInputStream(bytes), null)) { assertThrows(IOException.class, stream::reopen); }
            final FFSource buffer = FFSource.open(ByteBuffer.wrap(bytes), null);
            buffer.reopen();
            assertEquals(1, buffer.context().nb_streams(), "the same streams");
            assertEquals(1, readers().size(), "the reader before is gone");
            buffer.close();
            buffer.close();
            assertThrows(IllegalStateException.class, buffer::reopen);
            assertThrows(IOException.class, buffer::context);
        }
    }

    @Nested
    @DisplayName("Abort")
    class Aborts {
        @Test
        @DisplayName("An abort cuts every open blocked on a held origin short, with more alive than JavaCPP binds callbacks for")
        void blockedOpens() throws Exception {
            try (final Origin origin = Origin.of(Fixtures.readAll(Fixtures.MP4_H264), "video/mp4")) {
                origin.hold();
                final List<FFAbort> aborts = new ArrayList<>();
                final List<Thread> threads = new ArrayList<>();
                final List<AtomicReference<Throwable>> failures = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    final FFAbort abort = new FFAbort();
                    aborts.add(abort);
                    failures.add(new AtomicReference<>());
                    threads.add(run(() -> FFSource.open(origin.uri(".mp4"), new HttpHeaders(), abort), failures.get(i)));
                }
                assertTrue(PlayerWait.awaitCondition(() -> origin.requests() >= 12, OPEN_TIMEOUT_MS), "every open must reach the held origin");
                aborts.forEach(FFAbort::abort);
                for (final Thread thread: threads) assertEndsSoon(thread);
                for (final AtomicReference<Throwable> failure: failures) assertTrue(failure.get() instanceof IOException, "an aborted open fails: " + failure.get());
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("An abort wakes an open blocked inside read() of a stream, whether closing or only an interrupt wakes it")
        @ValueSource(booleans = { true, false })
        void blockedStream(final boolean wakesOnClose) throws Exception {
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch gate = new CountDownLatch(1);
            final InputStream stream = new InputStream() {
                @Override public int read() throws IOException {
                    entered.countDown();
                    while (true) try {
                        gate.await();
                        throw new IOException("closed");
                    } catch (final InterruptedException e) {
                        if (!wakesOnClose) throw new IOException("interrupted", e);
                    }
                }
                @Override public int read(final byte[] into, final int offset, final int length) throws IOException { return this.read(); }
                @Override public void close() { if (wakesOnClose) gate.countDown(); }
            };
            final FFAbort abort = new FFAbort();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<Boolean> interrupted = new AtomicReference<>();
            final Thread thread = run(() -> {
                try { FFSource.open(stream, null, abort); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            }, failure);
            assertTrue(entered.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the open must read the stream");
            abort.abort();
            assertEndsSoon(thread);
            assertTrue(failure.get() instanceof IOException, "an aborted open fails: " + failure.get());
            assertEquals(false, interrupted.get(), "the interrupt of the abort never leaks to its caller");
        }

        @Test
        @DisplayName("An abort that came first refuses the open and closes the stream, and one for a waiting thread interrupts it")
        void before() throws Exception {
            final FFAbort abort = new FFAbort();
            abort.abort();
            final Watched stream = new Watched(new ByteArrayInputStream(new byte[10]));
            assertThrows(IOException.class, () -> FFSource.open(stream, null, abort));
            assertTrue(stream.closed, "the stream closes");
            assertThrows(IOException.class, () -> FFSource.open(Fixtures.MP4_H264, null, abort));

            final FFAbort waiting = new FFAbort();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread thread = run(() -> new CountDownLatch(1).await(), failure);
            waiting.waiter(thread);
            waiting.abort();
            assertEndsSoon(thread);
            assertTrue(failure.get() instanceof InterruptedException, "the wait was cut: " + failure.get());
        }

        @Test
        @DisplayName("Closing the demuxer from another thread ends a read blocked on the network, which throws instead of passing for the end")
        void closedDuringARead() throws Exception {
            final byte[] webm = Fixtures.webm(96, 64, 180, 30);
            try (final Origin origin = Origin.endless(Arrays.copyOf(webm, webm.length / 2), "video/webm")) {
                final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri(".webm"), new HttpHeaders(), null));
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final Thread thread = run(() -> { while (true) demuxer.packet().close(); }, failure);
                assertTrue(PlayerWait.awaitCondition(() -> Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("av_read_frame")), OPEN_TIMEOUT_MS), "it must read");
                Thread.sleep(200L);
                final long before = System.nanoTime();
                demuxer.close();
                final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
                assertTrue(elapsedMs < ABORT_MS, "the close took " + elapsedMs + " ms");
                assertEndsSoon(thread);
                assertTrue(failure.get() instanceof IOException, "the cut read throws: " + failure.get());
                assertThrows(IllegalStateException.class, demuxer::packet, "a closed demuxer reads no more");
            }
        }

        @Test
        @DisplayName("A cut ends one blocked read and the seek after it reads on")
        void cutAndSeek() throws Exception {
            final byte[] webm = Fixtures.webm(96, 64, 180, 30);
            try (final Origin origin = Origin.endless(Arrays.copyOf(webm, webm.length / 2), "video/webm");
                 final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri(".webm"), new HttpHeaders(), null))) {
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final Thread thread = run(() -> { while (true) demuxer.packet().close(); }, failure);
                assertTrue(PlayerWait.awaitCondition(() -> origin.requests() > 0 && Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("av_read_frame")), OPEN_TIMEOUT_MS), "it must read");
                Thread.sleep(200L);
                demuxer.cut();
                assertEndsSoon(thread);
                assertTrue(failure.get() instanceof IOException, "the cut read throws: " + failure.get());
                assertTrue(demuxer.seek(0), "the seek opens the source again");
                try (final Packet packet = demuxer.packet()) { assertEquals(0L, packet.timeMs(), "and reads from there"); }
            }
        }
    }

    @Nested
    @DisplayName("Transport policy")
    class Policy {
        private String option(final String uri, final HttpHeaders headers, final String name) {
            final AVDictionary options = new AVDictionary();
            try {
                FFSource.options(options, URI.create(uri), headers);
                final AVDictionaryEntry entry = av_dict_get(options, name, null, 0);
                return entry == null ? null : entry.value().getString();
            } finally {
                av_dict_free(options);
            }
        }

        @Test
        @DisplayName("Connections time out, segments resume, only YouTube's CDN gets bounded requests, RTMP never listens and headers go only when there are any")
        void options() {
            final HttpHeaders none = new HttpHeaders();
            assertEquals("10000000", this.option("https://example.org/a.m3u8", none, "timeout"));
            assertEquals("10000000", this.option("https://example.org/a.m3u8", none, "rw_timeout"));
            assertTrue(this.option("https://example.org/a.m3u8", none, "protocol_opts").endsWith(":reconnect=1:reconnect_discard=1:reconnect_delay_max=5"));
            assertEquals("10485760", this.option("https://rr3---sn-abc.googlevideo.com/videoplayback", none, "request_size"));
            assertNull(this.option("https://notgooglevideo.com/videoplayback", none, "request_size"));
            assertNull(this.option("rtmp://example.org/live", none, "timeout"));
            assertNull(this.option("https://example.org/a.mp4", none, "headers"));
            assertEquals("Referer: https://example.org/\r\n", this.option("https://example.org/a.mp4", new HttpHeaders().set("Referer", "https://example.org/"), "headers"));
        }
    }

    private interface ThrowingRunnable { void run() throws Exception; }

    // A STREAM THAT REMEMBERS IT WAS CLOSED
    private static class Watched extends FilterInputStream {
        protected volatile boolean closed;

        private Watched(final InputStream source) { super(source); }

        @Override
        public void close() throws IOException {
            this.closed = true;
            super.close();
        }
    }
}
