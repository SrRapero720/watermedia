package org.watermedia.test.support;

import org.watermedia.api.util.PixelFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Decodes BC1, BC3 and the BC7 modes without partitions (4, 5 and 6) into RGBA, to look at what an encoder wrote. */
public final class BcBlocks {
    private static final int[][] WEIGHTS = { null, null, { 0, 21, 43, 64 }, { 0, 9, 18, 27, 37, 46, 55, 64 }, { 0, 4, 9, 13, 17, 21, 26, 30, 34, 38, 43, 47, 51, 55, 60, 64 } };

    private BcBlocks() {}

    /** Decodes a picture whose sides are multiples of 4 into tight RGBA. */
    public static byte[] decode(final ByteBuffer blocks, final PixelFormat format, final int width, final int height) {
        final ByteBuffer in = blocks.slice().order(ByteOrder.LITTLE_ENDIAN);
        final byte[] out = new byte[width * height * 4];
        for (int block = 0; block < width / 4 * (height / 4); block++) {
            final int at = block * format.blockBytes();
            final int[][] pixels = switch (format) {
                case BC1 -> color(in, at, true);
                case BC3 -> color(in, at + 8, false);
                case BC7 -> bc7(in, at);
                default -> throw new IllegalArgumentException("No decoder for " + format);
            };
            for (int i = 0; i < 16; i++) {
                if (format == PixelFormat.BC3) pixels[i][3] = alpha(in, at, i);
                final int o = ((block / (width / 4) * 4 + i / 4) * width + block % (width / 4) * 4 + i % 4) * 4;
                for (int c = 0; c < 4; c++) out[o + c] = (byte) pixels[i][c];
            }
        }
        return out;
    }

    // UTILITY
    private static int[][] color(final ByteBuffer in, final int at, final boolean bc1) {
        final int first = in.getShort(at) & 0xFFFF, second = in.getShort(at + 2) & 0xFFFF;
        final boolean four = !bc1 || first > second;
        final int[][] pixels = new int[16][4];
        for (int i = 0; i < 16; i++) {
            final int index = in.getInt(at + 4) >>> i * 2 & 3;
            for (int c = 0; c < 3; c++) {
                final int shift = c == 0 ? 11 : c == 1 ? 5 : 0, max = c == 1 ? 63 : 31;
                final int a = (first >> shift & max) * 255 / max, b = (second >> shift & max) * 255 / max;
                pixels[i][c] = switch (index) {
                    case 0 -> a;
                    case 1 -> b;
                    case 2 -> four ? (2 * a + b) / 3 : (a + b) / 2;
                    default -> four ? (a + 2 * b) / 3 : 0;
                };
            }
            pixels[i][3] = !four && index == 3 ? 0 : 255;
        }
        return pixels;
    }

    private static int alpha(final ByteBuffer in, final int at, final int pixel) {
        final int a = in.get(at) & 0xFF, b = in.get(at + 1) & 0xFF;
        final int steps = a > b ? 7 : 5;
        final int index = (int) (in.getLong(at) >>> 16 + pixel * 3 & 7);
        if (index < 2) return index == 0 ? a : b;
        if (index > steps) return index == 6 ? 0 : 255;
        return ((steps - index + 1) * a + (index - 1) * b) / steps;
    }

    private static int[][] bc7(final ByteBuffer in, final int at) {
        final long low = in.getLong(at), high = in.getLong(at + 8);
        final int mode = Long.numberOfTrailingZeros(low);
        if (mode < 4 || mode > 6) throw new IllegalArgumentException("Mode " + mode + " has partitions");
        final int[] position = { mode + 1 };
        final int rotation = mode == 6 ? 0 : bits(low, high, position, 2);
        final boolean swapped = mode == 4 && bits(low, high, position, 1) == 1;

        // BOTH ENDPOINTS OF EACH CHANNEL, WIDENED TO 8 BITS
        final int[][] ends = new int[4][2];
        final int colorBits = mode == 4 ? 5 : 7, alphaBits = mode == 4 ? 6 : mode == 5 ? 8 : 7;
        for (int c = 0; c < 4; c++) for (int e = 0; e < 2; e++) ends[c][e] = bits(low, high, position, c < 3 ? colorBits : alphaBits);
        if (mode == 6) for (int e = 0; e < 2; e++) {
            final int shared = bits(low, high, position, 1);
            for (int c = 0; c < 4; c++) ends[c][e] = ends[c][e] << 1 | shared;
        } else for (int c = 0; c < 4; c++) for (int e = 0; e < 2; e++) {
            final int size = c < 3 ? colorBits : alphaBits;
            if (size < 8) ends[c][e] = ends[c][e] << 8 - size | ends[c][e] >> 2 * size - 8;
        }

        // THE FIRST INDEX OF EACH SET LACKS ITS TOP BIT
        final int firstSize = mode == 6 ? 4 : 2, secondSize = mode == 6 ? 4 : mode == 4 ? 3 : 2;
        final int[] first = new int[16], second = new int[16];
        for (int i = 0; i < 16; i++) first[i] = WEIGHTS[firstSize][bits(low, high, position, i == 0 ? firstSize - 1 : firstSize)];
        if (mode != 6) for (int i = 0; i < 16; i++) second[i] = WEIGHTS[secondSize][bits(low, high, position, i == 0 ? secondSize - 1 : secondSize)];

        final int[][] pixels = new int[16][4];
        for (int i = 0; i < 16; i++) {
            for (int c = 0; c < 4; c++) {
                final int weight = mode == 6 || (c == 3) == swapped ? first[i] : second[i];
                pixels[i][c] = (64 - weight) * ends[c][0] + weight * ends[c][1] + 32 >> 6;
            }
            if (rotation == 0) continue;
            final int color = pixels[i][rotation - 1];
            pixels[i][rotation - 1] = pixels[i][3];
            pixels[i][3] = color;
        }
        return pixels;
    }

    private static int bits(final long low, final long high, final int[] position, final int count) {
        int value = 0;
        for (int i = 0; i < count; i++) {
            final int bit = position[0]++;
            value |= (int) ((bit < 64 ? low >>> bit : high >>> bit - 64) & 1L) << i;
        }
        return value;
    }
}
