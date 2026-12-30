package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.util.PixelFormat;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies the {@link LegacyImageData} contract: {@code duration()} is the stored single-cycle sum (so a rebuild from the
 * accessors does not compound it), {@code duration(true)} carries the play-count total, the convenience constructor
 * sums the delays, invalid fields are refused, and an {@link LegacyImageData.Scan} derives its totals and owns its delays.
 */
@DisplayName("Image data")
public class ImageDataTest {

    // UTILITY
    // ONE 1x1 BGRA FRAME WHOSE ONLY DELAY IS THE WHOLE CYCLE
    private static LegacyImageData single(final long duration, final int repeat) {
        final ByteBuffer[] frames = { ByteBuffer.allocate(4) };
        return new LegacyImageData(frames, PixelFormat.BGRA, 1, 1, new long[] { duration }, duration, repeat);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Duration")
    class Duration {

        @Test
        @DisplayName("duration() returns the stored single-cycle sum, and a rebuild from the accessors keeps it")
        void durationSurvivesRebuild() {
            final LegacyImageData data = single(100L, 3);
            assertEquals(100L, data.duration(), "duration() must return the stored single-cycle sum");

            // REBUILDING FROM ACCESSORS MUST NOT COMPOUND duration BY repeat
            final LegacyImageData copy = new LegacyImageData(data.frames(), data.format(), data.width(), data.height(),
                    data.delays(), data.duration(), data.repeat());
            assertEquals(100L, copy.duration(), "the rebuilt image keeps one cycle");
        }

        @Test
        @DisplayName("duration(true) multiplies by the play count with a one-cycle floor")
        void repeatAwareDurationMultipliesPlays() {
            assertEquals(300L, single(100L, 3).duration(true), "three plays take three cycles");
            assertEquals(100L, single(100L, LegacyImageData.REPEAT_FOREVER).duration(true), "loop-forever floors at one cycle");
            assertEquals(100L, single(100L, 1).duration(true), "a single play is one cycle");
        }

        @Test
        @DisplayName("The convenience constructor sums the per-frame delays")
        void convenienceConstructorSumsDelays() {
            final ByteBuffer[] frames = { ByteBuffer.allocate(4), ByteBuffer.allocate(4) };
            final LegacyImageData data = new LegacyImageData(frames, PixelFormat.BGRA, 1, 1, new long[] { 40L, 60L }, 1);
            assertEquals(100L, data.duration(), "duration must be the sum of the per-frame delays");
        }
    }

    @Nested
    @DisplayName("Validation")
    class Validation {

        @Test
        @DisplayName("A null format or a negative play count is rejected")
        void rejectsNullFormatAndNegativeRepeat() {
            final ByteBuffer[] frames = { ByteBuffer.allocate(4) };
            assertThrows(IllegalArgumentException.class, () -> new LegacyImageData(frames, null, 1, 1, new long[] { 0L }, 1), "null format");
            assertThrows(IllegalArgumentException.class, () -> new LegacyImageData(frames, PixelFormat.BGRA, 1, 1, new long[] { 0L }, -1), "negative play count");
        }
    }

    @Nested
    @DisplayName("Scan")
    class AnimationScan {

        @Test
        @DisplayName("of() derives the frame count and duration, and delays() hands out copies")
        void ofDerivesCountAndDuration() {
            final long[] delays = { 40L, 60L };
            final LegacyImageData.Scan scan = LegacyImageData.Scan.of(delays, LegacyImageData.REPEAT_FOREVER);
            assertEquals(2, scan.frameCount(), "one frame per delay");
            assertEquals(100L, scan.duration(), "the duration sums the delays");
            assertArrayEquals(delays, scan.delays(), "the delays come back unchanged");
            assertNotSame(scan.delays(), scan.delays(), "every call owns its copy");
        }

        @Test
        @DisplayName("A delay array that does not match the frame count is rejected")
        void rejectsDelayCountMismatch() {
            assertThrows(IllegalArgumentException.class, () -> new LegacyImageData.Scan(2, new long[] { 10L }, 10L, 1));
        }
    }
}
