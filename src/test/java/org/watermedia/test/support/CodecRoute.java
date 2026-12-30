package org.watermedia.test.support;

import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.util.MediaType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reads an image through its demuxer and decoder and compares it with what was recorded: pixels, times, metadata and refusals. */
public final class CodecRoute {
    private CodecRoute() {}

    /** Reads the file as {@link #read} does and compares it with its recorded case. Returns the refusal it ended in, or null. */
    public static IOException same(final Recorded recorded, final String name, final byte[] file, final Opener opener) {
        final Outcome outcome = read(name, file, opener);
        recorded.same(name, outcome.lines());
        return outcome.refusal();
    }

    /**
     * Reads the file updating its three latest frames in place, then rewinds and reads it again in new buffers, which must
     * give the same. Describes what it states, each frame, the refusal it ends in and, without one, its metadata.
     */
    public static Outcome read(final String name, final byte[] file, final Opener opener) {
        final ByteBuffer source = ByteBuffer.wrap(file);
        final Object opened = attempt(() -> opener.open(source));
        assertEquals(0, source.position(), name + " moved the caller's buffer");
        if (opened instanceof final IOException refusal) return new Outcome(List.of(refused(name, refusal)), refusal);
        try (final Demuxer demuxer = (Demuxer) opened) {
            final MediaInfo info = demuxer.info();
            final MediaInfo.Track track = info.video();
            assertEquals(List.of(track), info.tracks(), name + " has one track");
            assertEquals(MediaType.IMAGE, track.kind(), name + " kind");
            List<String> first = null;
            IOException refusal = null;
            for (int pass = 0; pass < 2; pass++) {
                final List<String> lines = new ArrayList<>(List.of(info(info)));
                final Frame[] recent = new Frame[3];
                long timeMs = 0L;
                refusal = null;
                for (int i = 0; ; i++) {
                    final String at = name + " pass " + pass + " frame " + i;
                    final Frame old = recent[i % 3];
                    final Object read = attempt(() -> old == null ? demuxer.frame() : demuxer.frame(old));
                    if (read == null) break;
                    if (read instanceof final IOException failure) {
                        refusal = failure;
                        lines.add(refused(at, failure));
                        assertNull(attempt(demuxer::frame), at + " ends the pass");
                        break;
                    }
                    final Frame frame = (Frame) read;
                    lines.add(CodecRoutes.line(frame));
                    assertEquals(timeMs, frame.timeMs(), at + " time");
                    if (!track.alpha()) for (int p = 3; p < frame.pixels().limit(); p += 4)
                        if (frame.pixels().get(p) != -1) throw new AssertionError(at + " is transparent in a track declared opaque");
                    timeMs += frame.durationMs();
                    if (pass == 0) recent[i % 3] = frame;
                }
                assertTrue(demuxer.seek(0L), name + " rewinds");
                if (pass == 0) first = lines;
                else assertEquals(first, lines, name + " changes after a rewind");
            }
            if (refusal == null) first.addAll(Recorded.metadata(info.metadata()));
            return new Outcome(first, refusal);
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
    private static String refused(final String name, final IOException refusal) {
        assertInstanceOf(CodecException.class, refusal, name + " refusal type");
        return Recorded.outcome(refusal);
    }

    static String info(final MediaInfo info) {
        final MediaInfo.Track track = info.video();
        return track.width() + "x" + track.height() + " " + track.format() + " frames=" + track.frameCount() + " plays=" + track.repeat() + " ms=" + info.durationMs() + " fps=" + track.fps();
    }

    // NESTED TYPES
    /** What a read gave, and the refusal it ended in or null. */
    public record Outcome(List<String> lines, IOException refusal) {}

    /** Opens a whole file. */
    @FunctionalInterface
    public interface Opener {
        /** Opens the file at the buffer's position. */
        Demuxer open(ByteBuffer file) throws IOException;
    }

    /** One step that may be refused. */
    @FunctionalInterface
    public interface Step {
        /** Runs the step. */
        Object run() throws IOException;
    }
}
