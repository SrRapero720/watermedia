package org.watermedia.api.codecs.common;

/**
 * Limits shared by every decoder: 16K per axis keeps {@code width * height * 4} within an int, 64 megapixels bounds a
 * canvas, 4096 frames bound one pass of an animation and frame delays follow the browser floor.
 */
public final class Limits {
    public static final int MAX_DIM = 16_384;
    public static final int MAX_PIXELS = 1 << 26;
    // A FRAME COSTS A FULL CANVAS HAND-OFF FOR A FEW FILE BYTES. BOUNDED PER PASS, SO A LOOPING PLAYBACK IS UNAFFECTED
    public static final int MAX_FRAMES = 4_096;
    private static final long FAST_DELAY_MS = 10L;
    private static final long BROWSER_DELAY_MS = 100L;

    private Limits() {}

    /** Returns whether a canvas of the given size stays within both ceilings. */
    public static boolean fits(final int width, final int height) {
        return width > 0 && height > 0 && width <= MAX_DIM && height <= MAX_DIM && (long) width * height <= MAX_PIXELS;
    }

    /** Returns the delay browsers play for an animation frame: 10 ms or less, zero included, plays at 100 ms. */
    public static long delay(final long ms) {
        // ANIMATIONS ARE AUTHORED AGAINST THIS RULE, AND A ZERO DELAY WOULD OTHERWISE DECODE AS FAST AS THE CPU ALLOWS
        return ms <= FAST_DELAY_MS ? BROWSER_DELAY_MS : ms;
    }
}
