package org.watermedia.test.support;

import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.ImageMetadata;
import org.watermedia.api.codecs.ImageReader;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Packet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks that a demuxer and its decoder deliver what the old {@link ImageReader} of the same file does, by every way to read them. */
public final class CodecRoutes {
    private CodecRoutes() {}

    /** Opens a demuxer over a buffer that holds the whole file. */
    @FunctionalInterface
    public interface Opener {
        /** Opens the file. */
        Demuxer open(ByteBuffer source) throws IOException;
    }

    /**
     * Compares both routes over one file: the outcome of each frame up to the end or the first error, the size, layout,
     * repeat, duration, frame count and metadata, a reread after seek(0), frames updated in place, packets decoded after
     * the demuxer closed and the whole file as one plain packet.
     */
    public static void same(final String name, final byte[] file, final Opener opener, final Function<MediaInfo.Track, Decoder> decoders) throws IOException {
        // OLD ROUTE: ONE LINE PER FRAME WITH ITS DELAY AND HASH, THEN THE ERROR THAT ENDED IT
        final List<String> expected = new ArrayList<>();
        final List<Long> delays = new ArrayList<>();
        ImageReader old = null;
        try {
            old = CodecsAPI.reader(ByteBuffer.wrap(file));
            while (old.hasNext()) {
                final ByteBuffer frame = old.next();
                expected.add(old.width() + "x" + old.height() + " " + old.pixelFormat() + " " + old.delay() + " " + hash(frame));
                delays.add(old.delay());
            }
        } catch (final IOException e) {
            expected.add(outcome(e));
        }

        // NEW ROUTE, FROM THE MIDDLE OF A LARGER BUFFER WHOSE POSITION STAYS
        final ByteBuffer source = ByteBuffer.allocateDirect(file.length + 5).position(5).put(file).position(5);
        final List<String> actual = new ArrayList<>();
        final List<Packet> packets = new ArrayList<>();
        MediaInfo info = null;
        try (final Demuxer demuxer = opener.open(source)) {
            info = demuxer.info();
            assertEquals(5, source.position(), name + " moved the position of its source");
            read(demuxer, actual);
            assertEquals(expected, actual, name + " frames");
            if (old != null) info(name, old, info);

            assertTrue(demuxer.seek(0L), name + " rewinds");
            final List<String> again = new ArrayList<>();
            // THREE FRAMES IN TURNS, SO EACH ONE HOLDS THE PICTURE OF TWO FRAMES BEFORE
            final Frame[] ring = new Frame[3];
            try {
                for (int f = 0; ; f++) {
                    final Frame frame = ring[f % 3] == null ? demuxer.frame() : demuxer.frame(ring[f % 3]);
                    if (frame == null) break;
                    if (ring[f % 3] != null && ring[f % 3].width() == frame.width()) assertTrue(frame.pixels() == ring[f % 3].pixels(), name + " frame " + f + " reuses the old pixels");
                    ring[f % 3] = frame;
                    again.add(line(frame));
                }
            } catch (final IOException e) {
                again.add(outcome(e));
            }
            assertEquals(expected, again, name + " frames updated in place after seek(0)");
        } catch (final IOException e) {
            actual.add(outcome(e));
            assertEquals(expected, actual, name + " refused");
        }

        if (info != null) {
            // PACKETS, DECODED WITH THE DEMUXER CLOSED. EACH ONE STARTS WHERE THE PREVIOUS ONE ENDS AND ONLY THE FIRST IS A KEY
            try (final Demuxer demuxer = opener.open(ByteBuffer.wrap(file))) {
                for (Packet packet = demuxer.packet(); packet != null; packet = demuxer.packet()) packets.add(packet);
                assertNull(demuxer.packet(), name + " stays at its end");
            }
            long timeMs = 0L;
            for (int p = 0; p < packets.size(); p++) {
                assertEquals(p == 0, packets.get(p).key(), name + " key of packet " + p);
                assertEquals(timeMs, packets.get(p).timeMs(), name + " time of packet " + p);
                if (p < delays.size()) assertEquals(delays.get(p), packets.get(p).durationMs(), name + " duration of packet " + p);
                timeMs += packets.get(p).durationMs();
            }
            try (final Decoder decoder = decoders.apply(info.video())) {
                assertEquals(expected, decode(decoder, packets), name + " packets after close()");
            }
        }

        // A COVER: A TRACK THAT KNOWS NOTHING AND ONE PLAIN PACKET, WHOSE DATA DIES WITH IT
        final MediaInfo.Track cover = MediaInfo.Track.video(3, info == null ? "GIF" : info.video().codec(), 0, 0, 0f);
        final Whole whole = new Whole(cover, file);
        try (final Decoder decoder = decoders.apply(cover)) {
            final List<String> decoded = decode(decoder, List.of(whole));
            for (int i = 0; i < Math.min(expected.size(), decoded.size()); i++) assertEquals(expected.get(i), decoded.get(i), name + " whole file, frame " + i);
            assertEquals(expected.size(), decoded.size(), name + " whole file");
            assertEquals(3, decoder.track().index(), name + " keeps the index of its track");
        }
        assertTrue(whole.closed, name + " whole file is closed");
        if (old != null) old.close();
    }

    /** Feeds every packet in order, reading what each one gives, and returns a line per frame and the error that ended it. */
    public static List<String> decode(final Decoder decoder, final List<? extends Packet> packets) {
        final List<String> out = new ArrayList<>();
        try {
            for (final Packet packet: packets) {
                decoder.packet(packet);
                for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) out.add(line(frame.download()));
            }
            decoder.packet(null);
            for (IFrame frame = decoder.frame(); frame != null; frame = decoder.frame()) out.add(line(frame.download()));
        } catch (final IOException e) {
            out.add(outcome(e));
        }
        return out;
    }

    /** Describes a frame by its size, layout, duration and pixels. */
    public static String line(final Frame frame) {
        return frame.width() + "x" + frame.height() + " " + frame.format() + " " + frame.durationMs() + " " + hash(frame.pixels());
    }

    /** Describes an error by its type and message, without the code each site owns. */
    public static String outcome(final Throwable error) {
        return error.getClass().getSimpleName() + ": " + error.getMessage().replaceAll("\\(wm_err:\\d+\\) ", "");
    }

    // UTILITY
    private static void read(final Demuxer demuxer, final List<String> out) {
        try {
            for (Frame frame = demuxer.frame(); frame != null; frame = demuxer.frame()) out.add(line(frame));
        } catch (final IOException e) {
            out.add(outcome(e));
        }
    }

    private static void info(final String name, final ImageReader old, final MediaInfo info) {
        final MediaInfo.Track track = info.video();
        assertEquals(1, info.tracks().size(), name + " tracks");
        assertEquals(old.width(), track.width(), name + " width");
        assertEquals(old.height(), track.height(), name + " height");
        assertEquals(old.pixelFormat(), track.format(), name + " layout");
        assertEquals(old.repeat(), track.repeat(), name + " repeat");
        assertEquals(old.frameCount(), track.frameCount(), name + " frame count");
        assertEquals(old.duration(), info.durationMs(), name + " duration");
        assertEquals(old.averageFps(), track.fps(), 0.001f, name + " fps");
        assertFalse(track.cover(), name + " is no cover");

        final ImageMetadata before = old.metadata();
        final MediaMetadata after = info.metadata();
        assertEquals(before.title(), after.title(), name + " title");
        assertEquals(before.description(), after.description(), name + " description");
        assertEquals(before.authors(), after.authors(), name + " authors");
        assertEquals(before.copyright(), after.copyright(), name + " copyright");
        assertEquals(before.comments(), after.comments(), name + " comments");
        assertEquals(before.creationTime(), after.creationTime(), name + " creation time");
        assertEquals(before.software(), after.software(), name + " software");
        assertEquals(before.values().keySet(), after.values().keySet(), name + " metadata keys");
        before.values().forEach((key, value) -> equal(name + " " + key, value, after.value(key)));
    }

    private static void equal(final String name, final Object expected, final Object actual) {
        if (expected instanceof final byte[] bytes) assertArrayEquals(bytes, (byte[]) actual, name);
        else if (expected instanceof final Map<?, ?> map) {
            assertEquals(map.keySet(), ((Map<?, ?>) actual).keySet(), name);
            map.forEach((key, value) -> equal(name + " " + key, value, ((Map<?, ?>) actual).get(key)));
        } else if (expected instanceof final List<?> list) {
            assertEquals(list.size(), ((List<?>) actual).size(), name);
            for (int i = 0; i < list.size(); i++) equal(name + " " + i, list.get(i), ((List<?>) actual).get(i));
        } else assertEquals(expected, actual, name);
    }

    // HARDWARE CRC: THE HOSTILE CANVASES ARE HUNDREDS OF MEGAPIXELS PER PASS
    private static String hash(final ByteBuffer pixels) {
        final CRC32C crc = new CRC32C();
        crc.update(pixels.duplicate());
        return Long.toHexString(crc.getValue());
    }

    // NESTED TYPES
    /** A whole file as one plain packet whose bytes turn into garbage once it closes, as the ones FFmpeg owns do. */
    public static final class Whole extends Packet {
        private final ByteBuffer bytes;
        private boolean closed;

        /** Copies the file into its own buffer. */
        public Whole(final MediaInfo.Track track, final byte[] file) { this(track, ByteBuffer.allocateDirect(file.length).put(file).flip()); }

        private Whole(final MediaInfo.Track track, final ByteBuffer bytes) {
            super(track, bytes, 0L, 0L, true);
            this.bytes = bytes;
        }

        /** Returns whether its decoder is done with it. */
        public boolean closed() { return this.closed; }

        @Override
        public void close() {
            this.closed = true;
            for (int i = 0; i < this.bytes.limit(); i++) this.bytes.put(i, (byte) 0x55);
        }
    }
}
