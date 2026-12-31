package org.watermedia.api.player;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.WaterMediaConfig.Player.WaterTx.CacheCodec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.dds.Ispc;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.BcBlocks;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link TextureCache}: what it keeps of an image, in which codec, how it reads back and seeks, that a source that changed never shows
 * an old texture, what it leaves out, and that work nobody wants leaves nothing behind. Cases that encode skip without the ISPC natives.
 */
@DisplayName("Texture cache")
public class TextureCacheTest {
    private static final String ACCEPT = "image/*,*/*";
    private static final int SIDE = 256, FRAMES = 16; // 4 MiB IN BGRA, THE LEAST THAT IS KEPT
    private static final long WAIT_MS = 30_000L;

    @TempDir
    private Path cache;
    private CacheCodec codec;
    private int budget;
    private boolean enabled;

    @BeforeEach
    void open() throws IOException {
        MediaBootstrap.client();
        this.codec = WaterMediaConfig.player.tx.cacheCodec;
        this.budget = WaterMediaConfig.player.cacheBudget;
        this.enabled = WaterMediaConfig.player.tx.cache;
        NetworkCache.start(this.cache);
    }

    // THE STORE IS PROCESS-WIDE, SO LATER CLASSES GET THEIRS BACK
    @AfterEach
    void restore() throws IOException {
        assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS), "the encoder ends");
        WaterMediaConfig.player.tx.cacheCodec = this.codec;
        WaterMediaConfig.player.cacheBudget = this.budget;
        WaterMediaConfig.player.tx.cache = this.enabled;
        NetworkCache.start(WaterMedia.tmp().resolve("cache"));
    }

    // UTILITY
    private static boolean idle() {
        final ThreadPoolExecutor encoder = (ThreadPoolExecutor) field(null, TextureCache.class, "ENCODER");
        // A WORKER THAT IS STARTING COUNTS NOWHERE, BUT ITS JOB DOES
        return ((Map<?, ?>) field(null, TextureCache.class, "JOBS")).isEmpty() && encoder.getActiveCount() == 0 && encoder.getQueue().isEmpty();
    }

    private static Object field(final Object owner, final Class<?> type, final String name) {
        try {
            final Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(type.getSimpleName() + " has no field " + name, e);
        }
    }

    // AN OPENGL ENGINE WHOSE RENDER THREAD ALREADY ANSWERED, WITHOUT A CONTEXT: NOTHING HERE UPLOADS
    private static GLEngine engine(final boolean s3tc, final boolean bptc) {
        final GLEngine engine = new GLEngine(Thread.currentThread(), task -> {});
        for (final String name: new String[] { "s3tc", "bptc" }) try {
            final Field field = GLEngine.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(engine, name.equals("s3tc") ? s3tc : bptc);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError("GLEngine has no field " + name, e);
        }
        return engine;
    }

    // AN APNG OF SMOOTH RAMPS THAT MOVE, WITH A TRANSPARENT CORNER FROM FRAME hole ON
    private static byte[] apng(final int width, final int height, final int frames, final int hole, final int seed) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (final Muxer muxer = CodecsAPI.muxer(Muldex.PNG, out)) {
            muxer.video(width, height, 25f);
            for (int f = 0; f < frames; f++) muxer.frame(new Frame(ByteBuffer.wrap(ramp(width, height, f, hole, seed)), width, height, PixelFormat.RGBA, 8, Colorimetry.SRGB, f * (f + 9L) * 5L, 200L));
        }
        return out.toByteArray();
    }

    private static byte[] ramp(final int width, final int height, final int frame, final int hole, final int seed) {
        final byte[] rgba = new byte[width * height * 4];
        for (int y = 0, p = 0; y < height; y++) for (int x = 0; x < width; x++, p += 4) {
            rgba[p] = (byte) (x * 200 / width + frame * 2);
            rgba[p + 1] = (byte) (y * 200 / height + seed);
            rgba[p + 2] = (byte) ((x + y) * 200 / (width + height));
            rgba[p + 3] = (byte) (frame >= hole && x < 8 && y < 8 ? 0 : 255);
        }
        return rgba;
    }

    // WHAT A PLAYER DOES: READS THE SOURCE THROUGH THE CACHE AND ASKS FOR ITS TEXTURES
    private static Closeable make(final URI uri, final int maxWidth, final int maxHeight, final GFXEngine gfx) throws IOException {
        final ByteBuffer source = ByteBuffer.wrap(NetworkCache.read(uri, null, ACCEPT, 64L << 20, WaterMediaConfig.player.tx.cache).bytes());
        final MediaInfo info;
        try (final Demuxer demuxer = CodecsAPI.demuxer(source)) { info = demuxer.info(); }
        return TextureCache.make(uri, null, ACCEPT, maxWidth, maxHeight, gfx, source, info);
    }

    private static TextureCache.Textures kept(final URI uri, final int maxWidth, final int maxHeight, final GFXEngine gfx) {
        return TextureCache.open(uri, null, ACCEPT, maxWidth, maxHeight, gfx);
    }

    private static TextureCache.Textures makeAndOpen(final URI uri, final GFXEngine gfx) throws IOException {
        assumeTrue(Ispc.available(), "ISPC has no natives here");
        assertNull(kept(uri, 0, 0, gfx), "nothing is kept yet");
        final Closeable making = make(uri, 0, 0, gfx);
        assertNotNull(making, "the image is worth keeping");
        assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS), "the encoder ends");
        making.close();
        final TextureCache.Textures textures = kept(uri, 0, 0, gfx);
        assertNotNull(textures, "the textures come back");
        return textures;
    }

    private static void assertFrame(final byte[] expected, final Frame frame, final int channels) {
        assertTrue(frame.pixels().isDirect(), "the engine takes it as it is");
        final byte[] actual = BcBlocks.decode(frame.pixels(), frame.format(), frame.width(), frame.height());
        for (int i = 0; i < expected.length; i++) if (i % 4 < channels) assertEquals(expected[i] & 0xFF, actual[i] & 0xFF, 14, "byte " + i + " of the frame at " + frame.timeMs());
    }

    private long parts() throws IOException {
        try (final var files = Files.list(this.cache)) { return files.filter(file -> file.toString().endsWith(".part")).count(); }
    }

    private static LocalHttp serve(final byte[][] body, final String control) throws IOException {
        return LocalHttp.start("/a.png", exchange -> {
            exchange.getResponseHeaders().set("Cache-Control", control);
            LocalHttp.respond(exchange, "image/png", body[0], 0);
        });
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Kept")
    class Kept {

        @Test
        @DisplayName("An animation comes back as direct BC7 frames with its pixels, times and delays, in order, by seeking and into a used frame")
        void roundTrip() throws IOException {
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES, FRAMES, 0) }, "max-age=3600");
                 final TextureCache.Textures textures = makeAndOpen(server.uri("/a.png"), engine(true, true))) {
                final MediaInfo.Track track = textures.info().video();
                assertEquals(PixelFormat.BC7, track.format());
                assertEquals(FRAMES, track.frameCount());
                assertEquals(SIDE + "x" + SIDE, textures.sourceWidth() + "x" + textures.sourceHeight());
                Frame frame = null;
                for (int pass = 0; pass < 2; pass++) {
                    for (int f = 0; f < FRAMES; f++) {
                        final ByteBuffer used = frame == null ? null : frame.pixels();
                        frame = frame == null ? textures.frame() : textures.frame(frame);
                        if (used != null) assertEquals(used, frame.pixels(), "the used memory is taken again");
                        assertEquals(f * (f + 9L) * 5L, frame.timeMs(), "time of frame " + f);
                        assertEquals(f == FRAMES - 1 ? 200L : (2L * f + 10L) * 5L, frame.durationMs(), "delay of frame " + f);
                        assertFrame(ramp(SIDE, SIDE, f, FRAMES, 0), frame, 4);
                    }
                    assertNull(textures.frame(), "the end");
                    assertTrue(textures.seek(0L), "it goes back in place");
                }
                assertTrue(textures.seek(9L * 18L * 5L + 3L));
                assertFrame(ramp(SIDE, SIDE, 9, FRAMES, 0), textures.frame(), 4);
                try (final TextureCache.Textures packets = kept(server.uri("/a.png"), 0, 0, engine(true, true))) {
                    packets.seek(9L * 18L * 5L + 3L);
                    assertEquals(9L * 18L * 5L, packets.packet().timeMs(), "it reads nothing of what comes before");
                }
            }
            assertEquals(0L, TextureCacheTest.this.parts(), "no unfinished file stays");
        }

        @Test
        @DisplayName("An interrupt before or during a read loses no frame and stays pending")
        void interrupted() throws Exception {
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES, FRAMES, 0) }, "max-age=3600");
                 final TextureCache.Textures textures = makeAndOpen(server.uri("/a.png"), engine(true, true))) {
                Thread.currentThread().interrupt();
                final Frame first = textures.frame();
                assertTrue(Thread.interrupted(), "it is still pending");
                assertFrame(ramp(SIDE, SIDE, 0, FRAMES, 0), first, 4);

                final Thread reader = Thread.currentThread();
                final AtomicBoolean done = new AtomicBoolean();
                final Thread other = new Thread(() -> {
                    while (!done.get()) {
                        reader.interrupt();
                        LockSupport.parkNanos(20_000L);
                    }
                });
                other.start();
                try {
                    Frame frame = first;
                    for (int pass = 0; pass < 100; pass++) {
                        textures.seek(0L);
                        for (int f = 0; f < FRAMES; f++) {
                            frame = textures.frame(frame);
                            assertEquals(f * (f + 9L) * 5L, frame.timeMs());
                        }
                    }
                } finally {
                    done.set(true);
                    while (other.isAlive()) try { other.join(); } catch (final InterruptedException e) { /* THE LAST ONES IT SENT */ }
                    Thread.interrupted();
                }
            }
        }

        @Test
        @DisplayName("A limited size is kept apart from the whole one, and still tells the size of the source")
        void limitedSize() throws IOException {
            assumeTrue(Ispc.available(), "ISPC has no natives here");
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE * 2, SIDE * 2, FRAMES, FRAMES, 0) }, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                assertNotNull(make(uri, SIDE, SIDE, gfx));
                assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS));
                assertNull(kept(uri, 0, 0, gfx), "the whole size was not asked for");
                try (final TextureCache.Textures small = kept(uri, SIDE, SIDE, gfx)) {
                    assertEquals(SIDE, small.info().video().width());
                    assertEquals(SIDE * 2, small.sourceWidth());
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(CacheCodec.class)
        @DisplayName("The setting picks the codec, the engine may lack BC7, and transparency in any frame takes BC1 to BC3")
        void codecs(final CacheCodec setting) throws IOException {
            WaterMediaConfig.player.tx.cacheCodec = setting;
            for (final boolean bptc: new boolean[] { true, false }) for (final int hole: new int[] { FRAMES, FRAMES - 1 }) {
                final PixelFormat expected = setting == CacheCodec.BC7 && bptc ? PixelFormat.BC7 : setting == CacheCodec.BC3 || hole < FRAMES ? PixelFormat.BC3 : PixelFormat.BC1;
                try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES, hole, 0) }, "max-age=3600");
                     final TextureCache.Textures textures = makeAndOpen(server.uri("/a.png"), engine(true, bptc))) {
                    assertEquals(expected, textures.info().video().format(), "BPTC " + bptc + ", transparent from " + hole);
                    textures.seek((FRAMES - 1) * (FRAMES + 8L) * 5L);
                    final Frame last = textures.frame();
                    assertFrame(ramp(SIDE, SIDE, FRAMES - 1, hole, 0), last, expected == PixelFormat.BC1 ? 3 : 4);
                }
            }
        }

        @Test
        @DisplayName("A large still is kept too")
        void still() throws IOException {
            try (final LocalHttp server = serve(new byte[][] { apng(1_024, 1_024, 1, 1, 0) }, "max-age=3600");
                 final TextureCache.Textures textures = makeAndOpen(server.uri("/a.png"), engine(true, true))) {
                assertEquals(1, textures.info().video().frameCount());
                assertEquals(0L, textures.info().durationMs());
                assertNotNull(textures.frame());
                assertNull(textures.frame());
            }
        }

        @Test
        @DisplayName("Another body of the same address never shows the old textures, also when both expire together")
        void changedSource() throws Exception {
            final byte[][] body = { apng(SIDE, SIDE, FRAMES, FRAMES, 0) };
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = LocalHttp.start("/a.png", exchange -> {
                exchange.getResponseHeaders().set("Expires", "Fri, 01 Jan 2100 00:00:00 GMT");
                LocalHttp.respond(exchange, "image/png", body[0], 0);
            })) {
                final URI uri = server.uri("/a.png");
                makeAndOpen(uri, gfx).close();
                final byte[] old = body[0];
                body[0] = apng(SIDE, SIDE, FRAMES, FRAMES, 40);
                // THE STORE EVICTS THE BODY AND THE NEXT PLAYER DOWNLOADS IT AGAIN
                final String name = NetworkCache.stamp(uri, null, ACCEPT).name();
                Files.delete(TextureCacheTest.this.cache.resolve("wm_" + name.substring(0, 64) + ".tmp"));
                Thread.sleep(20L); // FILE DATES COUNT IN MILLISECONDS
                assertNull(kept(uri, 0, 0, gfx), "without the body nothing vouches for the textures");
                NetworkCache.read(uri, null, ACCEPT, 64L << 20, true);
                assertNull(kept(uri, 0, 0, gfx), "the new body has none: " + old.length + " and " + body[0].length + " bytes");
                try (final TextureCache.Textures textures = makeAndOpen(uri, gfx)) { assertFrame(ramp(SIDE, SIDE, 0, FRAMES, 40), textures.frame(), 4); }
            }
        }

        @Test
        @DisplayName("A local file is known by its size and date")
        void localFile(@TempDir final Path folder) throws IOException {
            final Path file = Files.write(folder.resolve("a.png"), apng(SIDE, SIDE, FRAMES, FRAMES, 0));
            final GLEngine gfx = engine(true, true);
            makeAndOpen(file.toUri(), gfx).close();
            Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 1_000L));
            assertNull(kept(file.toUri(), 0, 0, gfx), "another date is another file");
        }

        @Test
        @DisplayName("Broken files are deleted and made again, whatever part of them broke")
        void corrupt() throws IOException {
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES, FRAMES, 0) }, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                for (int broken = 0; broken < 4; broken++) {
                    makeAndOpen(uri, gfx).close();
                    final Path file;
                    try (final var files = Files.list(TextureCacheTest.this.cache)) {
                        file = files.filter(candidate -> candidate.toString().endsWith(".tmp") && candidate.toFile().length() > SIDE * SIDE * FRAMES).findFirst().orElseThrow();
                    }
                    final byte[] bytes = Files.readAllBytes(file);
                    if (broken == 0) Files.write(file, Arrays.copyOf(bytes, bytes.length - 100));
                    else {
                        bytes[broken == 1 ? 0 : broken == 2 ? bytes.length - TRAILER_BYTES : bytes.length - TRAILER_BYTES - FOOTER_BYTES] ^= 1;
                        Files.write(file, bytes);
                    }
                    assertNull(kept(uri, 0, 0, gfx), "case " + broken + " does not read");
                    assertTrue(Files.notExists(file), "and is gone");
                }
            }
        }

        private static final int TRAILER_BYTES = 16, FOOTER_BYTES = 12 + FRAMES * 8;
    }

    @Nested
    @DisplayName("Left out")
    class LeftOut {

        @Test
        @DisplayName("Nothing is kept without permission to store, with the cache off, before the engine answers, without blocks or of a virtual address")
        void refused() throws IOException {
            final byte[][] body = { apng(SIDE, SIDE, FRAMES, FRAMES, 0) };
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp secret = serve(body, "no-store")) {
                assertNull(make(secret.uri("/a.png"), 0, 0, gfx), "no-store");
            }
            try (final LocalHttp server = serve(body, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                assertNull(make(uri, 0, 0, engine(false, false)), "an engine that did not answer, or has no blocks");
                assertNull(make(uri, 0, 0, PlayerAPI.headlessEngine()), "an engine that takes none");
                WaterMediaConfig.player.tx.cache = false;
                assertNull(make(uri, 0, 0, gfx), "the cache is off");
                WaterMediaConfig.player.tx.cache = true;
                final MediaInfo info;
                try (final Demuxer demuxer = CodecsAPI.demuxer(body[0])) { info = demuxer.info(); }
                assertNull(TextureCache.make(URI.create("water://virtual/" + "a".repeat(64) + "-0-thumbnail"), null, ACCEPT, 0, 0, gfx, ByteBuffer.wrap(body[0]), info), "a thumbnail");
                assertNull(TextureCache.make(uri, null, ACCEPT, 0, 0, gfx, ByteBuffer.wrap(body[0], 1, body[0].length - 1), info), "a body that is not the stored one");
            }
            assertTrue(idle(), "nothing was started");
        }

        @Test
        @DisplayName("Small images, the ones past 128 MiB or the budget and those of unknown length are never started")
        void sizes() throws IOException {
            assumeTrue(Ispc.available(), "ISPC has no natives here");
            final GLEngine gfx = engine(true, true);
            final byte[][] body = { apng(SIDE, SIDE, FRAMES, FRAMES, 0) };
            try (final LocalHttp server = serve(body, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                NetworkCache.read(uri, null, ACCEPT, 64L << 20, true);
                final ByteBuffer source = ByteBuffer.wrap(body[0]);
                assertNull(TextureCache.make(uri, null, ACCEPT, 0, 0, gfx, source, info(SIDE, SIDE, FRAMES - 1)), "under 4 MiB in BGRA");
                assertNull(TextureCache.make(uri, null, ACCEPT, 0, 0, gfx, source, info(SIDE, SIDE, 0)), "nobody knows how many frames");
                assertNull(TextureCache.make(uri, null, ACCEPT, 0, 0, gfx, source, info(1_920, 1_088, 65)), "130 MB of BC7");
                WaterMediaConfig.player.tx.cacheCodec = CacheCodec.BC1;
                WaterMediaConfig.player.cacheBudget = 1;
                assertNull(TextureCache.make(uri, null, ACCEPT, 0, 0, gfx, source, info(SIDE, SIDE, 33)), "over a budget of 1 MB");
                assertTrue(idle(), "nothing was started");
            }
        }

        private static MediaInfo info(final int width, final int height, final int frames) {
            return new MediaInfo(Muldex.PNG, 1_000L, List.of(new MediaInfo.Track(0, "PNG", MediaType.IMAGE, width, height, PixelFormat.BGRA, 8, Colorimetry.SRGB, true, false, 25f, frames, 0, 0, 0, 0L, null, null)), null);
        }

        @Test
        @DisplayName("Transparency found past what BC3 may take is given up for good")
        void transparencyOverBudget() throws IOException {
            assumeTrue(Ispc.available(), "ISPC has no natives here");
            WaterMediaConfig.player.tx.cacheCodec = CacheCodec.BC1;
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES + 4, FRAMES, 0) }, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                NetworkCache.read(uri, null, ACCEPT, 64L << 20, true);
                WaterMediaConfig.player.cacheBudget = 1; // 640 KB IN BC1, 1.3 MB IN BC3
                assertNotNull(make(uri, 0, 0, gfx), "it may fit as BC1");
                assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS));
                assertNull(kept(uri, 0, 0, gfx));
                assertNull(make(uri, 0, 0, gfx), "and is not tried again");
                assertEquals(0L, TextureCacheTest.this.parts());
            }
        }
    }

    @Nested
    @DisplayName("Work")
    class Work {

        @Test
        @DisplayName("It stops with the last one who wants it, leaves no file and starts again when asked")
        void cancelled() throws IOException {
            assumeTrue(Ispc.available(), "ISPC has no natives here");
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = serve(new byte[][] { apng(1_024, 1_024, 24, 24, 0) }, "max-age=3600")) {
                final URI uri = server.uri("/a.png");
                final Closeable first = make(uri, 0, 0, gfx), second = make(uri, 0, 0, gfx);
                assertTrue(PlayerWait.awaitCondition(() -> { try { return TextureCacheTest.this.parts() == 1L; } catch (final IOException e) { return false; } }, WAIT_MS), "one job for both");
                first.close();
                first.close();
                assertEquals(1, ((Map<?, ?>) field(null, TextureCache.class, "JOBS")).size(), "the other one still wants it");
                second.close();
                assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS), "the encoder stops");
                assertEquals(0L, TextureCacheTest.this.parts(), "the unfinished file is deleted");
                assertNull(kept(uri, 0, 0, gfx), "nothing was kept");

                final Closeable again = make(uri, 0, 0, gfx);
                assertNotNull(again, "a cancelled one is no failure");
                assertTrue(PlayerWait.awaitCondition(TextureCacheTest::idle, WAIT_MS));
                again.close();
                final TextureCache.Textures textures = kept(uri, 0, 0, gfx);
                assertNotNull(textures, "closing after the end drops nothing");
                textures.close();
                assertNull(make(uri, 0, 0, gfx), "what is kept is not made twice");
            }
        }

        @Test
        @DisplayName("The files held by the work that waits stay under 64 MiB, and what nobody wants leaves the queue")
        void waiting(@TempDir final Path folder) throws Exception {
            assumeTrue(Ispc.available(), "ISPC has no natives here");
            final GLEngine gfx = engine(true, true);
            final ThreadPoolExecutor encoder = (ThreadPoolExecutor) field(null, TextureCache.class, "ENCODER");
            final CountDownLatch busy = new CountDownLatch(1);
            encoder.execute(() -> { try { busy.await(); } catch (final InterruptedException e) { Thread.currentThread().interrupt(); } });
            try {
                final ByteBuffer body = ByteBuffer.allocate(40 << 20);
                final MediaInfo info = LeftOut.info(SIDE, SIDE, FRAMES);
                final URI first = Files.write(folder.resolve("first.png"), body.array()).toUri(), second = Files.write(folder.resolve("second.png"), body.array()).toUri();
                final Closeable making = TextureCache.make(first, null, ACCEPT, 0, 0, gfx, body, info);
                assertNotNull(making);
                assertNull(TextureCache.make(second, null, ACCEPT, 0, 0, gfx, body, info), "80 MiB would wait");
                assertEquals(1, encoder.getQueue().size());
                making.close();
                assertEquals(0, encoder.getQueue().size(), "its file is free at once");
                final Closeable other = TextureCache.make(second, null, ACCEPT, 0, 0, gfx, body, info);
                assertNotNull(other, "and there is room");
                other.close();
            } finally {
                busy.countDown();
            }
        }

        @Test
        @DisplayName("An open file does not keep the store from evicting it")
        void evictedWhileOpen() throws IOException {
            final GLEngine gfx = engine(true, true);
            try (final LocalHttp server = serve(new byte[][] { apng(SIDE, SIDE, FRAMES, FRAMES, 0) }, "max-age=3600");
                 final TextureCache.Textures textures = makeAndOpen(server.uri("/a.png"), gfx)) {
                WaterMediaConfig.player.cacheBudget = 1;
                assertTrue(NetworkCache.make(URI.create("water://other"), new byte[1 << 19], System.currentTimeMillis() + 60_000L), "the newcomer gets in");
                assertNull(kept(server.uri("/a.png"), 0, 0, gfx), "the textures count in the budget");
                assertFrame(ramp(SIDE, SIDE, 0, FRAMES, 0), textures.frame(), 4);
            }
        }
    }
}
