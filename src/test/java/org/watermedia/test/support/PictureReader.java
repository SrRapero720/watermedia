package org.watermedia.test.support;

import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Walks an image file picture by picture through its {@link Demuxer}, with the facts a test asks of the whole file at hand. */
public final class PictureReader implements Closeable {
    private final ByteBuffer file;
    private final Demuxer demuxer;
    private final MediaInfo.Track track;
    private final PixelFormat format;
    private Frame ahead;            // READ BY hasNext() FOR THE NEXT next()
    private IOException refusal;    // WHAT hasNext() RAN INTO, WHICH next() THROWS
    private long delay;

    private PictureReader(final ByteBuffer file, final Demuxer demuxer, final PixelFormat format) {
        this.file = file;
        this.demuxer = demuxer;
        this.track = demuxer.info().video();
        this.format = format == null ? this.track.format() : format;
        if (format != null) demuxer.resample(Resampler.frames(format));
    }

    /** Opens a whole file in its own layout. */
    public static PictureReader open(final byte[] file) throws IOException { return open(ByteBuffer.wrap(file), null); }
    /** Opens a buffer from its position in its own layout. */
    public static PictureReader open(final ByteBuffer file) throws IOException { return open(file, null); }
    /** Opens a whole file whose pictures come in a layout, its own when null. */
    public static PictureReader open(final byte[] file, final PixelFormat format) throws IOException { return open(ByteBuffer.wrap(file), format); }
    /** Opens a buffer from its position whose pictures come in a layout, its own when null. */
    public static PictureReader open(final ByteBuffer file, final PixelFormat format) throws IOException { return new PictureReader(file, CodecsAPI.demuxer(file), format); }

    public int width() { return this.track.width(); }
    public int height() { return this.track.height(); }
    public PixelFormat pixelFormat() { return this.format; }
    public int frameCount() { return this.track.frameCount(); }
    public int repeat() { return this.track.repeat(); }
    public float averageFps() { return this.track.fps(); }
    public long duration() { return this.demuxer.info().durationMs(); }
    public MediaMetadata metadata() { return this.demuxer.info().metadata(); }
    /** Returns the demuxer behind this reader. */
    public Demuxer demuxer() { return this.demuxer; }
    /** Returns how long the picture of the last {@link #next()} lasts. */
    public long delay() { return this.delay; }

    /** Returns how long each picture lasts, as the packets of the file state it without decoding them. */
    public long[] delays() throws IOException {
        final List<Long> out = new ArrayList<>();
        try (final Demuxer packets = CodecsAPI.demuxer(this.file)) {
            for (Packet packet; (packet = packets.packet()) != null; packet.close()) out.add(packet.durationMs());
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    /** Returns whether another picture, or the refusal of one, comes. */
    public boolean hasNext() {
        if (this.ahead != null || this.refusal != null) return true;
        try { this.ahead = this.demuxer.frame(); }
        catch (final IOException e) { this.refusal = e; }
        return this.ahead != null || this.refusal != null;
    }

    /** Returns the pixels of the next picture, or throws why there is none. */
    public ByteBuffer next() throws IOException {
        if (this.refusal == null && this.ahead == null) this.ahead = this.demuxer.frame();
        final IOException failure = this.refusal;
        this.refusal = null;
        if (failure != null) throw failure;
        assertTrue(this.ahead != null, "no picture is left");
        final Frame frame = this.ahead;
        this.ahead = null;
        this.delay = frame.durationMs();
        return frame.pixels();
    }

    /** Goes back to the first picture. */
    public boolean reset() throws IOException {
        this.ahead = null;
        this.refusal = null;
        return this.demuxer.seek(0L);
    }

    /** Reads every picture left. */
    public ImageData readAll() throws IOException {
        final List<Frame> frames = new ArrayList<>();
        while (this.hasNext()) {
            final ByteBuffer pixels = this.next();
            frames.add(new Frame(pixels, this.width(), this.height(), this.format, 8, Colorimetry.SRGB, Frame.NO_TIME, this.delay));
        }
        return ImageData.of(frames, this.repeat());
    }

    /** Returns how long each picture of an image lasts. */
    public static long[] delays(final ImageData image) { return image.frames().stream().mapToLong(Frame::durationMs).toArray(); }

    /** Decodes every picture, replays the file twice from its start and returns the SHA-256 of each picture of the first pass. */
    public static List<byte[]> verify(final PictureReader reader, final String name) throws IOException {
        final long[] delays = reader.delays();
        final List<byte[]> first = reader.hashes(name, delays);
        assertFalse(first.isEmpty(), "No frames decoded for " + name);
        for (int pass = 1; pass <= 2; pass++) {
            assertTrue(reader.reset(), "rewind " + pass + " must be supported for " + name);
            final List<byte[]> replay = reader.hashes(name, delays);
            assertEquals(first.size(), replay.size(), "Frame count changed after a rewind for " + name);
            for (int i = 0; i < first.size(); i++) assertArrayEquals(first.get(i), replay.get(i), "Frame " + i + " not byte-identical after a rewind for " + name);
        }
        return first;
    }

    @Override
    public void close() { this.demuxer.close(); }

    // UTILITY
    // HASHES INSTEAD OF COPIES: LARGE FIXTURES TIMES THREE PASSES WOULD EXHAUST THE DIRECT MEMORY OF THE TEST JVM. EVERY PICTURE
    // MUST ALSO BE TIGHTLY PACKED IN ITS LAYOUT AND LAST WHAT ITS PACKET SAYS
    private List<byte[]> hashes(final String name, final long[] delays) throws IOException {
        final MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (final NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
        final List<byte[]> out = new ArrayList<>();
        while (this.hasNext()) {
            final ByteBuffer frame = this.next();
            assertEquals(this.format.frameBytes(this.width(), this.height(), 8), frame.remaining(), "Frame " + out.size() + " size of " + name);
            assertEquals(delays[out.size()], this.delay, "Frame " + out.size() + " delay of " + name);
            sha.update(frame.duplicate());
            out.add(sha.digest());
        }
        return out;
    }
}
