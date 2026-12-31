package org.watermedia.api.player;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GLCapabilities;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.Colorimetry.Matrix;
import org.watermedia.api.util.Colorimetry.Transfer;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.BcBlocks;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.YuvFrames;

import java.awt.GraphicsEnvironment;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/** Verifies {@link GLEngine} plane layouts, colorimetry, block-compressed textures, the synchronous and render-thread upload pipelines and the shared programs on a real OpenGL 3.2 core context; skips without a display or a context. */
@DisplayName("GLEngine")
public class GLEngineTest {

    // STANDARD LUMA WEIGHTS (KR, KB), WRITTEN OUT SO A WRONG MATRIX CONSTANT CANNOT HIDE BEHIND THE SAME CONSTANT HERE
    private static final double[] BT601 = { 0.299, 0.114 };
    private static final double[] BT709 = { 0.2126, 0.0722 };
    private static final double[] BT2020 = { 0.2627, 0.0593 };

    private static final long PRODUCER_TIMEOUT_MS = 5_000L;

    private static boolean initialized;
    private static long window = NULL;

    // INTERNAL API

    @BeforeAll
    static void context() {
        assumeTrue(!GraphicsEnvironment.isHeadless(), "No display, skipping the OpenGL uploads");
        MediaBootstrap.client();
        // MACOS REFUSES GLFW OUTSIDE THE MAIN THREAD WITH AN EXCEPTION, WHICH ALSO MEANS "NO CONTEXT HERE"
        try { initialized = glfwInit(); }
        catch (final IllegalStateException offMainThread) { initialized = false; }
        assumeTrue(initialized, "GLFW could not initialize, skipping");
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 2);
        window = glfwCreateWindow(16, 16, "GLEngineTest", NULL, NULL);
        assumeTrue(window != NULL, "No OpenGL 3.2 core context, skipping");
        glfwMakeContextCurrent(window);
        GL.createCapabilities();
    }

    @AfterAll
    static void destroy() {
        if (window != NULL) {
            glfwMakeContextCurrent(NULL);
            glfwDestroyWindow(window);
        }
        if (initialized) glfwTerminate();
    }

    // UTILITY

    // READS A PRIVATE FIELD OF AN ENGINE OR ITS KIT: THE RING AND THE SHARED PROGRAMS ARE NOT PART OF THE API
    private static Object field(final Object owner, final String member) {
        try {
            final Field field = owner.getClass().getDeclaredField(member);
            field.setAccessible(true);
            return field.get(owner);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(owner.getClass().getSimpleName() + " has no field " + member, e);
        }
    }

    // WHETHER THE CONTEXT CAN BACK THE ENGINE'S PERSISTENT-MAPPED PRODUCER RING
    private static boolean ringCapable() {
        final GLCapabilities caps = GL.getCapabilities();
        return caps.GL_ARB_buffer_storage || caps.OpenGL44;
    }

    // RUNS EVERY TASK THE ENGINE QUEUED FOR THE RENDER THREAD, INCLUDING THE ONES QUEUED WHILE PUMPING
    private static void pump(final Queue<Runnable> tasks) {
        for (Runnable task = tasks.poll(); task != null; task = tasks.poll()) task.run();
    }

    // 8-BIT LIMITED-RANGE GRAY AS ANY MATRIX SHOWS IT (NEUTRAL CHROMA)
    private static int gray(final int luma) {
        return YuvFrames.rgb(BT601[0], BT601[1], false, 8, luma, 128, 128)[0];
    }

    // AN OPAQUE RGBA EXPECTATION FOR A CONVERTED rgb COLOR
    private static int[] opaque(final int[] rgb) {
        return new int[] { rgb[0], rgb[1], rgb[2], 255 };
    }

    // A 2x2 BGRA FRAME WHOSE EVERY BYTE IS shade
    private static ByteBuffer bgra(final int shade) {
        return YuvFrames.plane(0, 8, 2, (row, col) -> shade);
    }

    // A 2x2 YUV444P FRAME OF ONE UNIFORM YCbCr SAMPLE
    private static ByteBuffer[] uniform(final int y, final int cb, final int cr) {
        return new ByteBuffer[] {
                YuvFrames.plane(0, 2, 2, (row, col) -> y),
                YuvFrames.plane(0, 2, 2, (row, col) -> cb),
                YuvFrames.plane(0, 2, 2, (row, col) -> cr) };
    }

    // A 2x2 10-BIT YUV420P GRAY: LUMA code, NEUTRAL CHROMA
    private static ByteBuffer[] gray10(final int code) {
        return new ByteBuffer[] {
                YuvFrames.plane16(2, 2, (row, col) -> code),
                YuvFrames.plane16(1, 1, (row, col) -> 512),
                YuvFrames.plane16(1, 1, (row, col) -> 512) };
    }

    // LINEAR FILTERING OF A ROW OF TEXELS AT A TEXEL COORDINATE, CLAMPED TO THE EDGES LIKE GL_CLAMP_TO_EDGE
    private static double bilinear(final int[] texels, final double at) {
        final double t = Math.max(0.0, Math.min(texels.length - 1.0, at - 0.5));
        final int first = (int) Math.floor(t);
        final int second = Math.min(first + 1, texels.length - 1);
        return texels[first] + (texels[second] - texels[first]) * (t - first);
    }

    // CONVERTS ONE TIGHT FRAME ON A FRESH ENGINE (null COLOR = THE UNTAGGED GUESS) AND READS ITS RGBA BACK
    private static ByteBuffer convert(final PixelFormat format, final int width, final int height, final int bits,
                                      final Colorimetry color, final ByteBuffer[] planes) {
        final GLEngine engine = PlayerAPI.glEngine(null, null);
        try {
            assertTrue(color == null ? engine.format(format, width, height, bits) : engine.format(format, width, height, bits, color),
                    "the engine takes " + format + " " + width + "x" + height + " at " + bits + " bits");
            engine.upload(planes, new int[planes.length]);
            return pixels(engine, width, height);
        } finally {
            engine.release();
        }
    }

    // THE BLOCKS OF A LAYOUT OVER A width x height PICTURE. EVERY BIT PATTERN IS A BC1 AND A BC3 BLOCK, AND BC7 TAKES THE THREE MODES THE
    // REFERENCE DECODES
    private static ByteBuffer blocks(final PixelFormat format, final int width, final int height, final int seed) {
        final byte[] bytes = new byte[(int) format.frameBytes(width, height, 8)];
        new Random(seed).nextBytes(bytes);
        if (format == PixelFormat.BC7) for (int b = 0; b < bytes.length; b += 16) {
            final int mode = 4 + b / 16 % 3;
            bytes[b] = (byte) (bytes[b] & -(2 << mode) | 1 << mode);
        }
        return BufferUtils.createByteBuffer(bytes.length).put(0, bytes);
    }

    // MATCHES THE TEXTURE, WHICH HAS THE REAL SIZE OF THE PICTURE, WITH THE SOFTWARE DECODE OF ITS BLOCKS. DRIVERS ROUND THE STEPS OF BC1 AND BC3 THEIR OWN WAY
    private static void assertBlocks(final GLEngine engine, final ByteBuffer blocks, final PixelFormat format, final int width, final int height, final String what) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, (int) engine.texture());
        assertEquals(width + "x" + height, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH) + "x" + GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT), what + ": size");
        assertEquals(GL11.GL_TRUE, GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL13.GL_TEXTURE_COMPRESSED), what + ": the texture stays compressed");
        final int stride = (width + 3) / 4 * 4, tolerance = format == PixelFormat.BC7 ? 0 : 4;
        final byte[] expected = BcBlocks.decode(blocks, format, stride, (height + 3) / 4 * 4);
        final ByteBuffer actual = pixels(engine, width, height);
        for (int i = 0; i < width * height * 4; i++) {
            final int wanted = expected[(i / 4 / width * stride + i / 4 % width) * 4 + i % 4] & 0xFF;
            assertEquals(wanted, actual.get(i) & 0xFF, tolerance, what + ": " + format + " pixel " + i / 4 % width + "," + i / 4 / width + " channel " + i % 4);
        }
    }

    // SKIPS A LAYOUT THE CONTEXT DOES NOT HAVE
    private static void assumeBlocks(final PixelFormat format) {
        final GLCapabilities caps = GL.getCapabilities();
        assumeTrue(format == PixelFormat.BC7 ? caps.OpenGL42 || caps.GL_ARB_texture_compression_bptc : caps.GL_EXT_texture_compression_s3tc, "the context has no " + format);
    }

    // READS THE ENGINE'S RGBA TEXTURE BACK, ROW 0 FIRST
    private static ByteBuffer pixels(final GLEngine engine, final int width, final int height) {
        final ByteBuffer out = BufferUtils.createByteBuffer(width * height * 4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, (int) engine.texture());
        GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, out);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        return out;
    }

    // NESTED TYPES

    @Nested
    @DisplayName("Plane layouts")
    class Layouts {

        @Test
        @DisplayName("An odd-width YUV420P frame keeps its last chroma column, with padded planes ending on a tight row")
        void oddWidthKeepsLastChromaColumn() {
            final int w = 853;
            final int h = 3;
            final int cw = 427; // FFMPEG ROUNDS 4:2:0 CHROMA UP: A 853x3 FRAME CARRIES 427x2 CHROMA SAMPLES
            final int ch = 2;
            // Y AND U ROWS ARE PADDED BUT EACH PLANE STOPS RIGHT AFTER ITS LAST ROW; U MARKS ONLY ITS LAST COLUMN (STRONG BLUE)
            final ByteBuffer y = YuvFrames.plane(864, w, h, (row, col) -> 128);
            final ByteBuffer u = YuvFrames.plane(448, cw, ch, (row, col) -> col == cw - 1 ? 255 : 128);
            final ByteBuffer v = YuvFrames.plane(0, cw, ch, (row, col) -> 128);
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.YUV420P, w, h, 8), "the engine takes an odd-width YUV420P layout");
                engine.upload(new ByteBuffer[] { y, u, v }, new int[] { 864, 448, 0 });
                final ByteBuffer rgba = pixels(engine, w, h);
                final int first = rgba.get(2) & 0xFF;
                final int middle = rgba.get(400 * 4 + 2) & 0xFF;
                final int last = rgba.get((w - 1) * 4 + 2) & 0xFF;
                assertTrue(Math.abs(first - gray(128)) <= 2, "the minimum-size planes were accepted and converted: " + first);
                assertTrue(Math.abs(middle - first) <= 2, "neutral chroma stays neutral: " + first + " vs " + middle);
                assertTrue(last > first + 80, "the last pixel samples the last chroma column: blue " + last + " vs " + first);
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("An odd-width YUYV frame gives every pixel the luma of its own pair")
        void oddWidthPackedLuma() {
            // FIVE PIXELS ARE THREE [Y0 U Y1 V] GROUPS; THE LAST Y1 IS PADDING NO PIXEL SHOWS
            final int[] luma = { 50, 100, 150, 200, 250 };
            final ByteBuffer yuyv = YuvFrames.plane(0, 12, 1, (row, col) -> col % 2 == 1 ? 128 : col / 2 < luma.length ? luma[col / 2] : 0);
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.YUYV, 5, 1, 8), "the engine takes an odd-width YUYV layout");
                engine.upload(new ByteBuffer[] { yuyv }, new int[] { 0 });
                final ByteBuffer rgba = pixels(engine, 5, 1);
                for (int x = 0; x < luma.length; x++)
                    assertTrue(Math.abs((rgba.get(x * 4) & 0xFF) - gray(luma[x])) <= 2, "pixel " + x + " shows " + (rgba.get(x * 4) & 0xFF));
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("An RGB stride that is not a whole number of texels lands every row in place")
        void raggedRgbStride() {
            // 5 RGB PIXELS ARE 15 BYTES; A 16-BYTE STRIDE CANNOT BE A WHOLE ROW LENGTH IN TEXELS
            final ByteBuffer rgb = YuvFrames.plane(16, 15, 2, (row, col) -> row * 100 + col + 1);
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.RGB, 5, 2, 8), "the engine takes an RGB layout");
                engine.upload(new ByteBuffer[] { rgb }, new int[] { 16 });
                final ByteBuffer rgba = pixels(engine, 5, 2);
                for (int row = 0; row < 2; row++) {
                    for (int col = 0; col < 5; col++) {
                        for (int c = 0; c < 3; c++)
                            assertEquals(row * 100 + col * 3 + c + 1, rgba.get((row * 5 + col) * 4 + c) & 0xFF, "row " + row + " pixel " + col);
                    }
                }
            } finally {
                engine.release();
            }
        }
    }

    @Nested
    @DisplayName("Colorimetry")
    class ColorConversion {

        @Test
        @DisplayName("Gray frames stay full range unless tagged otherwise")
        void grayIsFullRangeUnlessTagged() {
            // THE LIMITED-RANGE BLACK AND WHITE CODES: KEPT AS THEY ARE IN FULL RANGE, EXPANDED TO 0 AND 255 IN LIMITED RANGE
            final ByteBuffer gray = YuvFrames.plane(0, 2, 1, (row, col) -> col == 0 ? 16 : 235);
            final ByteBuffer untagged = convert(PixelFormat.GRAY, 2, 1, 8, null, new ByteBuffer[] { gray });
            assertEquals(16, untagged.get(0) & 0xFF, "an untagged gray keeps its black level");
            assertEquals(235, untagged.get(4) & 0xFF, "an untagged gray keeps its near white");
            final Colorimetry limited = new Colorimetry(Matrix.BT601, false, true, false, Transfer.SDR, false);
            final ByteBuffer tagged = convert(PixelFormat.GRAY, 2, 1, 8, limited, new ByteBuffer[] { gray });
            assertEquals(0, tagged.get(0) & 0xFF, "a gray tagged limited expands its black level to 0");
            assertEquals(255, tagged.get(4) & 0xFF, "a gray tagged limited expands its white level to 255");
        }

        @Test
        @DisplayName("Each matrix and range converts like the BT.601, BT.709 and BT.2020 formulas")
        void matricesAndRanges() {
            record Case(Matrix matrix, boolean full, double[] weights) {}
            final Case[] cases = {
                    new Case(Matrix.BT601, false, BT601), new Case(Matrix.BT709, false, BT709),
                    new Case(Matrix.BT2020, false, BT2020), new Case(Matrix.BT709, true, BT709)
            };
            for (final Case c: cases) {
                final Colorimetry color = new Colorimetry(c.matrix(), c.full(), true, false, Transfer.SDR, false);
                final ByteBuffer rgba = convert(PixelFormat.YUV444P, 2, 2, 8, color, uniform(120, 90, 200));
                final int[] expected = YuvFrames.rgb(c.weights()[0], c.weights()[1], c.full(), 8, 120, 90, 200);
                YuvFrames.assertUniform(rgba, opaque(expected), 3, c.matrix() + (c.full() ? " full" : " limited"));
            }
        }

        @Test
        @DisplayName("Subsampled chroma sits centered or co-sited with the first luma column and row")
        void chromaSiting() {
            // ONE STRONG-BLUE CHROMA SAMPLE NEXT TO A ZERO ONE: THE BLUE OF EACH PIXEL REVEALS WHERE ITS CHROMA WAS SAMPLED
            final int[] samples = { 255, 0 };
            for (final boolean cosited: new boolean[] { false, true }) {
                final Colorimetry horizontal = new Colorimetry(Matrix.BT601, false, cosited, false, Transfer.SDR, false);
                final ByteBuffer wide = convert(PixelFormat.YUV420P, 4, 2, 8, horizontal, new ByteBuffer[] {
                        YuvFrames.plane(0, 4, 2, (row, col) -> 128),
                        YuvFrames.plane(0, 2, 1, (row, col) -> samples[col]),
                        YuvFrames.plane(0, 2, 1, (row, col) -> 128) });
                final Colorimetry vertical = new Colorimetry(Matrix.BT601, false, false, cosited, Transfer.SDR, false);
                final ByteBuffer tall = convert(PixelFormat.YUV420P, 2, 4, 8, vertical, new ByteBuffer[] {
                        YuvFrames.plane(0, 2, 4, (row, col) -> 128),
                        YuvFrames.plane(0, 1, 2, (row, col) -> samples[row]),
                        YuvFrames.plane(0, 1, 2, (row, col) -> 128) });
                for (int i = 0; i < 4; i++) {
                    // CHROMA TEXEL COORDINATE OF LUMA PIXEL i: (i + 0.5) / 2 CENTERED, i / 2 + 0.5 CO-SITED
                    final double at = cosited ? i / 2.0 + 0.5 : (i + 0.5) / 2.0;
                    final int blue = YuvFrames.rgb(BT601[0], BT601[1], false, 8, 128, (int) Math.round(bilinear(samples, at)), 128)[2];
                    final String siting = cosited ? "co-sited" : "centered";
                    assertTrue(Math.abs((wide.get(i * 4 + 2) & 0xFF) - blue) <= 3, siting + " column " + i + ": " + (wide.get(i * 4 + 2) & 0xFF) + " vs " + blue);
                    assertTrue(Math.abs((tall.get(i * 8 + 2) & 0xFF) - blue) <= 3, siting + " row " + i + ": " + (tall.get(i * 8 + 2) & 0xFF) + " vs " + blue);
                }
            }
        }

        @Test
        @DisplayName("PQ and HLG grays keep their SDR brightness below the knee and a 1000-nit peak lands on white")
        void hdrTransfers() {
            for (final int nits: new int[] { 100, 1_000 }) {
                final int code = (int) Math.round(64 + YuvFrames.pq(nits) * 876);
                final ByteBuffer rgba = convert(PixelFormat.YUV420P, 2, 2, 10, new Colorimetry(Matrix.BT2020, false, true, false, Transfer.PQ, true), gray10(code));
                final int shown = rgba.get(0) & 0xFF;
                if (nits == 1_000) assertTrue(shown >= 252, "PQ 1000 nits reaches white: " + shown);
                else assertTrue(Math.abs(shown - YuvFrames.hdrGray(nits)) <= 3, "PQ " + nits + " nits: " + shown + " vs " + YuvFrames.hdrGray(nits));
            }
            final int code = (int) Math.round(64 + 0.5 * 876);
            final ByteBuffer rgba = convert(PixelFormat.YUV420P, 2, 2, 10, new Colorimetry(Matrix.BT2020, false, true, false, Transfer.HLG, true), gray10(code));
            final int expected = YuvFrames.hdrGray(YuvFrames.hlgNits(0.5));
            assertTrue(Math.abs((rgba.get(0) & 0xFF) - expected) <= 3, "HLG half signal: " + (rgba.get(0) & 0xFF) + " vs " + expected);
        }

        @Test
        @DisplayName("BT.2020 primaries map to the same BT.709 color")
        void wideGamut() {
            // A BT.709 COLOR (LINEAR 0.5, 0.3, 0.2) RE-EXPRESSED IN BT.2020 PRIMARIES (BT.2087), ENCODED WITH GAMMA 2.4
            final double[] linear = { 0.5, 0.3, 0.2 };
            final double r = 0.6274 * linear[0] + 0.3293 * linear[1] + 0.0433 * linear[2];
            final double g = 0.0691 * linear[0] + 0.9195 * linear[1] + 0.0114 * linear[2];
            final double b = 0.0164 * linear[0] + 0.0880 * linear[1] + 0.8956 * linear[2];
            final int[] codes = YuvFrames.ycbcr(BT2020[0], BT2020[1], Math.pow(r, 1 / 2.4), Math.pow(g, 1 / 2.4), Math.pow(b, 1 / 2.4));
            final Colorimetry color = new Colorimetry(Matrix.BT2020, false, true, false, Transfer.SDR, true);
            final ByteBuffer rgba = convert(PixelFormat.YUV444P, 2, 2, 8, color, uniform(codes[0], codes[1], codes[2]));
            final int[] expected = new int[3];
            for (int c = 0; c < 3; c++) expected[c] = (int) Math.round(Math.pow(linear[c], 1 / 2.4) * 255);
            YuvFrames.assertUniform(rgba, opaque(expected), 3, "BT.2020 to BT.709");
        }
    }

    @Nested
    @DisplayName("Upload pipeline")
    class Pipeline {

        @Test
        @DisplayName("Without a render thread every upload shows its own frame at once, through the alternating PBOs too")
        void synchronousUploadsShowTheFrameJustUploaded() {
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.BGRA, 2, 2), "the engine takes a BGRA layout");
                // THE FIRST FRAME SPECIFIES THE TEXTURE; THE NEXT ONES STREAM THROUGH THE TWO PBOS IN TURN
                for (final int shade: new int[] { 40, 120, 200, 80 }) {
                    engine.upload(new ByteBuffer[] { bgra(shade) }, new int[] { 0 });
                    YuvFrames.assertUniform(pixels(engine, 2, 2), new int[] { shade, shade, shade, shade }, 0, "frame " + shade);
                }
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("An engine without a render thread never maps the producer ring it cannot use")
        void synchronousEngineMapsNoRing() {
            assumeTrue(ringCapable(), "the context cannot map a persistent ring");
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.BGRA, 2, 2), "the engine takes a BGRA layout");
                for (final int shade: new int[] { 40, 120 }) engine.upload(new ByteBuffer[] { bgra(shade) }, new int[] { 0 });
                assertEquals(0L, field(engine, "ringAddr"), "no ring is mapped");
                assertEquals(0, field(engine, "ringBufferId"), "no ring buffer exists");
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("A producer thread's frames reach the texture when the render thread drains, newest first, and release defers its GL work")
        void renderThreadPipeline() throws Exception {
            // THIS THREAD OWNS THE CONTEXT AND PLAYS THE RENDER LOOP: IT RUNS WHATEVER THE ENGINE QUEUED WHEN IT PUMPS
            final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
            final GLEngine engine = PlayerAPI.glEngine(Thread.currentThread(), tasks::add);
            final ExecutorService producer = Executors.newSingleThreadExecutor();
            try {
                assertTrue(producer.submit(() -> engine.format(PixelFormat.BGRA, 2, 2)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the producer's layout is accepted");
                assertEquals(0, engine.width(), "the layout waits for the render thread");
                pump(tasks);
                assertEquals(2, engine.width(), "the drained layout is published");
                producer.submit(() -> engine.upload(new ByteBuffer[] { bgra(40) }, new int[] { 0 })).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                assertEquals(0L, engine.texture(), "nothing is uploaded before the render thread drains");
                pump(tasks);
                YuvFrames.assertUniform(pixels(engine, 2, 2), new int[] { 40, 40, 40, 40 }, 0, "the first frame");

                // TWO FRAMES BEFORE ONE DRAIN: THE NEWEST WINS, THROUGH THE PRODUCER RING WHEN THE CONTEXT CAN MAP ONE
                producer.submit(() -> {
                    engine.upload(new ByteBuffer[] { bgra(120) }, new int[] { 0 });
                    engine.upload(new ByteBuffer[] { bgra(200) }, new int[] { 0 });
                }).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                pump(tasks);
                YuvFrames.assertUniform(pixels(engine, 2, 2), new int[] { 200, 200, 200, 200 }, 0, "the newest frame");
                assertEquals(ringCapable(), (long) field(engine, "ringAddr") != 0L, "the ring is mapped exactly when the context supports it");

                final int texture = (int) engine.texture();
                producer.submit(() -> engine.release()).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                assertEquals(0L, engine.texture(), "a released engine exposes no texture at once");
                assertTrue(GL11.glIsTexture(texture), "the GL teardown waits for the render thread");
                pump(tasks);
                assertFalse(GL11.glIsTexture(texture), "the drained teardown deleted the texture no unit binds");
            } finally {
                producer.shutdownNow();
                engine.release();
                pump(tasks);
            }
        }
    }

    @Nested
    @DisplayName("Block compression")
    class Blocks {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = PixelFormat.class, names = { "BC1", "BC3", "BC7" })
        @DisplayName("Streamed frames of any size show the pixels of their blocks, through the alternating PBOs too")
        void streamed(final PixelFormat format) {
            assumeBlocks(format);
            for (final int[] size: new int[][] { { 16, 8 }, { 37, 22 }, { 1, 1 }, { 5, 3 } }) {
                final GLEngine engine = PlayerAPI.glEngine(null, null);
                try {
                    assertTrue(engine.format(format, size[0], size[1]), "the engine takes " + format);
                    for (int f = 0; f < 4; f++) {
                        final ByteBuffer frame = blocks(format, size[0], size[1], f);
                        engine.upload(new ByteBuffer[] { frame }, new int[] { f % 2 == 0 ? 0 : (size[0] + 3) / 4 * format.blockBytes() });
                        assertBlocks(engine, frame, format, size[0], size[1], size[0] + "x" + size[1] + " frame " + f);
                    }
                    assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "no GL error");
                } finally {
                    engine.release();
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = PixelFormat.class, names = { "BC1", "BC3", "BC7" })
        @DisplayName("A preloaded set keeps one compressed texture per frame")
        void preloaded(final PixelFormat format) {
            assumeBlocks(format);
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(format, 37, 22), "the engine takes " + format);
                final ByteBuffer[] frames = new ByteBuffer[3];
                for (int f = 0; f < 3; f++) frames[f] = blocks(format, 37, 22, 10 + f);
                assertTrue(engine.preload(frames), "the set is taken");
                for (final int f: new int[] { 2, 0, 1 }) {
                    engine.frame(f);
                    assertBlocks(engine, frames[f], format, 37, 22, "frame " + f);
                }
                assertFalse(engine.preload(new ByteBuffer[] { ByteBuffer.allocateDirect(8) }), "a frame with missing blocks is refused");
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("A producer thread's blocks reach the texture through the ring, and its preloaded set one render task at a time")
        void renderThread() throws Exception {
            assumeBlocks(PixelFormat.BC7);
            final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
            final GLEngine here = PlayerAPI.glEngine(Thread.currentThread(), tasks::add);
            assertTrue(here.supports(PixelFormat.BC7), "one created on the render thread knows at once");
            here.release();
            final ExecutorService producer = Executors.newSingleThreadExecutor();
            final Thread render = Thread.currentThread();
            final GLEngine engine = producer.submit(() -> PlayerAPI.glEngine(render, tasks::add)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try {
                assertFalse(engine.supports(PixelFormat.BC7), "nothing is known before the render thread answers");
                assertFalse(producer.submit(() -> engine.format(PixelFormat.BC7, 37, 22)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS), "so the layout is refused");
                pump(tasks);
                assertTrue(engine.supports(PixelFormat.BC7), "the context answered");
                assertFalse(engine.supports(PixelFormat.BC7, 16), "blocks have no other depth");
                assertTrue(producer.submit(() -> engine.format(PixelFormat.BC7, 37, 22)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS), "and the layout is taken");
                for (int f = 0; f < 3; f++) {
                    final ByteBuffer frame = blocks(PixelFormat.BC7, 37, 22, f);
                    producer.submit(() -> engine.upload(new ByteBuffer[] { frame }, new int[] { 0 })).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    pump(tasks);
                    assertBlocks(engine, frame, PixelFormat.BC7, 37, 22, "frame " + f);
                }
                assertEquals(ringCapable(), (long) field(engine, "ringAddr") != 0L, "the ring carries blocks too");

                final ByteBuffer[] set = { blocks(PixelFormat.BC7, 37, 22, 7), blocks(PixelFormat.BC7, 37, 22, 8) };
                assertTrue(producer.submit(() -> engine.preload(set)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the set is taken");
                pump(tasks);
                engine.frame(1);
                assertBlocks(engine, set[1], PixelFormat.BC7, 37, 22, "the preloaded frame");
            } finally {
                producer.shutdownNow();
                engine.release();
                pump(tasks);
            }
        }

        @Test
        @DisplayName("An engine changes between BGRA, blocks and a converted layout of the same size, each with its own storage")
        void formatChanges() {
            assumeBlocks(PixelFormat.BC1);
            final Colorimetry color = new Colorimetry(Matrix.BT601, false, true, false, Transfer.SDR, false);
            final int[] converted = opaque(YuvFrames.rgb(BT601[0], BT601[1], false, 8, 120, 90, 200));
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                for (int round = 0; round < 2; round++) {
                    assertTrue(engine.format(PixelFormat.BGRA, 2, 2), "BGRA");
                    engine.upload(new ByteBuffer[] { bgra(40 + round) }, new int[] { 0 });
                    YuvFrames.assertUniform(pixels(engine, 2, 2), new int[] { 40 + round, 40 + round, 40 + round, 40 + round }, 0, "BGRA of round " + round);
                    assertTrue(engine.format(PixelFormat.YUV444P, 2, 2, 8, color), "YUV444P");
                    engine.upload(uniform(120, 90, 200), new int[3]);
                    YuvFrames.assertUniform(pixels(engine, 2, 2), converted, 3, "YUV before the blocks of round " + round);
                    final ByteBuffer frame = blocks(PixelFormat.BC1, 2, 2, round);
                    assertTrue(engine.format(PixelFormat.BC1, 2, 2), "BC1");
                    engine.upload(new ByteBuffer[] { frame }, new int[] { 0 });
                    assertBlocks(engine, frame, PixelFormat.BC1, 2, 2, "BC1 of round " + round);
                    // THE CONVERSION RENDERS INTO THE TEXTURE THE BLOCKS LEFT COMPRESSED, WHICH NO FRAMEBUFFER TAKES
                    assertTrue(engine.format(PixelFormat.YUV444P, 2, 2, 8, color), "YUV444P again");
                    engine.upload(uniform(120, 90, 200), new int[3]);
                    YuvFrames.assertUniform(pixels(engine, 2, 2), converted, 3, "YUV after the blocks of round " + round);
                }
                assertEquals(GL11.GL_NO_ERROR, GL11.glGetError(), "no GL error");
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("Short or padded blocks are dropped and the last frame stays")
        void refusedFrames() {
            assumeBlocks(PixelFormat.BC3);
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(engine.format(PixelFormat.BC3, 8, 8), "the engine takes BC3");
                final ByteBuffer good = blocks(PixelFormat.BC3, 8, 8, 1);
                engine.upload(new ByteBuffer[] { good }, new int[] { 0 });
                engine.upload(new ByteBuffer[] { ByteBuffer.allocateDirect(48) }, new int[] { 0 });
                engine.upload(new ByteBuffer[] { ByteBuffer.allocateDirect(256) }, new int[] { 48 });
                assertBlocks(engine, good, PixelFormat.BC3, 8, 8, "the last good frame");
            } finally {
                engine.release();
            }
        }

        @Test
        @DisplayName("A release that overtakes the queued question, or an executor on another thread, leaves the blocks declined")
        void unanswered() throws Exception {
            final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
            final Thread render = Thread.currentThread();
            final ExecutorService stranger = Executors.newSingleThreadExecutor();
            try {
                final GLEngine released = stranger.submit(() -> PlayerAPI.glEngine(render, tasks::add)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                released.release();
                pump(tasks);
                assertFalse(released.supports(PixelFormat.BC1), "a released engine asks nothing");
                assertFalse(released.format(PixelFormat.BC1, 4, 4), "and takes nothing");

                final GLEngine misled = stranger.submit(() -> PlayerAPI.glEngine(render, Runnable::run)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                assertFalse(misled.supports(PixelFormat.BC7), "the answer never came from the context");
                // A THREAD WITHOUT A CONTEXT GETS NO ANSWER, AND THE OWNER OF THE CONTEXT STILL DOES
                final GLEngine lone = PlayerAPI.glEngine(null, null);
                assertFalse(stranger.submit(() -> lone.supports(PixelFormat.BC1)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS), "no context on that thread");
                assertEquals(GL.getCapabilities().GL_EXT_texture_compression_s3tc, lone.supports(PixelFormat.BC1), "the thread of the context asks again");
                lone.release();
                misled.release();
            } finally {
                stranger.shutdownNow();
            }
        }

        @Test
        @DisplayName("Without the context an engine throws or drops its frames, never ends the JVM, and the others of its render thread go on")
        void withoutContext() throws Exception {
            final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
            final Thread render = Thread.currentThread();
            final ExecutorService stranger = Executors.newSingleThreadExecutor();
            final ByteBuffer shade = bgra(90);
            try {
                // THE FIRST ENGINE OF THE THREAD, WHOSE EXECUTOR NEVER GETS THERE
                final GLEngine misled = stranger.submit(() -> PlayerAPI.glEngine(render, Runnable::run)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                final GLEngine good = PlayerAPI.glEngine(render, tasks::add);
                for (final GLEngine engine: new GLEngine[] { misled, PlayerAPI.glEngine(null, null) }) {
                    final ExecutionException refused = assertThrows(ExecutionException.class, () -> stranger.submit(() -> engine.format(PixelFormat.BGRA, 2, 2)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS));
                    assertInstanceOf(IllegalStateException.class, refused.getCause());
                    stranger.submit(() -> engine.upload(new ByteBuffer[] { shade }, new int[] { 0 })).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                }
                assertTrue(stranger.submit(() -> good.format(PixelFormat.BGRA, 2, 2)).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS));
                stranger.submit(() -> good.upload(new ByteBuffer[] { shade }, new int[] { 0 })).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                pump(tasks);
                assertEquals(90, pixels(good, 2, 2).get(0) & 0xFF, "its frame arrives");
                stranger.submit(() -> misled.release()).get(PRODUCER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                good.release();
            } finally {
                stranger.shutdownNow();
            }
        }

        @Test
        @DisplayName("S3TC and BPTC are asked apart, and BC2 and BC5 are always declined")
        void separate() {
            final GLEngine engine = PlayerAPI.glEngine(null, null);
            try {
                final GLCapabilities caps = GL.getCapabilities();
                assertEquals(caps.GL_EXT_texture_compression_s3tc, engine.supports(PixelFormat.BC1), "BC1 follows S3TC");
                assertEquals(caps.GL_EXT_texture_compression_s3tc, engine.supports(PixelFormat.BC3), "BC3 follows S3TC");
                assertEquals(caps.OpenGL42 || caps.GL_ARB_texture_compression_bptc, engine.supports(PixelFormat.BC7), "BC7 follows BPTC");
                assertFalse(engine.supports(PixelFormat.BC2), "BC2");
                assertFalse(engine.supports(PixelFormat.BC5), "BC5");
                // AS ON THE OPENGL 4.1 OF MACOS
                set(engine, "bptc", false);
                assertFalse(engine.supports(PixelFormat.BC7), "no BPTC, no BC7");
                assertEquals(caps.GL_EXT_texture_compression_s3tc, engine.supports(PixelFormat.BC1), "and BC1 stays");
            } finally {
                engine.release();
            }
        }

        private static void set(final GLEngine engine, final String member, final boolean value) {
            try {
                final Field field = GLEngine.class.getDeclaredField(member);
                field.setAccessible(true);
                field.set(engine, value);
            } catch (final ReflectiveOperationException e) {
                throw new AssertionError("GLEngine has no field " + member, e);
            }
        }
    }

    @Nested
    @DisplayName("Shared objects")
    class Shared {

        @Test
        @DisplayName("Engines on one context share their conversion programs and the last one released deletes them")
        void sharedConversionKit() {
            final int[] expected = opaque(YuvFrames.rgb(BT601[0], BT601[1], false, 8, 120, 90, 200));
            final Colorimetry color = new Colorimetry(Matrix.BT601, false, true, false, Transfer.SDR, false);
            final GLEngine first = PlayerAPI.glEngine(null, null);
            final GLEngine second = PlayerAPI.glEngine(null, null);
            final Object kit;
            final int program;
            try {
                assertTrue(first.format(PixelFormat.YUV444P, 2, 2, 8, color), "the first engine takes the YUV444P layout");
                first.upload(uniform(120, 90, 200), new int[3]);
                assertTrue(second.format(PixelFormat.YUV444P, 2, 2, 8, color), "the second engine takes the YUV444P layout");
                second.upload(uniform(120, 90, 200), new int[3]);
                kit = field(first, "kit");
                assertNotNull(kit, "a conversion layout takes the context's kit");
                assertSame(kit, field(second, "kit"), "a second engine on the same context reuses the kit");
                // THE KIT'S YUV 3-PLANE PROGRAM, THE ONLY KIND THIS TEST CONVERTS
                program = Arrays.stream((int[]) field(kit, "programs")).filter(id -> id != 0).findFirst().orElse(0);
                assertTrue(GL20.glIsProgram(program), "the shared program is live");

                first.release();
                assertTrue(GL20.glIsProgram(program), "the kit survives while an engine still uses it");
                second.upload(uniform(120, 90, 200), new int[3]);
                YuvFrames.assertUniform(pixels(second, 2, 2), expected, 3, "the remaining engine still converts");
            } finally {
                first.release();
                second.release();
            }
            assertFalse(GL20.glIsProgram(program), "the last engine released deletes the program");

            final GLEngine third = PlayerAPI.glEngine(null, null);
            try {
                assertTrue(third.format(PixelFormat.YUV444P, 2, 2, 8, color), "a later engine takes the YUV444P layout");
                third.upload(uniform(120, 90, 200), new int[3]);
                assertNotSame(kit, field(third, "kit"), "a later engine builds a fresh kit");
                YuvFrames.assertUniform(pixels(third, 2, 2), expected, 3, "the fresh kit converts");
            } finally {
                third.release();
            }
        }
    }
}
