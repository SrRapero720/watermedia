package org.watermedia.test.support;

import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageMetadata;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.util.MediaType;

import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares a house-made demuxer and its decoder with the reader they replace: same pixels, times, metadata and refusals. */
public final class CodecRoute {
    private CodecRoute() {}

    /**
     * Reads the file through both routes, the new one updating its three latest frames in place, then rewinds the new one
     * and reads it again in new buffers. Returns the refusal both ended in, or null.
     */
    public static IOException same(final String name, final byte[] file, final Opener<ImageReader> oldRoute, final Opener<Demuxer> newRoute) {
        final ByteBuffer source = ByteBuffer.wrap(file);
        final Object[] opened = { attempt(() -> oldRoute.open(ByteBuffer.wrap(file))), attempt(() -> newRoute.open(source)) };
        assertEquals(0, source.position(), name + " moved the caller's buffer");
        if (opened[0] instanceof final IOException refusal) return refused(name, refusal, opened[1]);
        try (final ImageReader first = (ImageReader) opened[0]; final ImageReader second = oldRoute.open(ByteBuffer.wrap(file))) {
            if (opened[1] instanceof final IOException refusal) throw new AssertionError(name + " opens through the old route only", refusal);
            try (final Demuxer demuxer = (Demuxer) opened[1]) {
                final MediaInfo info = demuxer.info();
                final MediaInfo.Track track = info.video();
                assertEquals(List.of(track), info.tracks(), name + " has one track");
                assertEquals(MediaType.IMAGE, track.kind(), name + " kind");
                assertEquals(first.width() + "x" + first.height(), track.width() + "x" + track.height(), name + " size");
                assertEquals(first.pixelFormat(), track.format(), name + " layout");
                assertEquals(first.frameCount(), track.frameCount(), name + " frame count");
                assertEquals(first.repeat(), track.repeat(), name + " plays");
                assertEquals(first.duration(), info.durationMs(), name + " duration");
                assertEquals(first.averageFps(), track.fps(), name + " average fps");

                IOException refusal = null;
                // THE OLD ROUTE REPLAYS IN A NEW READER: ITS reset() FORGETS A REFUSED CRITICAL CHUNK, WHICH THE NEW ONE REFUSES EVERY TIME
                for (int pass = 0; pass < 2; pass++) {
                    final ImageReader reader = pass == 0 ? first : second;
                    final Frame[] recent = new Frame[3];
                    final long[] delays = reader.delays();
                    long timeMs = 0L;
                    for (int i = 0; ; i++) {
                        final String at = name + " pass " + pass + " frame " + i;
                        final Object expected = attempt(() -> reader.hasNext() ? reader.next() : null);
                        final Frame old = recent[i % 3];
                        final Object actual = attempt(() -> old == null ? demuxer.frame() : demuxer.frame(old));
                        if (expected == null) {
                            assertNull(actual, at + " is past the end");
                            break;
                        }
                        if (expected instanceof final IOException failure) {
                            refusal = refused(at, failure, actual);
                            assertNull(attempt(demuxer::frame), at + " ends the pass");
                            break;
                        }
                        if (actual instanceof final IOException failure) throw new AssertionError(at + " decodes through the old route only", failure);
                        final Frame frame = (Frame) actual;
                        assertEquals(-1, ((ByteBuffer) expected).mismatch(frame.pixels()), at + " differs at a byte");
                        assertEquals(timeMs, frame.timeMs(), at + " time");
                        assertEquals(reader.delay(), frame.durationMs(), at + " delay");
                        assertEquals(delays[i], frame.durationMs(), at + " scanned delay");
                        if (!track.alpha()) for (int p = 3; p < frame.pixels().limit(); p += 4)
                            if (frame.pixels().get(p) != -1) throw new AssertionError(at + " is transparent in a track declared opaque");
                        timeMs += frame.durationMs();
                        if (pass == 0) recent[i % 3] = frame;
                    }
                    assertTrue(demuxer.seek(0L), name + " rewinds");
                }
                if (refusal == null) metadata(name, second.metadata(), info.metadata());
                return refusal;
            }
        } catch (final IOException e) {
            throw new AssertionError(name + " failed outside its frames", e);
        }
    }

    /** Runs a step and returns its result or the {@link IOException} it threw; anything else escapes. */
    public static Object attempt(final Step step) {
        try { return step.run(); }
        catch (final IOException e) { return e; }
    }

    // UTILITY
    // BOTH ROUTES REFUSE WITH THE SAME TYPE AND WORDING, EACH WITH ITS OWN CODE
    private static IOException refused(final String name, final IOException expected, final Object actual) {
        if (!(actual instanceof final IOException refusal)) throw new AssertionError(name + " is refused by the old route only", expected);
        assertEquals(expected.getClass(), refusal.getClass(), name + " refusal: " + refusal);
        assertTrue(refusal instanceof CodecException, name + " refusal type");
        assertEquals(expected.getMessage().replaceFirst("^\\(wm_err:\\d+\\) ", ""), refusal.getMessage().replaceFirst("^\\(wm_err:\\d+\\) ", ""), name + " refusal");
        return refusal;
    }

    private static void metadata(final String name, final ImageMetadata expected, final MediaMetadata actual) {
        assertEquals(Arrays.asList(expected.title(), expected.description(), expected.authors(), expected.copyright(), expected.comments(), expected.creationTime(), expected.software(), expected.source()),
                Arrays.asList(actual.title(), actual.description(), actual.authors(), actual.copyright(), actual.comments(), actual.creationTime(), actual.software(), actual.source()), name + " metadata");
        assertEquals(plain(expected.values()), plain(actual.values()), name + " metadata values");
    }

    // ARRAYS AS LISTS AT ANY DEPTH, SO equals() COMPARES THEIR CONTENT
    private static Object plain(final Object value) {
        if (value instanceof final Map<?, ?> map) {
            final Map<String, Object> out = new TreeMap<>();
            map.forEach((key, entry) -> out.put(String.valueOf(key), plain(entry)));
            return out;
        }
        final List<Object> out = new ArrayList<>();
        if (value instanceof final List<?> list) for (final Object entry: list) out.add(plain(entry));
        else if (value.getClass().isArray()) for (int i = 0; i < Array.getLength(value); i++) out.add(Array.get(value, i));
        else return value;
        return out;
    }

    // NESTED TYPES
    /** Opens a route over a whole file. */
    @FunctionalInterface
    public interface Opener<T> {
        /** Opens the file at the buffer's position. */
        T open(ByteBuffer file) throws IOException;
    }

    /** One step of a route that may be refused. */
    @FunctionalInterface
    public interface Step {
        /** Runs the step. */
        Object run() throws IOException;
    }
}
