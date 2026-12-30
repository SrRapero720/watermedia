package org.watermedia.api.util;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

/**
 * How the values of a picture map to color.
 *
 * @param matrix   how luma and chroma mix into red, green and blue
 * @param full     whether samples span every code (0 to 255 at 8 bits) instead of 16 to 235 luma and 16 to 240 chroma
 * @param cositedX whether chroma sits on the even luma columns (MPEG-2, H.264) instead of between them (MPEG-1, JPEG)
 * @param cositedY whether chroma sits on the even luma rows instead of between them
 * @param transfer transfer curve, standard or HDR
 * @param wide     whether its primaries are the ones of BT.2020 instead of BT.709
 */
public record Colorimetry(Matrix matrix, boolean full, boolean cositedX, boolean cositedY, Transfer transfer, boolean wide) {
    /** Color of images and of any RGB picture. */
    public static final Colorimetry SRGB = new Colorimetry(Matrix.RGB, true, false, false, Transfer.SDR, false);
    /** Color of standard HD video: BT.709 in limited range. */
    public static final Colorimetry BT709 = new Colorimetry(Matrix.BT709, false, true, false, Transfer.SDR, false);

    public Colorimetry {
        if (matrix == null || transfer == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_COLORIMETRY_NULL) + "Failed to create the colorimetry due to null matrix or transfer");
    }

    // PUBLIC API
    /** Returns what an untagged picture most likely has; format may be null when it has no {@link PixelFormat}. */
    public static Colorimetry guess(final PixelFormat format, final int width, final int height) {
        if (format == PixelFormat.RGB || format == PixelFormat.RGBA || format == PixelFormat.BGRA || format != null && format.compressed()) return SRGB;
        // AS MPV GUESSES IT (SWSCALE ALONE ASSUMES BT.601 AT ANY SIZE): BT.601 UP TO 576 LINES AND BELOW 1280 COLUMNS, BT.709 ABOVE
        final Matrix matrix = width >= 1_280 || height > 576 ? Matrix.BT709 : Matrix.BT601;
        return new Colorimetry(matrix, format == PixelFormat.GRAY, true, false, Transfer.SDR, false);
    }

    // NESTED TYPES
    /** YCbCr matrix, or RGB when there is none. */
    public enum Matrix { BT601, BT709, BT2020, RGB }

    /** Transfer curve: standard range, or HDR through SMPTE ST 2084 (PQ) or ARIB STD-B67 (HLG). */
    public enum Transfer { SDR, PQ, HLG }
}
