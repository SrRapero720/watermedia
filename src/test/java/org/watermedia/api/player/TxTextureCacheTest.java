package org.watermedia.api.player;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLCapabilities;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.dds.Ispc;
import org.watermedia.api.codecs.gif.GifMuxer;
import org.watermedia.api.player.MediaPlayer.LodLevel;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Timeline;

import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/** Verifies a {@link TxMediaPlayer} that keeps its image as BCn textures and plays them the next time, read back from a real OpenGL context; skips without one, without BC7 or without ISPC. */
@DisplayName("TxMediaPlayer over kept textures")
public class TxTextureCacheTest {
    private static final long TIMEOUT_MS = 20_000L;
    private static final long OBSERVE_MS = 300L;
    private static final int SIDE = 256;
    private static final int FRAMES = 40;
    private static final int FRAME_MS = 60;
    private static final int LEVEL = 6; // HOW MUCH BRIGHTER EACH FRAME IS
    private static final long LENGTH_MS = (long) FRAMES * FRAME_MS;

    private static boolean initialized;
    private static long window = NULL;

    @TempDir
    Path folder;
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private Path cache, animation;
    private int textures, budget;
    private boolean enabled;

    @BeforeAll
    static void context() {
        assumeTrue(!GraphicsEnvironment.isHeadless(), "No display, skipping");
        MediaBootstrap.client();
        assumeTrue(Ispc.available(), "ISPC has no natives here");
        try { initialized = glfwInit(); }
        catch (final IllegalStateException offMainThread) { initialized = false; }
        assumeTrue(initialized, "GLFW could not initialize, skipping");
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        window = glfwCreateWindow(16, 16, "TxTextureCacheTest", NULL, NULL);
        assumeTrue(window != NULL, "No OpenGL context, skipping");
        glfwMakeContextCurrent(window);
        final GLCapabilities caps = GL.createCapabilities();
        assumeTrue(caps.OpenGL42 || caps.GL_ARB_texture_compression_bptc, "the context has no BC7");
    }

    @AfterAll
    static void destroy() {
        if (window != NULL) {
            glfwMakeContextCurrent(NULL);
            glfwDestroyWindow(window);
        }
        if (initialized) glfwTerminate();
    }

    @BeforeEach
    void open() throws IOException {
        this.textures = WaterMediaConfig.player.tx.texturesBudget;
        this.budget = WaterMediaConfig.player.cacheBudget;
        this.enabled = WaterMediaConfig.player.tx.cache;
        this.cache = Files.createDirectories(this.folder.resolve("cache"));
        NetworkCache.start(this.cache);
        this.animation = write(this.folder.resolve("animation.gif"), SIDE, FRAMES);
    }

    @AfterEach
    void restore() throws IOException {
        assertTrue(this.await(TxTextureCacheTest::idle), "the encoder ends");
        WaterMediaConfig.player.tx.texturesBudget = this.textures;
        WaterMediaConfig.player.cacheBudget = this.budget;
        WaterMediaConfig.player.tx.cache = this.enabled;
        NetworkCache.start(WaterMedia.tmp().resolve("cache"));
        assertTrue(this.await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().startsWith("TxPlayer-Stream"))), "no thread outlives its player");
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("The first time shows the original, and the next one its blocks: every frame in its place and the same length")
    void nextTime(final boolean preload) throws Exception {
        mode(preload);
        this.keep(this.animation.toUri());
        assertEquals(1L, this.files(), "one file, whole");
        try (final Screen screen = new Screen(this.animation.toUri())) {
            final List<Integer> shown = new ArrayList<>();
            screen.player.start();
            assertTrue(this.await(() -> {
                final int number = screen.number();
                if (number >= 0 && (shown.isEmpty() || shown.get(shown.size() - 1) != number)) shown.add(number);
                return screen.player.ended();
            }), screen::toString);
            screen.kept(preload);
            assertEquals(LENGTH_MS, screen.player.duration());
            assertEquals(SIDE, screen.player.width());
            assertEquals(shown.stream().sorted().distinct().toList(), shown, "the frames only go on");
            assertTrue(shown.size() > FRAMES / 2 && shown.get(shown.size() - 1) == FRAMES - 1, shown::toString);
            assertNull(field(screen.player, "making"), "nothing is made again");
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("It seeks, steps, holds, repeats and turns over blocks, without going back to the original")
    void controls(final boolean preload) throws Exception {
        mode(preload);
        this.keep(this.animation.toUri());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            final TxMediaPlayer player = screen.player;
            player.repeat(true);
            player.startPaused();
            screen.shows(0);
            for (final int frame: new int[] { 30, 7, 20 }) {
                assertTrue(player.seek((long) frame * FRAME_MS + 5L));
                screen.shows(frame);
            }
            assertTrue(player.nextFrame());
            screen.shows(21);
            assertTrue(player.previousFrame());
            screen.shows(20);
            assertTrue(player.previousFrame());
            screen.shows(19);

            // EACH TURN BACK TO FORWARD INTERRUPTS THE THREAD THAT READS THE FILE
            assertTrue(player.speed(-1f));
            assertTrue(player.resume());
            for (int turn = 0; turn < 6; turn++) {
                final int from = screen.number(), step = turn % 2 == 0 ? -1 : 1;
                assertTrue(this.await(() -> (screen.number() - from) * step >= 2), () -> "turn " + turn(step) + " from " + from + " " + screen);
                assertTrue(player.speed(-step));
            }
            assertTrue(player.pause());
            assertTrue(this.await(player::paused));
            assertTrue(player.speed(-1f));
            assertTrue(player.seek(12L * FRAME_MS + 5L));
            screen.shows(12);
            assertTrue(player.previousFrame());
            screen.shows(11);
            assertTrue(player.nextFrame());
            screen.shows(12);
            final long held = System.nanoTime();
            assertTrue(this.await(() -> { assertEquals(12, screen.number(), "it holds"); return System.nanoTime() - held > OBSERVE_MS * 1_000_000L; }));

            assertTrue(player.seek(3L * FRAME_MS));
            assertTrue(player.resume());
            assertTrue(this.await(() -> screen.number() >= FRAMES - 4), () -> "back past the first it goes on from the last, " + screen);
            assertTrue(player.speed(1f));
            assertTrue(this.await(() -> { final int number = screen.number(); return number >= 0 && number < 5; }), () -> "past the last it goes on from the first, " + screen);
            assertTrue(player.playing());
            screen.kept(preload);
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A clock of the host runs it both ways, holds it and moves it")
    void hostClock(final boolean preload) throws Exception {
        mode(preload);
        this.keep(this.animation.toUri());
        final Timeline clock = new Timeline(1_800L, -1f, false);
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.tolerance(200L);
            screen.player.clock(clock);
            screen.player.start();
            assertTrue(this.await(() -> screen.player.playing() && clock.timeMs() < 1_400L && screen.near(clock)), screen::toString);
            // A HOST THAT STALLS LETS THE CLOCK RUN PAST THE END, SO IT GOES BACK UNTIL BOTH ARE SEEN TOGETHER
            clock.run(1f);
            clock.move(600L);
            assertTrue(this.await(() -> {
                if (clock.timeMs() > LENGTH_MS) clock.move(600L);
                return clock.timeMs() > 900L && screen.near(clock);
            }), screen::toString);
            clock.run(0f);
            for (final long at: new long[] { 1_500L, 300L }) {
                clock.move(at);
                assertTrue(this.await(() -> screen.player.paused() && screen.near(clock)), () -> "held at " + at + " " + screen);
            }
            screen.kept(preload);
        }
    }

    @Test
    @DisplayName("The budget of textures counts the bytes of the blocks, a quarter of the pixels")
    void texturesBudget() throws Exception {
        // 10 MiB IN BGRA AND 2.5 IN BC7
        WaterMediaConfig.player.tx.texturesBudget = 3;
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused));
            assertNull(field(screen.player, "texTimeline"), "the original streams");
            assertTrue(this.await(TxTextureCacheTest::idle));
        }
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused));
            screen.kept(true);
        }
    }

    @Test
    @DisplayName("A still is kept too")
    void still() throws Exception {
        final URI uri = write(this.folder.resolve("still.gif"), 1_024, 1).toUri();
        this.keep(uri);
        try (final Screen screen = new Screen(uri)) {
            screen.player.start();
            screen.shows(0, Status.PLAYING);
            assertEquals(PixelFormat.BC7, screen.gfx.format());
        }
    }

    @Test
    @DisplayName("Nothing is kept nor read with a smaller LOD, no-store, the cache off, an engine without blocks or a file over the budget")
    void leftOut() throws Exception {
        final byte[] body = Files.readAllBytes(this.animation);
        try (final LocalHttp server = LocalHttp.start("/a.gif", exchange -> {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            LocalHttp.respond(exchange, "image/gif", body, 0);
        })) { this.showsOriginal(server.uri("/a.gif"), null, true); }
        final URI uri = this.animation.toUri();
        this.showsOriginal(uri, LodLevel.NEAR, true);
        this.showsOriginal(uri, null, false);
        WaterMediaConfig.player.cacheBudget = 1;
        this.showsOriginal(uri, null, true);
        WaterMediaConfig.player.cacheBudget = this.budget;
        WaterMediaConfig.player.tx.cache = false;
        this.showsOriginal(uri, null, true);
        assertEquals(0L, this.files());

        // NOR IS WHAT IS KEPT READ
        WaterMediaConfig.player.tx.cache = true;
        this.keep(uri);
        this.showsOriginal(uri, LodLevel.NEAR, true);
        this.showsOriginal(uri, null, false);
        WaterMediaConfig.player.tx.cache = false;
        this.showsOriginal(uri, null, true);
    }

    @ParameterizedTest(name = "backwards: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("Another LOD while it streams goes on with the original from the same frame, held as it was")
    void otherLod(final boolean backwards) throws Exception {
        mode(false);
        this.keep(this.animation.toUri());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            if (backwards) screen.player.speed(-1f);
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused), screen::toString);
            assertTrue(screen.player.seek(20L * FRAME_MS + 5L));
            screen.shows(20);
            screen.kept(false);
            screen.player.lod(LodLevel.NEAR);
            assertTrue(this.await(() -> screen.gfx.format() == PixelFormat.BGRA && screen.gfx.width() == SIDE / 2), screen::toString);
            screen.shows(20);
            assertTrue(screen.player.nextFrame());
            screen.shows(21);
            assertTrue(screen.player.resume());
            assertTrue(this.await(() -> screen.number() == (backwards ? 18 : 24)), screen::toString);
        }
        assertEquals(1L, this.files(), "the textures are fine and stay");
    }

    @Test
    @DisplayName("Another scale while it streams goes on with the textures kept at that size")
    void otherScale() throws Exception {
        mode(false);
        final URI uri = write(this.folder.resolve("wide.gif"), SIDE * 2, FRAMES).toUri();
        this.keep(uri);
        try (final Screen screen = new Screen(uri)) {
            screen.player.scale(SIDE, SIDE);
            screen.player.startPaused();
            screen.shows(0);
            assertEquals(PixelFormat.BGRA, screen.gfx.format(), "this size is not kept yet");
            assertTrue(this.await(TxTextureCacheTest::idle));
        }
        try (final Screen screen = new Screen(uri)) {
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused));
            assertTrue(screen.player.seek(20L * FRAME_MS + 5L));
            screen.shows(20);
            screen.player.scale(SIDE, SIDE);
            assertTrue(this.await(() -> screen.gfx.width() == SIDE), screen::toString);
            screen.shows(20);
            screen.kept(false);
        }
    }

    @Test
    @DisplayName("An engine that refuses the textures gets the original, once, and they stay for another one")
    void refused() throws Exception {
        this.keep(this.animation.toUri());
        final AtomicBoolean refused = new AtomicBoolean();
        try (final Screen screen = new Screen(this.animation.toUri())) {
            // WITHOUT A FORMAT TO CHECK THEM AGAINST THE ENGINE TAKES NO SET OF TEXTURES
            screen.player.onStatus((player, previous, current) -> {
                if (current != Status.BUFFERING || !refused.compareAndSet(false, true)) return;
                try { reflected(GLEngine.class, "req").set(screen.gfx, null); }
                catch (final ReflectiveOperationException e) { throw new AssertionError(e); }
            });
            screen.player.startPaused();
            screen.shows(0);
            assertTrue(refused.get());
            assertEquals(PixelFormat.BGRA, screen.gfx.format());
        }
        assertEquals(1L, this.files());
    }

    @Test
    @DisplayName("A file that does not open is dropped, the original shows and it is made again")
    void brokenFile() throws Exception {
        this.keep(this.animation.toUri());
        final Path file = this.file();
        final byte[] bytes = Files.readAllBytes(file);
        // THE CODEC OF THE HEADER, WHERE BC3 TAKES THE SAME BYTES AS BC7
        bytes[128] = 77;
        Files.write(file, bytes);
        this.keep(this.animation.toUri());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            screen.shows(0);
            screen.kept(true);
        }
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A file that breaks once open is dropped and the original shows instead, without an error")
    void breaksWhileItLoads(final boolean preload) throws Exception {
        mode(preload);
        this.keep(this.animation.toUri());
        final Path file = this.file();
        final AtomicBoolean cut = new AtomicBoolean();
        final List<Status> heard = new ArrayList<>();
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.onStatus((player, previous, current) -> {
                synchronized (heard) { heard.add(current); }
                if (current == Status.BUFFERING && cut.compareAndSet(false, true)) truncate(file);
            });
            screen.player.start();
            assertTrue(this.await(() -> screen.player.playing() && screen.number() >= 2), screen::toString);
            assertEquals(PixelFormat.BGRA, screen.gfx.format());
            assertTrue(cut.get());
            assertNull(screen.player.exception());
            assertNotNull(field(screen.player, "making"), "it is made again");
            assertTrue(this.await(TxTextureCacheTest::idle));
            assertTrue(this.await(() -> screen.number() >= 5));
        }
        synchronized (heard) { assertFalse(heard.contains(Status.ERROR), heard::toString); }
        assertEquals(1L, this.files());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            screen.shows(0);
            screen.kept(preload);
        }
    }

    @ParameterizedTest(name = "backwards: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("A file that breaks while it streams goes on with the original from where it was")
    void breaksWhileItPlays(final boolean backwards) throws Exception {
        mode(false);
        this.keep(this.animation.toUri());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused));
            assertTrue(screen.player.seek(30L * FRAME_MS + 5L));
            screen.shows(30);
            screen.kept(false);
            truncate(this.file());
            if (backwards) assertTrue(screen.player.speed(-1f));
            assertTrue(screen.player.seek(20L * FRAME_MS + 5L));
            assertTrue(this.await(() -> screen.gfx.format() == PixelFormat.BGRA), screen::toString);
            assertTrue(this.await(screen.player::paused), screen::toString);
            assertNull(screen.player.exception());
            screen.shows(20);
            assertTrue(screen.player.resume());
            assertTrue(this.await(() -> screen.number() == (backwards ? 17 : 23)), screen::toString);
        }
    }

    @Test
    @DisplayName("A file that breaks between two frames goes on with the original from the frame shown")
    void breaksBetweenFrames() throws Exception {
        mode(false);
        this.keep(this.animation.toUri());
        try (final Screen screen = new Screen(this.animation.toUri())) {
            screen.player.startPaused();
            assertTrue(this.await(screen.player::paused));
            assertTrue(screen.player.seek(20L * FRAME_MS + 5L));
            screen.shows(20);
            truncate(this.file());
            assertTrue(screen.player.nextFrame());
            assertTrue(this.await(() -> screen.gfx.format() == PixelFormat.BGRA), screen::toString);
            screen.shows(20);
            assertNull(screen.player.exception());
        }
    }

    @Test
    @DisplayName("Released while it encodes it does not wait, and leaves no file, job or open textures")
    void release() throws Exception {
        final URI uri = write(this.folder.resolve("large.gif"), 1_024, 24).toUri();
        final Screen screen = new Screen(uri);
        screen.player.start();
        assertTrue(this.await(() -> this.parts() == 1L), "it is being made");
        final long started = System.nanoTime();
        screen.player.release();
        final long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        this.pump();
        assertTrue(tookMs < 1_000L, "it took " + tookMs + " ms");
        assertEquals(Map.of(), staticField("JOBS"), "nobody wants it");
        assertTrue(this.await(TxTextureCacheTest::idle));
        assertEquals(0L, this.parts());
        assertEquals(0L, this.files());

        // stop() DOES NOT WANT IT EITHER, AND A RESTART GOES ON WITH IT
        final Screen again = new Screen(uri);
        again.player.start();
        assertTrue(this.await(() -> this.parts() == 1L));
        final Object job = ((Map<?, ?>) staticField("JOBS")).values().iterator().next();
        assertTrue(again.player.start());
        assertTrue(this.await(() -> again.player.playing()));
        assertTrue(((Map<?, ?>) staticField("JOBS")).isEmpty() || ((Map<?, ?>) staticField("JOBS")).containsValue(job), "the restart keeps the job");
        assertEquals(false, field(job, "cancelled"));
        again.player.stop();
        assertEquals(Map.of(), staticField("JOBS"));
        again.close();
    }

    @ParameterizedTest(name = "frame textures: {0}")
    @ValueSource(booleans = { false, true })
    @DisplayName("Released while it plays the textures, their file closes and nothing of them stays")
    void releaseKept(final boolean preload) throws Exception {
        mode(preload);
        this.keep(this.animation.toUri());
        for (final float speed: new float[] { 1f, -1f }) {
            final Screen screen = new Screen(this.animation.toUri());
            screen.player.repeat(true);
            screen.player.speed(speed);
            screen.player.start();
            assertTrue(this.await(() -> screen.player.playing() && screen.number() > 1), screen::toString);
            screen.kept(preload);
            final Object kept = field(screen.player, "kept");
            screen.close();
            assertFalse(((FileChannel) field(kept, "file")).isOpen(), "the file closes");
            for (final String pool: new String[] { "spares", "inFlight", "prefetchQueue" }) assertTrue(((Collection<?>) field(screen.player, pool)).isEmpty(), pool);
            assertEquals(0L, screen.gfx.texture());
        }
    }

    // UTILITY
    private static String turn(final int step) { return step < 0 ? "back" : "forward"; }

    private static void mode(final boolean preload) { WaterMediaConfig.player.tx.texturesBudget = preload ? 32 : 0; }

    private static Path write(final Path file, final int side, final int frames) throws IOException {
        try (final GifMuxer muxer = new GifMuxer(Files.newOutputStream(file), null)) {
            muxer.video(side, side, 1_000f / FRAME_MS);
            for (int f = 0; f < frames; f++) {
                final ByteBuffer pixels = ByteBuffer.allocate(side * side);
                for (int i = 0; i < pixels.capacity(); i++) pixels.put(i, (byte) (f * LEVEL));
                muxer.frame(new Frame(pixels, side, side, PixelFormat.GRAY, 8, Colorimetry.SRGB, (long) f * FRAME_MS, FRAME_MS));
            }
        }
        return file;
    }

    // PLAYS THE ORIGINAL UNTIL ITS TEXTURES ARE KEPT
    private void keep(final URI uri) throws Exception {
        try (final Screen screen = new Screen(uri)) {
            screen.player.startPaused();
            screen.shows(0);
            assertEquals(PixelFormat.BGRA, screen.gfx.format(), "the original comes first");
            final Object making = field(screen.player, "making");
            assertNotNull(making, "it is being made");
            assertTrue(this.await(TxTextureCacheTest::idle));
            assertNull(field(field(making, "job"), "source"), "the player holds the file no longer");
        }
        assertEquals(1L, this.files());
    }

    private void showsOriginal(final URI uri, final LodLevel lod, final boolean blocks) throws Exception {
        try (final Screen screen = new Screen(uri)) {
            if (!blocks) for (final String name: new String[] { "s3tc", "bptc" }) reflected(GLEngine.class, name).set(screen.gfx, false);
            if (lod != null) screen.player.lod(lod);
            screen.player.startPaused();
            screen.shows(0);
            assertEquals(PixelFormat.BGRA, screen.gfx.format());
            assertNull(field(screen.player, "making"), "nothing is made");
            assertTrue(idle());
        }
    }

    private static void truncate(final Path file) {
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.truncate(200L); }
        catch (final IOException e) { throw new AssertionError("the file cannot be cut", e); }
    }

    private void pump() { for (Runnable task; (task = this.tasks.poll()) != null;) task.run(); }

    // THIS THREAD IS THE RENDER ONE, SO WAITING KEEPS DRAWING
    private boolean await(final BooleanSupplier condition) {
        return PlayerWait.awaitCondition(() -> {
            this.pump();
            return condition.getAsBoolean();
        }, TIMEOUT_MS);
    }

    private static boolean idle() {
        final ThreadPoolExecutor encoder = (ThreadPoolExecutor) staticField("ENCODER");
        return ((Map<?, ?>) staticField("JOBS")).isEmpty() && encoder.getActiveCount() == 0 && encoder.getQueue().isEmpty();
    }

    private Path file() throws IOException {
        try (final var files = Files.list(this.cache)) { return files.filter(file -> file.toString().endsWith(".tmp")).findFirst().orElseThrow(); }
    }

    private long files() throws IOException { try (final var files = Files.list(this.cache)) { return files.filter(file -> file.toString().endsWith(".tmp")).count(); } }

    private long parts() {
        try (final var files = Files.list(this.cache)) { return files.filter(file -> file.toString().endsWith(".part")).count(); }
        catch (final IOException e) { throw new AssertionError(e); }
    }

    private static Object staticField(final String name) {
        try { return reflected(TextureCache.class, name).get(null); }
        catch (final ReflectiveOperationException e) { throw new AssertionError(name, e); }
    }

    private static Object field(final Object owner, final String name) {
        try { return reflected(owner.getClass(), name).get(owner); }
        catch (final ReflectiveOperationException e) { throw new AssertionError(name, e); }
    }

    private static Field reflected(final Class<?> type, final String name) throws NoSuchFieldException {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    // NESTED TYPES
    // A PLAYER ON AN ENGINE WHOSE RENDER THREAD IS THE ONE OF THE TEST
    private final class Screen implements AutoCloseable {
        private final GLEngine gfx = new GLEngine(Thread.currentThread(), TxTextureCacheTest.this.tasks::add);
        private final TxMediaPlayer player;

        private Screen(final URI uri) {
            final MRL mrl = PlayerAPI.mrl(uri);
            assertTrue(mrl.await(TIMEOUT_MS), "the MRL resolves");
            this.player = new TxMediaPlayer(mrl, 0, this.gfx);
        }

        // THE NUMBER OF THE FRAME ON SCREEN, OR -1 WITHOUT ONE
        private int number() {
            final int name = (int) this.player.texture();
            if (name == 0 || this.gfx.width() == 0) return -1;
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, name);
            final int width = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH), height = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            final ByteBuffer pixels = BufferUtils.createByteBuffer(Math.max(1, width * height) * 4);
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            return Math.round((pixels.get(pixels.capacity() / 2) & 0xFF) / (float) LEVEL);
        }

        private void shows(final int number) { this.shows(number, Status.PAUSED); }

        private void shows(final int number, final Status status) {
            assertTrue(TxTextureCacheTest.this.await(() -> this.player.status() == status && this.number() == number), () -> "it must show " + number + ", not " + this);
        }

        private boolean near(final Timeline clock) { return Math.abs(this.number() * FRAME_MS + FRAME_MS / 2 - clock.timeMs()) <= FRAME_MS * 3; }

        // WHETHER IT PLAYS THE TEXTURES IT FOUND, IN THE MODE UNDER TEST
        private void kept(final boolean preload) {
            assertNotNull(field(this.player, "kept"), "it plays the kept textures");
            assertEquals(PixelFormat.BC7, this.gfx.format());
            assertEquals(preload, field(this.player, "texTimeline") != null, "the mode under test");
            assertEquals(false, field(this.player, "original"), "it never left them");
        }

        @Override
        public String toString() { return this.number() + " at " + this.player.time() + " " + this.player.status() + " " + this.gfx.format() + " " + this.player.exception(); }

        @Override
        public void close() {
            this.player.release();
            TxTextureCacheTest.this.pump();
        }
    }
}
