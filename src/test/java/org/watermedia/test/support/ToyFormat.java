package org.watermedia.test.support;

import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Formats a mod would register, one per kind of media: a header, then frames of one flat color or seconds of one level. Every
 * decoder and packet is counted, so a test can tell what a player left open. FFmpeg never sees them.
 */
public final class ToyFormat {
    /** Side of its pictures in pixels. */
    public static final int SIZE = 16;
    /** Sound frames per second, mono 16-bit. */
    public static final int RATE_HZ = 48_000;
    /** Packets handed out and not closed yet. */
    public static final AtomicInteger PACKETS = new AtomicInteger();
    /** Decoders and demuxers open now. */
    public static final AtomicInteger OPEN = new AtomicInteger();
    /** What each picture takes to decode in milliseconds, for a decoder that cannot keep up. */
    public static volatile long decodeMs;
    /** Pictures decoded, and what the slowest one took in milliseconds: on a busy host it is more than {@link #decodeMs}. */
    public static final AtomicInteger DECODED = new AtomicInteger();
    public static volatile long slowestMs;
    /** Seeks its demuxers were asked for. */
    public static final AtomicInteger SEEKS = new AtomicInteger();
    /** The pictures that have sound, and the bytes each packet carries besides its number. */
    public static volatile int soundFrom = 0, soundUntil = Integer.MAX_VALUE, padding = 0;
    /** Whether a drained decoder fails when it is asked for another picture, and whether pictures come without a time. */
    public static volatile boolean drainFails, timeless;
    private static final String PICTURE = "WMTOYPICTURE";
    private static final String STILL = "WMTOYSTILL";
    private static final String SOUND = "WMTOYSOUND";
    private static boolean registered;

    private ToyFormat() {}

    /** Puts every option back. */
    public static void reset() {
        soundFrom = padding = 0;
        soundUntil = Integer.MAX_VALUE;
        drainFails = timeless = false;
        SEEKS.set(0);
        DECODED.set(0);
        slowestMs = decodeMs = 0L;
    }

    /** Spends what a picture takes to decode, busy as a decoder is: macOS lets a sleep last several times as long. */
    public static void work() {
        final long started = System.nanoTime(), lengthNanos = decodeMs * 1_000_000L;
        while (System.nanoTime() - started < lengthNanos) Thread.onSpinWait();
        slowestMs = Math.max(slowestMs, (System.nanoTime() - started) / 1_000_000L);
    }

    /** Registers the formats once per JVM. */
    public static synchronized void register() {
        if (registered) return;
        registered = true;
        CodecsAPI.register(PICTURE, MediaType.VIDEO, PictureDecoder.class, null);
        CodecsAPI.register(STILL, MediaType.IMAGE, PictureDecoder.class, null);
        CodecsAPI.register(SOUND, MediaType.AUDIO, SoundDecoder.class, null);
        CodecsAPI.register(new Muldex("WMTOYV", PICTURE, SOUND), MediaType.VIDEO, magic(MediaType.VIDEO), Source.class, null);
        CodecsAPI.register(new Muldex("WMTOYI", STILL), MediaType.IMAGE, magic(MediaType.IMAGE), Source.class, null);
        CodecsAPI.register(new Muldex("WMTOYA", SOUND), MediaType.AUDIO, magic(MediaType.AUDIO), Source.class, null);
    }

    /** Writes a media of a kind with {@code frames} pictures of {@code frameMs} each, and as much sound when it has any. */
    public static Path write(final Path file, final MediaType kind, final int frames, final int frameMs) throws IOException {
        // FILLED TO OUTGROW THE HEAD A READER PROBES
        return Files.write(file, ByteBuffer.allocate(100_000).put(magic(kind)).putInt(frames).putInt(frameMs).array());
    }

    private static byte[] magic(final MediaType kind) { return ("WMTOY-" + kind.name().charAt(0)).getBytes(StandardCharsets.US_ASCII); }

    /** Reads it: a keyframe every ten pictures, and the sound of each picture behind it. A length that is a multiple of 7 pictures cannot seek, one of 11 is not stated, and one of 13 has 20 more packets of sound past it. */
    public static final class Source extends Demuxer {
        private final int frames, frameMs;
        private final MediaInfo.Track picture, sound;
        private final MediaInfo info;
        private int next; // TWICE THE PICTURE, PLUS ONE FOR ITS SOUND

        /** Opens a source from its bytes. */
        public Source(final ByteBuffer source) {
            final char kind = (char) source.get(source.position() + 6);
            this.frames = source.getInt(source.position() + 7);
            this.frameMs = source.getInt(source.position() + 11);
            final List<MediaInfo.Track> tracks = new ArrayList<>();
            // NOTHING BUT THE SIZE, AS A SMALL FORMAT WOULD STATE
            this.picture = kind == 'A' ? null : MediaInfo.Track.video(0, kind == 'V' ? PICTURE : STILL, SIZE, SIZE, kind == 'V' ? 1_000f / this.frameMs : 0f);
            if (this.picture != null) tracks.add(this.picture);
            this.sound = kind == 'I' ? null : MediaInfo.Track.audio(tracks.size(), SOUND, RATE_HZ, 1);
            if (this.sound != null) tracks.add(this.sound);
            this.info = new MediaInfo(new Muldex("WMTOY" + kind), kind == 'I' || this.frames % 11 == 0 ? 0L : (long) this.frames * this.frameMs, tracks, null);
            OPEN.incrementAndGet();
        }

        @Override
        public MediaInfo info() { return this.info; }

        @Override
        protected Packet read() {
            while (this.next < (this.frames + (this.frames % 13 == 0 ? 20 : 0)) * 2) {
                final int index = this.next / 2;
                final boolean second = (this.next++ & 1) == 1;
                final MediaInfo.Track track = second ? this.sound : index < this.frames ? this.picture : null;
                if (track == null || second && (index < soundFrom || index >= soundUntil)) continue;
                PACKETS.incrementAndGet();
                return new Packet(track, ByteBuffer.allocate(4 + padding).putInt(0, index), (long) index * this.frameMs, this.frameMs, second || index % 10 == 0) {
                    private boolean closed;

                    @Override
                    public void close() {
                        if (!this.closed) PACKETS.decrementAndGet();
                        this.closed = true;
                    }
                };
            }
            return null;
        }

        @Override
        protected boolean move(final long timeMs) {
            SEEKS.incrementAndGet();
            if (this.frames % 7 == 0) return false;
            this.next = (int) Math.min(this.frames, timeMs / this.frameMs) / 10 * 20;
            return true;
        }

        @Override
        protected void free() { OPEN.decrementAndGet(); }
    }

    /** Gives a flat gray picture as bright as its number, in heap memory. */
    public static final class PictureDecoder extends Decoder {
        private Packet packet;
        private boolean drained;

        /** Opens the decoder of a track. */
        public PictureDecoder(final MediaInfo.Track track) {
            super(track);
            OPEN.incrementAndGet();
        }

        @Override
        public void packet(final Packet packet) {
            if (this.drained) {
                if (packet != null) packet.close();
                throw new IllegalStateException("drained");
            }
            this.drained = packet == null;
            if (packet != null) this.packet = packet;
        }

        @Override
        public IFrame frame() {
            if (this.packet == null && this.drained && drainFails) throw new IllegalStateException("it cannot drain");
            if (this.packet == null) return null;
            if (decodeMs > 0L) work();
            DECODED.incrementAndGet();
            try (final Packet packet = this.packet) {
                this.packet = null;
                final ByteBuffer pixels = ByteBuffer.allocate(SIZE * SIZE * 4);
                for (int i = 0; i < pixels.capacity(); i++) pixels.put(i, i % 4 == 3 ? (byte) 0xFF : (byte) packet.data().getInt(0));
                final Frame frame = Frame.of(pixels, SIZE, SIZE, PixelFormat.BGRA);
                return new Frame(frame.pixels(), SIZE, SIZE, frame.format(), 8, frame.color(), timeless ? Frame.NO_TIME : packet.timeMs(), packet.durationMs());
            }
        }

        @Override
        public void flush() {
            if (this.packet != null) this.packet.close();
            this.packet = null;
            this.drained = false;
        }

        @Override
        public void close() {
            this.flush();
            OPEN.decrementAndGet();
        }
    }

    /** Gives a steady level for as long as its packet lasts. */
    public static final class SoundDecoder extends Decoder {
        private Packet packet;

        /** Opens the decoder of a track. */
        public SoundDecoder(final MediaInfo.Track track) {
            super(track);
            OPEN.incrementAndGet();
        }

        @Override
        public void packet(final Packet packet) { this.packet = packet; }

        @Override
        public Samples samples() {
            if (this.packet == null) return null;
            try (final Packet packet = this.packet) {
                this.packet = null;
                final ByteBuffer pcm = ByteBuffer.allocate((int) (RATE_HZ * packet.durationMs() / 1_000L) * 2).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < pcm.capacity(); i += 2) pcm.putShort(i, (short) 5_000);
                return new Samples(pcm, SampleType.S16, RATE_HZ, 1, packet.timeMs());
            }
        }

        @Override
        public void flush() {
            if (this.packet != null) this.packet.close();
            this.packet = null;
        }

        @Override
        public void close() {
            this.flush();
            OPEN.decrementAndGet();
        }
    }
}
