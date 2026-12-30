package org.watermedia.api.player;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Container;
import org.watermedia.api.codecs.LegacyEncoder;
import org.watermedia.api.codecs.VideoCodec;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.Colorimetry.Matrix;
import org.watermedia.api.util.Colorimetry.Transfer;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.YuvFrames;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.watermedia.natives.ffmpeg.global.avutil.*;

/** Verifies {@link Colorimetry}: untagged guesses, shader constants, FFmpeg tag mapping and the tags a stream hands the engine. */
@DisplayName("Colorimetry")
public class ColorimetryTest {

    private static final float EPSILON = 1e-4f;

    // UTILITY

    // ONE vec4 OF THE 16 SHADER CONSTANTS: RANGE FROM 0, MATRIX FROM 4, CHROMA COORDINATES FROM 8, DISPLAY FROM 12
    private static float[] slice(final float[] constants, final int from) {
        return Arrays.copyOfRange(constants, from, from + 4);
    }

    // NESTED TYPES

    @Nested
    @DisplayName("Untagged guess")
    class Guess {

        @Test
        @DisplayName("SD sizes guess BT.601 and HD sizes BT.709, limited range with MPEG-2 siting except full-range gray")
        void guessesBySize() {
            assertEquals(Matrix.BT601, Colorimetry.guess(PixelFormat.YUV420P, 720, 576).matrix(), "576 lines is SD");
            assertEquals(Matrix.BT601, Colorimetry.guess(PixelFormat.YUV420P, 853, 480).matrix(), "fewer than 1280 columns is SD");
            assertEquals(Matrix.BT709, Colorimetry.guess(PixelFormat.YUV420P, 1_280, 720).matrix(), "1280 columns is HD");
            assertEquals(Matrix.BT709, Colorimetry.guess(PixelFormat.YUV420P, 1_024, 768).matrix(), "more than 576 lines is HD");
            final Colorimetry yuv = Colorimetry.guess(PixelFormat.NV12, 1_920, 1_080);
            assertEquals(new Colorimetry(Matrix.BT709, false, true, false, Transfer.SDR, false), yuv, "HD YUV is limited, MPEG-2 sited SDR");
            assertTrue(Colorimetry.guess(PixelFormat.GRAY, 640, 480).full(), "gray is full range");
            assertEquals(Matrix.BT601, Colorimetry.guess(null, 640, 480).matrix(), "an unmapped format still gets a guess");
        }
    }

    @Nested
    @DisplayName("Shader constants")
    class Constants {

        @Test
        @DisplayName("Limited and full range scale every depth from its own code range")
        void rangeConstants() {
            final Colorimetry limited = new Colorimetry(Matrix.BT709, false, true, false, Transfer.SDR, false);
            final Colorimetry full = new Colorimetry(Matrix.BT709, true, true, false, Transfer.SDR, false);
            assertArrayEquals(new float[] { 255f / 219f, 16f / 219f, 255f / 224f, 128f / 224f },
                    slice(GFXEngine.constants(limited, PixelFormat.YUV420P, 4, 4, 8), 0), EPSILON, "limited 8-bit");
            assertArrayEquals(new float[] { 1_023f / 876f, 16f / 219f, 1_023f / 896f, 128f / 224f },
                    slice(GFXEngine.constants(limited, PixelFormat.YUV420P, 4, 4, 10), 0), EPSILON, "limited 10-bit");
            assertArrayEquals(new float[] { 65_535f / 56_064f, 16f / 219f, 65_535f / 57_344f, 128f / 224f },
                    slice(GFXEngine.constants(limited, PixelFormat.NV12, 4, 4, 16), 0), EPSILON, "limited 16-bit");
            assertArrayEquals(new float[] { 1f, 0f, 1f, 128f / 255f }, slice(GFXEngine.constants(full, PixelFormat.YUV420P, 4, 4, 8), 0), EPSILON, "full 8-bit");
            assertArrayEquals(new float[] { 1f, 0f, 1f, 512f / 1_023f }, slice(GFXEngine.constants(full, PixelFormat.YUV420P, 4, 4, 10), 0), EPSILON, "full 10-bit");
        }

        @Test
        @DisplayName("Matrix constants are the standard BT.601, BT.709 and BT.2020 coefficients")
        void matrixConstants() {
            for (final Matrix matrix: Matrix.values()) {
                // Cr TO R, Cb TO G, Cr TO G AND Cb TO B AS EACH STANDARD PUBLISHES THEM
                final float[] expected = switch (matrix) {
                    case BT601 -> new float[] { 1.402f, 0.34414f, 0.71414f, 1.772f };
                    case BT709 -> new float[] { 1.5748f, 0.18732f, 0.46812f, 1.8556f };
                    case BT2020 -> new float[] { 1.4746f, 0.16455f, 0.57135f, 1.8814f };
                    case RGB -> null; // NOT A YCBCR MATRIX
                };
                if (expected == null) continue;
                final Colorimetry color = new Colorimetry(matrix, false, true, false, Transfer.SDR, false);
                assertArrayEquals(expected, slice(GFXEngine.constants(color, PixelFormat.YUV420P, 4, 4, 8), 4), EPSILON, matrix.name());
            }
        }

        @Test
        @DisplayName("Chroma coordinates follow the rounded-up plane and the siting, and stay identity without subsampling")
        void chromaConstants() {
            final Colorimetry cosited = new Colorimetry(Matrix.BT709, false, true, true, Transfer.SDR, false);
            final Colorimetry centered = new Colorimetry(Matrix.BT709, false, false, false, Transfer.SDR, false);
            assertArrayEquals(new float[] { 853f / 854f, 481f / 482f, 0.25f / 427f, 0.25f / 241f },
                    slice(GFXEngine.constants(cosited, PixelFormat.YUV420P, 853, 481, 8), 8), EPSILON, "an odd 4:2:0 frame scales to its rounded-up chroma");
            assertArrayEquals(new float[] { 1f, 1f, 0f, 0f }, slice(GFXEngine.constants(centered, PixelFormat.NV12, 4, 4, 8), 8), EPSILON,
                    "centered chroma needs no offset");
            assertArrayEquals(new float[] { 1f, 1f, 0.25f / 2f, 0f }, slice(GFXEngine.constants(cosited, PixelFormat.YUV422P, 4, 4, 8), 8), EPSILON,
                    "4:2:2 subsamples only horizontally");
            assertArrayEquals(new float[] { 1f, 1f, 0f, 0f }, slice(GFXEngine.constants(cosited, PixelFormat.YUV444P, 5, 3, 8), 8), EPSILON,
                    "4:4:4 has no subsampled chroma");
            assertArrayEquals(new float[] { 1f, 1f, 0f, 0f }, slice(GFXEngine.constants(cosited, PixelFormat.YUYV, 5, 3, 8), 8), EPSILON,
                    "packed pairs fetch their own chroma");
        }

        @Test
        @DisplayName("Display constants carry the transfer and the BT.2020 primaries")
        void displayConstants() {
            assertArrayEquals(new float[] { 0f, 0f, 0f, 0f }, slice(GFXEngine.constants(Colorimetry.guess(PixelFormat.YUV420P, 4, 4), PixelFormat.YUV420P, 4, 4, 8), 12),
                    "an untagged frame is SDR without BT.2020 primaries");
            final Colorimetry pq = new Colorimetry(Matrix.BT2020, false, true, false, Transfer.PQ, true);
            assertArrayEquals(new float[] { 1f, 1f, 0f, 0f }, slice(GFXEngine.constants(pq, PixelFormat.YUV420P, 4, 4, 10), 12), "PQ with BT.2020 primaries");
            final Colorimetry hlg = new Colorimetry(Matrix.BT2020, false, true, false, Transfer.HLG, false);
            assertArrayEquals(new float[] { 2f, 0f, 0f, 0f }, slice(GFXEngine.constants(hlg, PixelFormat.YUV420P, 4, 4, 10), 12), "HLG without BT.2020 primaries");
        }
    }

    @Nested
    @DisplayName("FFmpeg tags")
    class Tags {

        @Test
        @DisplayName("Tags map to matrix, range, siting, curve and primaries; untagged gray and YUVJ frames are full range")
        void tagsMap() throws Exception {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            final Method map = FFMediaPlayer.class.getDeclaredMethod("colorimetry", int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
            map.setAccessible(true);
            final Colorimetry hdr = (Colorimetry) map.invoke(null, AV_PIX_FMT_YUV420P10LE, 3_840, 2_160, AVCOL_SPC_BT2020_NCL, AVCOL_RANGE_MPEG,
                    AVCHROMA_LOC_TOPLEFT, AVCOL_TRC_SMPTE2084, AVCOL_PRI_BT2020);
            assertEquals(new Colorimetry(Matrix.BT2020, false, true, true, Transfer.PQ, true), hdr, "an HDR10 frame");
            final Colorimetry sd = (Colorimetry) map.invoke(null, AV_PIX_FMT_YUV420P, 1_920, 1_080, AVCOL_SPC_SMPTE170M, AVCOL_RANGE_UNSPECIFIED,
                    AVCHROMA_LOC_CENTER, AVCOL_TRC_ARIB_STD_B67, AVCOL_PRI_UNSPECIFIED);
            assertEquals(new Colorimetry(Matrix.BT601, false, false, false, Transfer.HLG, false), sd, "tags beat the HD guess");
            for (final int gray: new int[] { AV_PIX_FMT_GRAY8, AV_PIX_FMT_YA8, AV_PIX_FMT_GRAY14LE, AV_PIX_FMT_YUVJ420P, AV_PIX_FMT_YUVJ440P }) {
                final Colorimetry untagged = (Colorimetry) map.invoke(null, gray, 640, 480, AVCOL_SPC_UNSPECIFIED, AVCOL_RANGE_UNSPECIFIED,
                        AVCHROMA_LOC_UNSPECIFIED, AVCOL_TRC_UNSPECIFIED, AVCOL_PRI_UNSPECIFIED);
                assertTrue(untagged.full(), "format " + gray + " defaults to full range");
                assertEquals(Matrix.BT601, untagged.matrix(), "an untagged SD frame guesses BT.601");
            }
            final Colorimetry limited = (Colorimetry) map.invoke(null, AV_PIX_FMT_YUVJ420P, 640, 480, AVCOL_SPC_UNSPECIFIED, AVCOL_RANGE_MPEG,
                    AVCHROMA_LOC_UNSPECIFIED, AVCOL_TRC_UNSPECIFIED, AVCOL_PRI_UNSPECIFIED);
            assertFalse(limited.full(), "an explicit range tag wins over the YUVJ default");
            assertFalse(((Colorimetry) map.invoke(null, AV_PIX_FMT_NV12, 640, 480, AVCOL_SPC_UNSPECIFIED, AVCOL_RANGE_UNSPECIFIED,
                    AVCHROMA_LOC_UNSPECIFIED, AVCOL_TRC_UNSPECIFIED, AVCOL_PRI_UNSPECIFIED)).full(), "untagged YUV is limited range");
        }

        @Test
        @DisplayName("A WebM tagged BT.709 limited reaches the engine as BT.709 even at an SD size, with BT.709 luma")
        void webmTagsReachTheEngine(@TempDir final Path directory) throws Exception {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
            // A MAGENTA WHOSE LUMA DIFFERS BY ABOUT 23 CODES BETWEEN BT.601 AND BT.709
            final int r = 230, g = 20, b = 230;
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            // 256x160 IS SD, SO ONLY THE TAG MAKES IT BT.709, AND LARGE ENOUGH FOR HARDWARE VP9 DECODERS (128 PX MINIMUM)
            try (final LegacyEncoder writer = CodecsAPI.encoder(Container.WEBM, out, new LegacyEncoder.Video(VideoCodec.VP9, 256, 160, PixelFormat.BGRA, 30, 100, 0), null)) {
                final ByteBuffer frame = ByteBuffer.allocateDirect(256 * 160 * 4);
                for (int i = 0; i < 256 * 160; i++) frame.put((byte) b).put((byte) g).put((byte) r).put((byte) 0xFF);
                frame.flip();
                for (int f = 0; f < 10; f++) writer.video(frame, f * 1_000_000L / 30);
            }
            final Path file = directory.resolve("color.webm");
            Files.write(file, out.toByteArray());

            final MRL mrl = PlayerAPI.mrl(Fixtures.fileUri(file));
            assertTrue(mrl.await(3_000L), "the file MRL resolved");
            final HeadlessGFXEngine gfx = PlayerAPI.headlessEngine();
            final MediaPlayer player = PlayerAPI.player(mrl, () -> gfx, () -> null);
            assertNotNull(player, "a player was built for the WebM");
            try {
                player.start();
                assertTrue(PlayerWait.awaitStatus(player, 15_000L, Status.PLAYING, Status.BUFFERING, Status.PAUSED, Status.ENDED), "the player started");
                assertTrue(PlayerWait.awaitCondition(() -> gfx.uploadCount() > 0, 8_000L), "decoded frames reach the engine");
                final Colorimetry color = gfx.color;
                assertNotNull(color, "the engine received a colorimetry");
                assertEquals(Matrix.BT709, color.matrix(), "the tag wins over the BT.601 guess for 256x160");
                assertFalse(color.full(), "tagged limited range");
                assertEquals(Transfer.SDR, color.transfer());
                // SOFTWARE VP9 GIVES YUV420P, A HARDWARE DECODER NV12 (ITS COPY BACK TO RAM MUST KEEP THE TAGS); LUMA COMES FIRST IN BOTH
                assertTrue(gfx.format() == PixelFormat.YUV420P || gfx.format() == PixelFormat.NV12, "the engine converts the YUV itself: " + gfx.format());
                final ByteBuffer luma = gfx.lastUpload();
                final int y = luma.get(luma.position()) & 0xFF;
                final int expected = YuvFrames.ycbcr(0.2126, 0.0722, r / 255.0, g / 255.0, b / 255.0)[0];
                assertTrue(Math.abs(y - expected) <= 3, "BT.709 luma " + expected + ", decoded " + y);
            } finally {
                player.stop();
                player.release();
            }
        }
    }
}
