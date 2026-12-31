package org.watermedia.api.player;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.Origin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link NetworkCache} against a loopback origin: index hits for bytes and files, the on-disk key and its split by
 * request headers, the refusal of unbounded (chunked or ICY) and truncated transfers, an abandoned uncached read, and the first bytes of any server.
 */
@DisplayName("NetworkCache")
public class NetworkCacheTest {

    private static final String ACCEPT_IMAGE = "image/*,*/*";
    private static final String ACCEPT_VIDEO = "video/*,*/*";
    private static final int READ_LIMIT_BYTES = 1_024;
    private static final long TIMEOUT_MS = 5_000L;
    private static final long LEAVE_MS = 1_000L; // GIVING UP IS IMMEDIATE, WHILE THE TRICKLE WOULD NEED HOURS TO REACH ITS LIMIT

    // INTERNAL API

    // THE STORE IS PROCESS-WIDE: LATER CLASSES OF THIS JVM MUST NOT WRITE INTO A TEMP DIRECTORY JUNIT ALREADY DELETED.
    // BEFORE WaterMedia LOADS THERE IS NOTHING TO RESTORE; ITS PLAYER MODULE OPENS THE PRODUCTION STORE ITSELF
    @AfterAll
    static void restoreStore() throws IOException {
        if (WaterMedia.loaded()) NetworkCache.start(WaterMedia.tmp().resolve("cache"));
    }

    // NESTED TYPES

    @Nested
    @DisplayName("Cached reads")
    class Reads {

        @Test
        @DisplayName("Caches HTTP bytes and serves the second read from the index")
        void secondReadHitsTheIndex(@TempDir final Path cache) throws Exception {
            final byte[] body = new byte[] { 1, 2, 3, 4, 5 };
            final AtomicInteger hits = new AtomicInteger();
            try (final LocalHttp server = LocalHttp.start("/image.png", exchange -> {
                hits.incrementAndGet();
                exchange.getResponseHeaders().set("Expires", LocalHttp.expiresIn(3_600));
                LocalHttp.respond(exchange, "image/png", body, 0);
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/image.png");

                final NetworkCache.CachedBytes first = NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);
                final NetworkCache.CachedBytes second = NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);

                assertFalse(first.cached(), "the first read comes from the origin");
                assertTrue(second.cached(), "the second read comes from the index");
                assertArrayEquals(body, first.bytes());
                assertArrayEquals(body, second.bytes());
                assertEquals("image/png", second.contentType());
                assertEquals(1, hits.get(), "only the first read reaches the origin");
                assertTrue(Files.isRegularFile(cache.resolve("index.dat")), "the index is written to disk");
            }
        }

        @Test
        @DisplayName("Caches an HTTP response as a file that the second read reuses")
        void cachesResponseAsReusableFile(@TempDir final Path cache) throws Exception {
            final byte[] body = new byte[] { 10, 20, 30, 40 };
            final AtomicInteger hits = new AtomicInteger();
            try (final LocalHttp server = LocalHttp.start("/clip.mp4", exchange -> {
                hits.incrementAndGet();
                LocalHttp.respond(exchange, "video/mp4", body, 3_600);
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/clip.mp4");

                final NetworkCache.CachedFile first = NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true);
                final NetworkCache.CachedFile second = NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true);

                assertNotNull(first, "the first read stores a file");
                assertNotNull(second, "the second read finds the file");
                assertFalse(first.cached(), "the first read comes from the origin");
                assertTrue(second.cached(), "the second read comes from the index");
                assertEquals(first.path(), second.path());
                assertEquals("video/mp4", second.contentType());
                assertArrayEquals(body, Files.readAllBytes(second.path()));
                assertEquals(1, hits.get(), "only the first read reaches the origin");
            }
        }
    }

    @Nested
    @DisplayName("Bytes made here")
    class Made {

        @Test
        @DisplayName("Come back until they expire or are dropped, and survive a restart of the store")
        void comeBack(@TempDir final Path cache) throws Exception {
            NetworkCache.start(cache);
            final URI key = URI.create("water://virtual/made");
            assertNull(NetworkCache.made(key), "nothing was made yet");
            assertTrue(NetworkCache.make(key, new byte[] { 1, 2, 3 }, System.currentTimeMillis() + 60_000L));
            NetworkCache.start(cache);
            assertArrayEquals(new byte[] { 1, 2, 3 }, NetworkCache.made(key).bytes());
            NetworkCache.drop(key);
            assertNull(NetworkCache.made(key));
            NetworkCache.make(key, new byte[] { 4 }, System.currentTimeMillis() - 1L);
            assertNull(NetworkCache.made(key), "expired");
        }

        @Test
        @DisplayName("A large body goes in as a file, which moves into the store, survives a restart and counts in the budget")
        void files(@TempDir final Path cache) throws Exception {
            final int budget = WaterMediaConfig.player.cacheBudget;
            NetworkCache.start(cache);
            try {
                WaterMediaConfig.player.cacheBudget = 1;
                final URI key = URI.create("water://textures/made");
                assertNull(NetworkCache.madeFile(key), "nothing was made yet");
                final Path part = NetworkCache.part();
                assertTrue(part.toString().endsWith(".part"), "an unfinished one is swept as such");
                Files.write(part, new byte[600_000]);
                assertTrue(NetworkCache.make(key, part, System.currentTimeMillis() + 60_000L));
                assertTrue(Files.notExists(part), "it moved");
                NetworkCache.start(cache);
                assertEquals(600_000L, Files.size(NetworkCache.madeFile(key)));

                final Path second = NetworkCache.part();
                Files.write(second, new byte[600_000]);
                assertTrue(NetworkCache.make(URI.create("water://textures/second"), second, System.currentTimeMillis() + 60_000L));
                assertNull(NetworkCache.madeFile(key), "both do not fit, so the older one goes");
                final Path huge = NetworkCache.part();
                Files.write(huge, new byte[1_100_000]);
                assertFalse(NetworkCache.make(key, huge, System.currentTimeMillis() + 60_000L), "one over the budget never gets in");
                assertTrue(Files.exists(huge), "and stays with its caller");
                assertNotNull(NetworkCache.madeFile(URI.create("water://textures/second")), "without evicting anything");
            } finally {
                WaterMediaConfig.player.cacheBudget = budget;
            }
        }

        @Test
        @DisplayName("Another body of the same key and size takes the place of the old one, counts once and leaves no unfinished file")
        void replaces(@TempDir final Path cache) throws Exception {
            final int budget = WaterMediaConfig.player.cacheBudget;
            WaterMediaConfig.player.cacheBudget = 1;
            try {
                NetworkCache.start(cache);
                final URI key = URI.create("water://textures/made");
                final long end = System.currentTimeMillis() + 60_000L;
                final byte[] bytes = new byte[400_000];
                assertTrue(NetworkCache.make(key, bytes, end));
                for (int i = 1; i <= 3; i++) {
                    bytes[0] = (byte) i;
                    if (i < 3) assertTrue(NetworkCache.make(key, bytes, end + i));
                    else {
                        final Path part = NetworkCache.part();
                        Files.write(part, bytes);
                        assertTrue(NetworkCache.make(key, part, end + i));
                        assertTrue(Files.notExists(part), "it moved");
                    }
                    assertEquals(i, NetworkCache.made(key).bytes()[0], "the new body");
                    assertEquals(end + i, NetworkCache.made(key).expiresAt(), "and its own end");
                }
                assertTrue(NetworkCache.make(URI.create("water://textures/other"), new byte[400_000], end));
                assertNotNull(NetworkCache.made(key), "it counts once, so both fit");
                NetworkCache.start(cache);
                assertEquals(3, NetworkCache.made(key).bytes()[0], "the index knows it");
            } finally {
                WaterMediaConfig.player.cacheBudget = budget;
            }
        }

        @Test
        @DisplayName("The stamp of a source names the body stored now, and there is none without one")
        void stamps(@TempDir final Path cache) throws Exception {
            NetworkCache.start(cache);
            try (final LocalHttp server = LocalHttp.start("/a", exchange -> LocalHttp.respond(exchange, "image/png", new byte[] { 1, 2, 3 }, 3_600))) {
                final URI uri = server.uri("/a");
                assertNull(NetworkCache.stamp(uri, null, ACCEPT_IMAGE), "not read yet");
                final long expiresAt = NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true).expiresAt();
                final NetworkCache.Stamp stamp = NetworkCache.stamp(uri, null, ACCEPT_IMAGE);
                assertEquals(3L, stamp.size());
                assertEquals(expiresAt, stamp.expiresAt());
                assertEquals(stamp, NetworkCache.stamp(uri, null, ACCEPT_IMAGE), "the same body keeps its name");
                assertNull(NetworkCache.stamp(uri, null, ACCEPT_VIDEO), "another request is another body");
                assertNull(NetworkCache.stamp(cache.toUri(), null, ACCEPT_IMAGE), "only what the store keeps has one");

                // ANOTHER BODY OF THE SAME SIZE. FILE DATES COUNT IN MILLISECONDS
                Files.delete(cache.resolve("wm_" + stamp.name().substring(0, 64) + ".tmp"));
                Thread.sleep(20L);
                NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);
                assertNotEquals(stamp.name(), NetworkCache.stamp(uri, null, ACCEPT_IMAGE).name(), "each download has its own name");
            }
        }

        @Test
        @DisplayName("Reading them renews their use, so the budget evicts the ones nobody looks at")
        void readingRenews(@TempDir final Path cache) throws Exception {
            final int budget = WaterMediaConfig.player.cacheBudget;
            WaterMediaConfig.player.cacheBudget = 1;
            try {
                NetworkCache.start(cache);
                final URI seen = URI.create("water://virtual/seen");
                final URI forgotten = URI.create("water://virtual/forgotten");
                final long end = System.currentTimeMillis() + 60_000L;
                NetworkCache.make(seen, new byte[400 * 1_024], end);
                NetworkCache.make(forgotten, new byte[400 * 1_024], end);
                assertNotNull(NetworkCache.made(seen));
                NetworkCache.make(URI.create("water://virtual/new"), new byte[400 * 1_024], end);
                assertNotNull(NetworkCache.made(seen), "it was just read");
                assertNull(NetworkCache.made(forgotten), "it was the least used");
            } finally {
                WaterMediaConfig.player.cacheBudget = budget;
            }
        }
    }

    @Nested
    @DisplayName("Cache keys")
    class Keys {

        @Test
        @DisplayName("Derives the on-disk key from the URI, the header lines (names lowercased, values verbatim) and the Accept tail")
        void derivesStableOnDiskKeys(@TempDir final Path cache) throws Exception {
            final byte[] body = new byte[] { 7, 7, 7 };
            try (final LocalHttp server = LocalHttp.start("/pinned.png", exchange ->
                    LocalHttp.respond(exchange, "image/png", body, 3_600))) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/pinned.png");
                final HttpHeaders headers = new HttpHeaders().set("X-Variant", "First-Cut");
                NetworkCache.read(uri, headers, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);

                // RE-DERIVED FROM THE CONTRACT: sha256(uri + '\n' + "name:value\n" PER HEADER + "accept:" TAIL), HEX-ENCODED INTO
                // THE PAYLOAD NAME; THE MIXED-CASE VALUE PINS THAT ONLY NAMES ARE LOWERCASED. A DRIFT ORPHANS EVERY CACHE ON DISK
                final String key = uri.toASCIIString() + '\n' + "x-variant:First-Cut\n" + "accept:" + ACCEPT_IMAGE;
                final byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
                final Path payload = cache.resolve("wm_" + HexFormat.of().formatHex(hash) + ".tmp");
                assertTrue(Files.isRegularFile(payload), "the payload must be stored as " + payload.getFileName());
            }
        }

        @Test
        @DisplayName("Separates cache entries by request headers")
        void separatesEntriesByRequestHeaders(@TempDir final Path cache) throws Exception {
            final byte[] firstBody = new byte[] { 1, 1, 1 };
            final byte[] secondBody = new byte[] { 2, 2, 2 };
            final AtomicInteger hits = new AtomicInteger();
            try (final LocalHttp server = LocalHttp.start("/variant.png", exchange -> {
                hits.incrementAndGet();
                final boolean second = "second".equals(exchange.getRequestHeaders().getFirst("X-Variant"));
                LocalHttp.respond(exchange, "image/png", second ? secondBody : firstBody, 3_600);
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/variant.png");
                final HttpHeaders firstHeaders = new HttpHeaders().set("X-Variant", "first");
                final HttpHeaders secondHeaders = new HttpHeaders().set("X-Variant", "second");

                final NetworkCache.CachedBytes first = NetworkCache.read(uri, firstHeaders, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);
                final NetworkCache.CachedBytes second = NetworkCache.read(uri, secondHeaders, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);
                final NetworkCache.CachedBytes firstAgain = NetworkCache.read(uri, firstHeaders, ACCEPT_IMAGE, READ_LIMIT_BYTES, true);

                assertArrayEquals(firstBody, first.bytes());
                assertArrayEquals(secondBody, second.bytes());
                assertArrayEquals(firstBody, firstAgain.bytes());
                assertFalse(first.cached());
                assertFalse(second.cached(), "other headers are another entry");
                assertTrue(firstAgain.cached(), "the same headers hit their own entry");
                assertEquals(2, hits.get(), "each header set reaches the origin once");
            }
        }
    }

    @Nested
    @DisplayName("First bytes")
    class Heads {
        private static final int HEAD_BYTES = 7;
        private static final String BODY = "RIFFxWAVEfmt";

        // SENDS A RAW RESPONSE AND KEEPS THE CONNECTION OPEN UNTIL THE CLIENT LEAVES, WHICH IT TELLS
        private static byte[] ask(final String response) throws Exception {
            final CountDownLatch left = new CountDownLatch(1);
            try (final ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
                final Thread origin = new Thread(() -> {
                    try (final Socket socket = server.accept()) {
                        final BufferedReader request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                        for (String line; (line = request.readLine()) != null && !line.isEmpty();) if (line.startsWith("Range:")) assertEquals("Range: bytes=0-6", line);
                        socket.getOutputStream().write(response.getBytes(StandardCharsets.ISO_8859_1));
                        socket.getOutputStream().flush();
                        while (request.read() >= 0) Thread.onSpinWait();
                        left.countDown();
                    } catch (final IOException reset) {
                        left.countDown();
                    }
                }, "NetworkCacheTest-Origin");
                origin.setDaemon(true);
                origin.start();
                final long before = System.nanoTime();
                final byte[] head = NetworkCache.head(URI.create("http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + "/clip"), new HttpHeaders(), HEAD_BYTES);
                final long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
                assertTrue(tookMs < TIMEOUT_MS, "the rest of the body is not waited for, it took " + tookMs + " ms");
                assertTrue(left.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the connection is let go");
                return head;
            }
        }

        @Test
        @DisplayName("They come as soon as they are there and the connection is let go, from an endless body, one without ranges and an error")
        void anyServer() throws Exception {
            final byte[] first = BODY.substring(0, HEAD_BYTES).getBytes(StandardCharsets.US_ASCII);
            assertArrayEquals(first, ask("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nc\r\n" + BODY + "\r\n"), "endless and silent after its first chunk");
            assertArrayEquals(first, ask("HTTP/1.1 200 OK\r\nContent-Length: 900000000\r\n\r\n" + BODY), "without ranges");
            assertArrayEquals(first, ask("HTTP/1.1 200 OK\r\nicy-name: radio\r\nicy-metaint: 16000\r\n\r\n" + BODY), "a radio, without a length");
            assertArrayEquals(first, ask("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-6/12\r\nContent-Length: 7\r\nConnection: close\r\n\r\n" + BODY.substring(0, HEAD_BYTES)), "with ranges");
            assertEquals(0, ask("HTTP/1.1 404 Not Found\r\nContent-Length: 900000000\r\n\r\n" + BODY).length, "the page of an error has no signature");
            // A SHOUTCAST ANSWER IS NO HTTP TO THE JDK, SO THE SOURCE GOES TO FFMPEG
            assertThrows(IOException.class, () -> ask("ICY 200 OK\r\nicy-name: radio\r\n\r\n" + BODY));
        }

        @Test
        @DisplayName("An interrupt ends the wait for a server that never answers at once")
        void interrupted() throws Exception {
            try (final Origin origin = Origin.of(new byte[64], "video/mp4")) {
                origin.hold();
                final IOException[] outcome = new IOException[1];
                final boolean[] kept = new boolean[1];
                final Thread caller = new Thread(() -> {
                    try { NetworkCache.head(origin.uri(".mp4"), new HttpHeaders(), HEAD_BYTES); }
                    catch (final IOException failure) { outcome[0] = failure; }
                    kept[0] = Thread.currentThread().isInterrupted();
                }, "NetworkCacheTest-Caller");
                caller.start();
                assertTrue(origin.awaitEntered(TIMEOUT_MS));
                final long before = System.nanoTime();
                caller.interrupt();
                caller.join(TIMEOUT_MS);
                assertTrue(!caller.isAlive() && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < LEAVE_MS, "the caller leaves at once");
                assertInstanceOf(InterruptedIOException.class, outcome[0]);
                assertTrue(kept[0], "and stays interrupted");
            }
        }
    }

    @Nested
    @DisplayName("Refused transfers")
    class Refusals {

        @Test
        @DisplayName("A chunked media response without a Content-Length is refused as a file and still read as bytes")
        void chunkedResponseIsNotCachedAsFile(@TempDir final Path cache) throws Exception {
            final byte[] body = new byte[] { 1, 2, 3 };
            try (final LocalHttp server = LocalHttp.start("/radio", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "audio/mpeg");
                exchange.sendResponseHeaders(200, 0); // CHUNKED: THE LENGTH IS UNKNOWN, LIKE A LIVE RADIO
                exchange.getResponseBody().write(body);
                exchange.close();
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/radio");
                final IOException refusal = assertThrows(IOException.class, () -> NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true),
                        "the file cache refuses to download an endless source");
                assertEquals("(wm_err:1174) Failed to cache the media due to unbounded source: " + uri, refusal.getMessage());
                // THE BYTE READER (IMAGES) STILL ACCEPTS CHUNKED RESPONSES
                assertArrayEquals(body, NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true).bytes());
            }
        }

        @Test
        @DisplayName("A source over the limit is refused again without a request, until the limit grows")
        void refusedSourceIsNotAskedAgain(@TempDir final Path cache) throws Exception {
            final AtomicInteger requests = new AtomicInteger();
            try (final LocalHttp server = LocalHttp.start("/big", exchange -> {
                requests.incrementAndGet();
                LocalHttp.respond(exchange, "video/mp4", new byte[READ_LIMIT_BYTES + 1], 60);
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/big");
                assertThrows(IOException.class, () -> NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true));
                assertNull(NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true));
                assertEquals(1, requests.get(), "a replay must not ask the origin for what did not fit");
                assertNotNull(NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES * 2, true), "a larger limit takes it");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @ValueSource(strings = { "icy-metaint", "icy-name" })
        @DisplayName("An ICY media response is refused as a file even with a Content-Length")
        void icyResponseIsNotCachedAsFile(final String header, @TempDir final Path cache) throws Exception {
            try (final LocalHttp server = LocalHttp.start("/icy", exchange -> {
                // AN INTERNET RADIO THAT ANNOUNCES A LENGTH IS STILL ENDLESS: EITHER ICY HEADER GIVES IT AWAY
                exchange.getResponseHeaders().set(header, "16000");
                LocalHttp.respond(exchange, "audio/mpeg", new byte[] { 1, 2, 3 }, 0);
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/icy");
                final IOException refusal = assertThrows(IOException.class, () -> NetworkCache.readFile(uri, null, ACCEPT_VIDEO, READ_LIMIT_BYTES, true),
                        "the file cache refuses an ICY stream");
                assertEquals("(wm_err:1174) Failed to cache the media due to unbounded source: " + uri, refusal.getMessage());
            }
        }

        @Test
        @DisplayName("A body shorter than its Content-Length fails instead of being cached")
        void truncatedBodyIsRefused(@TempDir final Path cache) throws Exception {
            try (final LocalHttp server = LocalHttp.start("/cut.png", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.getResponseHeaders().set("Expires", LocalHttp.expiresIn(3_600));
                exchange.sendResponseHeaders(200, 100L);
                // TEN OF THE HUNDRED ANNOUNCED BYTES: THE FIXED-LENGTH STREAM REFUSES THE SHORT BODY AND DROPS THE CONNECTION
                exchange.getResponseBody().write(new byte[10]);
                exchange.getResponseBody().flush();
                exchange.close();
            })) {
                NetworkCache.start(cache);
                final URI uri = server.uri("/cut.png");
                final IOException failure = assertThrows(IOException.class, () -> NetworkCache.read(uri, null, ACCEPT_IMAGE, READ_LIMIT_BYTES, true),
                        "a short body is a failure");
                // JAVA 17 AND 21 READ THE DROPPED CONNECTION AS A CLEAN END, SO THE CACHE'S OWN LENGTH CHECK REPORTS IT; NEWER
                // RELEASES FAIL THE READ THEMSELVES, AND THE CACHE NEVER REPORTS A SHORT BODY UNDER ANOTHER CODE
                final String message = failure.getMessage();
                assertTrue(!message.startsWith("(wm_err:")
                        || message.equals("(wm_err:1175) Failed to download the media due to truncated body: 10 of 100 bytes, " + uri), message);
                try (final var stream = Files.list(cache)) {
                    assertFalse(stream.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")), "nothing was cached");
                }
            }
        }

        @Test
        @DisplayName("An abandoned uncached read stops and leaves the origin instead of reading on to its limit")
        void abandonedReadStops() throws Exception {
            final CountDownLatch streaming = new CountDownLatch(1);
            final CountDownLatch disconnected = new CountDownLatch(1);
            // THE ORIGIN TRICKLES ITS BODY: A TRANSFER PARKED ON A SILENT SOCKET IGNORES INTERRUPTS UNTIL ITS READ TIMEOUT, SO ONLY
            // A BODY IN FLIGHT SHOWS THE ABORT REACHING THE TRANSFER
            try (final LocalHttp server = LocalHttp.start("/slow.png", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, 1_000_000L);
                streaming.countDown();
                try (final OutputStream out = exchange.getResponseBody()) {
                    while (true) {
                        out.write(0);
                        out.flush();
                        Thread.sleep(20L);
                    }
                } catch (final IOException | InterruptedException gone) {
                    disconnected.countDown();
                }
            })) {
                final URI uri = server.uri("/slow.png");
                final IOException[] outcome = new IOException[1]; // WRITTEN BY THE CALLER, READ AFTER join() PUBLISHED IT
                final Thread caller = new Thread(() -> {
                    try { NetworkCache.read(uri, null, ACCEPT_IMAGE, 2_000_000L, false); }
                    catch (final IOException failure) { outcome[0] = failure; }
                }, "NetworkCacheTest-Caller");
                caller.start();
                assertTrue(streaming.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the origin started streaming");
                final long start = System.nanoTime();
                caller.interrupt();
                caller.join(TIMEOUT_MS);
                final long left = System.nanoTime();
                assertFalse(caller.isAlive(), "the interrupted caller leaves");
                assertTrue(TimeUnit.NANOSECONDS.toMillis(left - start) < LEAVE_MS, "giving up never waits on the transfer");
                assertInstanceOf(InterruptedIOException.class, outcome[0], "the interrupt ends the wait");
                assertEquals("(wm_err:1170) Failed to wait for the media cache download due to interruption", outcome[0].getMessage());
                assertTrue(disconnected.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the transfer stopped instead of trickling on to its limit");
            }
        }
    }
}
