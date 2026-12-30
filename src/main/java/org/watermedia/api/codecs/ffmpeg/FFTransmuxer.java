package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.Warning;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.Warnings;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Turns a source into a file of FFmpeg: the tracks the format carries are copied packet by packet and the rest encoded again,
 * the sound from another source if asked. {@link #run()} works on its thread, and {@link #abort()} stops it from any other.
 */
public final class FFTransmuxer implements Closeable {
    private static final Marker IT = MarkerManager.getMarker(FFTransmuxer.class.getSimpleName());
    private static final long PROGRESS_STEP_NS = 200_000_000L; // AT MOST FIVE PROGRESS CALLS A SECOND
    private static final float DEFAULT_FPS = 30f;              // RATE OF A VIDEO THAT STATES NONE

    private final Source main, side;                           // side CARRIES THE SOUND WHEN NOT NULL
    private final Muldex muldex;
    private final Encoding encoding;
    private final Path file;
    private final OutputStream out;
    private final FFAbort abort;
    private final Warnings warnings = new Warnings();
    private final Lane video = new Lane(false), audio = new Lane(true);
    private volatile Runnable progressed;
    private volatile float progress;
    private volatile String encoder;
    private boolean ran;

    // RUN
    private FFMuxer muxer;
    private long durationMs;
    private long packets;
    private long notifiedNs;

    /** Checks the target, exactly one of {@code file} and {@code out}, without opening anything; {@code sound} may be null. */
    public FFTransmuxer(final Source main, final Source sound, final Muldex muldex, final Encoding encoding, final Path file, final OutputStream out) throws IOException {
        this.main = main;
        this.side = sound;
        this.muldex = muldex;
        this.encoding = encoding == null ? Encoding.DEFAULT : encoding;
        this.file = file;
        this.out = out;
        try {
            if (main == null || muldex == null || (file == null) == (out == null)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTRANS_NULL) + "Failed to create the transmuxer due to null source, format or target");
            if (file != null && file.toAbsolutePath().getFileName() == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTRANS_ROOT) + "Failed to create the transmuxer, the target is no file: " + file);
            if (FFMuxer.format(muldex) == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTRANS_FORMAT) + "Failed to create the transmuxer, FFmpeg does not write " + muldex);
            if (!CodecsAPI.ffmpegLoaded()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFTRANS_NO_FFMPEG) + "Failed to create the transmuxer due to unavailable FFmpeg");
            this.abort = new FFAbort();
        } catch (final IOException | RuntimeException | Error e) {
            IOTool.closeQuietly(main);
            IOTool.closeQuietly(sound);
            IOTool.closeQuietly(out);
            throw e;
        }
    }

    // INTERNAL API
    /** Names the codecs the picture may have, in preference order: a source in one of them is copied, any other encoded into the first available. */
    public void video(final String... codecs) { this.choose(this.video, codecs); }

    /** Names the codecs the sound may have, in preference order: a source in one of them is copied, any other encoded into the first available. */
    public void audio(final String... codecs) { this.choose(this.audio, codecs); }

    /** Leaves the picture out; with a separate sound the main source is never opened. */
    public void dropVideo() { this.video.wanted = false; }

    /** Leaves the sound out. */
    public void dropAudio() { this.audio.wanted = false; }

    /** Sets what runs on the thread of {@link #run()} as the file advances, five times a second at most. */
    public void progressed(final Runnable listener) { this.progressed = listener; }

    /** Returns the written share of the media, 0 to 1; it stays 0 for one of unknown length. */
    public float progress() { return this.progress; }

    /** Returns the name of the video encoder that opened, or null while there is none. */
    public String encoder() { return this.encoder; }

    /** Returns the live, read-only list of what the file could not honor. */
    public List<Warning> warnings() { return this.warnings.view(); }

    /** Stops the run for good from any thread, waking an open or a read blocked on the network; no file is left. */
    public void abort() { this.abort.abort(); }

    /**
     * Writes the file, blocking until it is finished.
     *
     * @return whether it was written; false after {@link #abort()}
     * @throws IllegalStateException on a second run
     * @throws IOException           when a source, a codec or the target fails; no file is left
     */
    public synchronized boolean run() throws IOException {
        if (this.ran) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTRANS_RERUN) + "Failed to run the transmuxer, it already ran or is closed");
        this.ran = true;
        try {
            if (this.abort.aborted()) return false;
            this.open();
            this.pump();
            if (this.abort.aborted()) return false;
            if (this.packets == 0L) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRANS_EMPTY) + "Failed to transmux due to no packets, the media is empty or its codec is unsupported");
            this.muxer.close();
            this.progress = 1f;
            return true;
        } catch (final IOException | RuntimeException e) {
            // AN ABORT THAT CUT A CALL SHORT IS NO FAILURE
            if (this.abort.aborted()) return false;
            throw e;
        } finally {
            this.free();
        }
    }

    /** Aborts a run in progress and waits for it, or closes the sources and the target of one that never ran. */
    @Override
    public void close() {
        this.abort();
        synchronized (this) {
            if (this.ran) return;
            this.ran = true;
            this.free();
        }
    }

    // PRIVATE HELPERS
    private void choose(final Lane lane, final String... codecs) {
        final List<String> chosen = new ArrayList<>();
        if (codecs != null) for (final String codec: codecs) {
            final String name = codec == null ? "" : codec.strip().toUpperCase(Locale.ROOT);
            if (!this.muldex.codecs().contains(name) || lane.sound != (Codec.kind(name) == MediaType.AUDIO))
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTRANS_CODEC) + "Failed to choose the " + lane + " codec, " + this.muldex + " cannot carry it in " + codec + ", only " + this.muldex.codecs());
            chosen.add(name);
        }
        lane.codecs = chosen;
        lane.wanted = true;
        lane.required = !chosen.isEmpty(); // NONE NAMED IS THE DEFAULT: WHAT THE SOURCE HAS
    }

    // OPENS THE SOURCES THE FILE NEEDS AND DECIDES WHAT IS COPIED
    private void open() throws IOException {
        final boolean pictures = this.muldex.codecs().stream().anyMatch(codec -> Codec.kind(codec) != MediaType.AUDIO);
        if (!pictures) this.video.wanted = false;
        if (!this.video.wanted && !this.audio.wanted) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRANS_NOTHING) + "Failed to transmux, neither the picture nor the sound was asked for");
        final boolean separate = this.side != null && this.audio.wanted;
        final Demuxer first = this.video.wanted || !separate ? this.main.open(this.abort) : null;
        this.video.demuxer = first;
        this.audio.demuxer = first;
        if (separate) {
            this.audio.demuxer = null; // NOT OPENED TWICE, NOR CLOSED TWICE WHEN THIS FAILS
            this.audio.demuxer = this.side.open(this.abort);
        }

        for (final Lane lane: new Lane[] { this.video, this.audio }) {
            if (!lane.wanted) continue;
            final MediaInfo info = lane.demuxer.info();
            lane.track = lane.sound ? info.audio() : info.video();
            if (lane.track == null && lane.required) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRANS_MISSING) + "Failed to transmux due to no " + lane + " track in the source");
            if (lane.track != null) this.durationMs = Math.max(this.durationMs, info.durationMs());
        }
        if (this.video.track == null && this.audio.track == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRANS_NO_TRACKS) + "Failed to transmux, " + this.muldex + " carries no track of the source");
        if (this.video.demuxer != this.audio.demuxer || this.video.track == null || this.audio.track == null) {
            if (this.video.track != null) this.video.demuxer.select(this.video.track);
            if (this.audio.track != null) this.audio.demuxer.select(this.audio.track);
        } else this.video.demuxer.select(this.video.track, this.audio.track);

        // THE TAGS OF THE SOURCE WHEN THE CALLER GIVES NONE. ITS TURN AND ITS SPHERE ARE NOT AMONG THEM, AS THEY COME WITH THE TRACK
        Encoding described = this.encoding;
        if (described.metadata().empty()) {
            final MediaMetadata source = (this.video.track != null ? this.video : this.audio).demuxer.info().metadata();
            final MediaMetadata tags = new MediaMetadata().title(source.title()).description(source.description()).copyright(source.copyright()).creationTime(source.creationTime())
                    .album(source.album()).genre(source.genre());
            source.authors().forEach(tags::author);
            source.comments().forEach(tags::comment);
            described = described.metadata(tags);
        }
        this.muxer = new FFMuxer(this.muldex, this.file, this.out, described, this.abort);

        for (final Lane lane: new Lane[] { this.video, this.audio }) {
            if (lane.track == null) continue;
            // A TARGET SIZE, QUALITY OR RATE ONLY COMES OUT OF AN ENCODE, AND SO DOES TRANSPARENCY THE COPY WOULD NOT KEEP. PACKETS THAT ARE NOT OF FFMPEG
            // ONLY MEAN SOMETHING TO THE DECODER OF THEIR FORMAT
            final boolean faster = this.encoding.fps() > 0f && (lane.track.fps() <= 0f || lane.track.fps() > this.encoding.fps());
            final boolean opaque = this.encoding.alpha() && !(lane.track.alpha() && FFEncoder.transparent(lane.track.codec(), this.muldex));
            final boolean encode = !(lane.track instanceof FFTrack)
                    || (lane.sound ? this.encoding.audioBitrate() > 0L : this.encoding.quality() >= 0 || this.encoding.bitrate() > 0L || this.encoding.lossless() || faster || opaque);
            if (!encode && (lane.codecs.isEmpty() || lane.codecs.contains(lane.track.codec())) && this.muxer.carries(lane.track)) this.muxer.track(lane.track);
            else this.encode(lane);
            LOGGER.debug(IT, "{} {} into {}: {}", lane, lane.track, this.muldex, lane.encoder == null ? "copied" : lane.encoder.track());
        }
    }

    // OPENS THE DECODER OF A TRACK AND THE FIRST ENCODER OF ITS LIST, OR OF THE FORMAT, THAT IS HERE AND CAN HONOR THE ENCODING
    private void encode(final Lane lane) throws IOException {
        final MediaInfo.Track from = lane.track;
        final FFTrack own = from instanceof final FFTrack track ? track : null;
        // A SOURCE THAT STATES NO RATE MAY PASS ANY LIMIT
        lane.limit = !lane.sound && this.encoding.fps() > 0f && (from.fps() <= 0f || this.encoding.fps() < from.fps()) ? this.encoding.fps() : 0f;
        final float rate = lane.limit > 0f ? lane.limit : from.fps() > 0f ? from.fps() : DEFAULT_FPS;
        UnsupportedFormatException refused = null;
        for (final String codec: lane.codecs.isEmpty() ? this.muldex.codecs() : lane.codecs) {
            if (lane.encoder != null || lane.sound != (Codec.kind(codec) == MediaType.AUDIO) || !Registry.encodes(this.muldex, codec)) continue;
            final MediaInfo.Track wanted = lane.sound
                    ? new MediaInfo.Track(0, codec, MediaType.AUDIO, 0, 0, null, 0, null, false, false, 0f, 0, 0, from.sampleRate(), from.channels(), 0L, from.language(), null)
                    : new MediaInfo.Track(0, codec, MediaType.VIDEO, from.width(), from.height(), from.format(), Math.max(8, from.bits()), from.color() == null ? Colorimetry.BT709 : from.color(),
                            this.encoding.alpha(), false, rate, 0, 1, 0, 0, 0L, from.language(), null);
            // FFMPEG'S GETS WHAT ONLY A TRACK OF ITS OWN STATES. ANY OTHER ONE IS WHAT A MOD REGISTERED
            try { lane.encoder = FFCodecs.encodes(codec) ? new FFEncoder(wanted, this.encoding, this.muldex, own) : Registry.encoder(this.muldex, wanted, this.encoding); }
            catch (final UnsupportedFormatException e) { refused = e; }
        }
        if (lane.encoder == null) throw refused != null ? refused : new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFTRANS_NO_ENCODER) + "Failed to encode the " + lane + " of " + this.muldex + ", this install encodes " + this.muldex.encoders());
        // THE FRAMES STAY IN FFMPEG'S MEMORY, SO ONE THE ENCODER TAKES AS IT IS IS NEVER COPIED
        lane.decoder = own != null && lane.demuxer instanceof FFDemuxer ? FFDecoder.open(own, new FFDecoder.Target(true, false, 0, null), this.warnings) : lane.demuxer.decoder(from);
        final MediaInfo.Track declared = this.muxer.track(lane.encoder.track());
        if (lane.encoder instanceof final FFEncoder ffmpeg) ffmpeg.abort = this.abort;
        if (lane.sound) return;
        this.encoder = lane.encoder instanceof final FFEncoder ffmpeg ? ffmpeg.encoderName() : declared.codec();
        if (declared.width() != from.width() || declared.height() != from.height())
            this.warnings.add(IT, WaterMedia.WARN_MUXER_ODD_SIZE, declared.codec() + " needs even sides: " + from.width() + "x" + from.height() + " is stretched to " + declared.width() + "x" + declared.height());
        if (declared.bits() < from.bits())
            this.warnings.add(IT, WaterMedia.WARN_MUXER_DEPTH, declared.codec() + " cannot carry " + from.bits() + " bits here, the video is written in " + declared.bits());
    }

    // READS EVERY SOURCE TO ITS END. THE ONE BEHIND IN TIME IS READ NEXT, SO THE MUXER INTERLEAVES A FEW PACKETS AND NEVER HOLDS A WHOLE TRACK
    private void pump() throws IOException {
        this.notifiedNs = System.nanoTime() - PROGRESS_STEP_NS;
        final boolean shared = this.video.track != null && this.audio.track != null && this.video.demuxer == this.audio.demuxer;
        boolean pictures = this.video.track != null;
        boolean sound = this.audio.track != null && !shared;
        while (pictures || sound) {
            if (this.abort.aborted()) return;
            final Lane read = !pictures || sound && this.audio.clockMs <= this.video.clockMs ? this.audio : this.video;
            final Packet packet = read.demuxer.packet();
            if (packet == null) {
                // THE END OF A SOURCE: ITS DECODERS GIVE THE FRAMES THEY STILL HOLD AND ITS ENCODERS WHAT THEY LOOKED AHEAD
                if (read == this.video) pictures = false;
                else sound = false;
                this.feed(read, null);
                if (shared) this.feed(this.audio, null);
                continue;
            }
            final Lane lane = packet.track() == this.video.track ? this.video : this.audio;
            if (packet.decodeMs() != Frame.NO_TIME) read.clockMs = packet.decodeMs();
            this.feed(lane, packet);
        }
    }

    // ONE PACKET OF A TRACK, OR NULL AT ITS END: COPIED AS IT IS, OR DECODED AND ENCODED AGAIN
    private void feed(final Lane lane, final Packet packet) throws IOException {
        if (lane.encoder == null) {
            if (packet != null) this.write(packet);
            return;
        }
        lane.decoder.packet(packet);
        if (lane.sound) for (Samples block; (block = lane.decoder.samples()) != null; this.drain(lane)) lane.encoder.samples(block);
        else for (IFrame frame; (frame = lane.decoder.frame()) != null; this.drain(lane)) {
            try {
                if (this.abort.aborted()) return;
                // THE EXACT TIME OF FFMPEG'S FRAMES, WHICH MILLISECONDS WOULD ROUND
                final long us = frame instanceof final FFFrame own && own.timeUs != Frame.NO_TIME ? own.timeUs : frame.timeMs() == Frame.NO_TIME ? lane.nextUs : frame.timeMs() * 1_000L;
                lane.nextUs = us + Math.max(1L, frame.durationMs()) * 1_000L;
                // THE FIRST FRAME OF EACH SLOT OF THE LIMIT STAYS AND THE REST OF THE SLOT IS DROPPED. FORMATS ROUND THEIR TIMES, SOME TO
                // MILLISECONDS, SO THE ONE THAT OPENS A SLOT MAY COME THAT MUCH BEFORE IT
                if (lane.limit > 0f) {
                    final long slot = (long) Math.floor((Math.max(0L, us) + 1_000L) * (double) lane.limit / 1_000_000.0);
                    if (slot <= lane.slot) continue;
                    lane.slot = slot;
                }
                final long durationMs = lane.limit > 0f ? 0L : frame.durationMs();
                if (lane.encoder instanceof final FFEncoder own) {
                    own.frame(frame, Math.max(0L, us), durationMs * 1_000L);
                    continue;
                }
                // A REGISTERED ONE TAKES MILLISECONDS THAT GROW
                final Frame ram = frame.download();
                lane.lastMs = Math.max(lane.lastMs + 1L, Math.max(0L, us) / 1_000L);
                lane.encoder.frame(new Frame(ram.pixels(), ram.width(), ram.height(), ram.format(), ram.bits(), ram.color(), lane.lastMs, durationMs));
            } finally {
                if (frame instanceof final VirtualFrame virtual) virtual.close();
            }
        }
        if (packet != null) return;
        if (lane.sound) lane.encoder.samples(null);
        else lane.encoder.frame(null);
        this.drain(lane);
    }

    private void drain(final Lane lane) throws IOException {
        for (Packet packet; (packet = lane.encoder.packet()) != null;) this.write(packet);
    }

    private void write(final Packet packet) throws IOException {
        final long timeMs = packet.timeMs();
        this.muxer.packet(packet);
        this.packets++;
        if (timeMs != Frame.NO_TIME && this.durationMs > 0L) this.progress = Math.max(this.progress, Math.min(1f, timeMs / (float) this.durationMs));
        final Runnable listener = this.progressed;
        final long now = System.nanoTime();
        if (listener == null || now - this.notifiedNs < PROGRESS_STEP_NS) return;
        this.notifiedNs = now;
        listener.run();
    }

    // FREES EVERYTHING. THE MUXER DROPS THE FILE UNLESS IT FINISHED
    private void free() {
        for (final Lane lane: new Lane[] { this.video, this.audio }) {
            if (lane.encoder != null) lane.encoder.close();
            if (lane.decoder != null) lane.decoder.close();
            if (lane.demuxer != null) lane.demuxer.close();
        }
        if (this.muxer != null) this.muxer.abort();
        else IOTool.closeQuietly(this.out);
        IOTool.closeQuietly(this.main);
        IOTool.closeQuietly(this.side);
    }

    // NESTED TYPES
    /** Where a transmux reads from, opened inside {@link #run()}. Closing it frees what was never opened. */
    @FunctionalInterface
    public interface Source extends Closeable {
        /** Opens it; one of FFmpeg takes {@code abort}, so stopping the run also cuts the open. */
        Demuxer open(FFAbort abort) throws IOException;

        @Override
        default void close() throws IOException {}

        /** Returns an address with its request headers. */
        static Source of(final URI uri, final HttpHeaders headers) { return abort -> new FFDemuxer(FFSource.open(uri, headers, abort)); }

        /** Returns a file. */
        static Source of(final Path path) { return abort -> new FFDemuxer(FFSource.open(path, null, abort)); }

        /** Returns a buffer, read from its position. */
        static Source of(final ByteBuffer data) { return abort -> new FFDemuxer(FFSource.open(data, null, abort)); }

        /** Returns a stream, which is closed in the end, opened or not. */
        static Source of(final InputStream stream) {
            return new Source() {
                @Override public Demuxer open(final FFAbort abort) throws IOException { return new FFDemuxer(FFSource.open(stream, null, abort)); }
                @Override public void close() throws IOException { stream.close(); }
            };
        }
    }

    // THE PICTURE OR THE SOUND ON ITS WAY: WHAT WAS ASKED FOR IT, WHERE IT COMES FROM AND, UNLESS IT IS COPIED, ITS CODECS
    private static final class Lane {
        private final boolean sound;
        private boolean wanted = true, required;
        private List<String> codecs = List.of();
        private Demuxer demuxer;
        private MediaInfo.Track track;
        private Decoder decoder;
        private Encoder encoder;
        private long clockMs = Long.MIN_VALUE;
        private long nextUs;
        private long lastMs = -1L;
        private float limit;
        private long slot = -1L;

        private Lane(final boolean sound) { this.sound = sound; }

        @Override public String toString() { return this.sound ? "audio" : "video"; }
    }
}
