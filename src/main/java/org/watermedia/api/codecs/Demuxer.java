package org.watermedia.api.codecs;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.Warning;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.Warnings;

import java.io.Closeable;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads a source: its tracks, its packets, and decoded pictures and sound on demand.
 *
 * <p>Read either packets, for your own decoders and threads, or pictures and sound, never both. It is used from one thread
 * at a time; {@link #close()} may come from any other, cuts the read in progress and waits for it. Times count from the
 * start of the source.
 */
public abstract class Demuxer implements Closeable {
    private static final Marker IT = MarkerManager.getMarker(Demuxer.class.getSimpleName());
    private static final int RECENT = 16;                   // LATEST FRAMES frame(Frame) CAN UPDATE IN PLACE
    private static final long PENDING_BYTES = 32L << 20;    // MOST PACKETS OF ONE TRACK HELD WHILE THE OTHER IS READ

    protected final Warnings warnings = new Warnings();
    // READING MODE: NOTHING YET, PACKETS FOR THE CALLER OR PICTURES AND SOUND DECODED HERE
    private boolean raw, decoded;
    private List<MediaInfo.Track> selected;
    private Stage video, sound;
    private Resampler pictures, pcm;
    private long floorMs = Frame.NO_TIME;                   // WHAT ENDS BEFORE THE LAST SEEK IS NEVER DELIVERED
    // PIXELS OF THE LATEST FRAMES AND THE PICTURE EACH HOLDS, WEAK SO A FRAME THE CALLER DROPPED IS FREED
    @SuppressWarnings("unchecked")
    private final WeakReference<ByteBuffer>[] recent = new WeakReference[RECENT];
    private final long[] recentSerial = new long[RECENT];
    private int recentNext;
    private boolean begun, freed;
    private final AtomicBoolean closed = new AtomicBoolean();

    // PUBLIC API
    /** Returns what the source holds, always the same object; readable even after {@link #close()}. */
    public abstract MediaInfo info();

    /** Picks the tracks to read, before the first read or seek. By default, the main video and audio; none reads nothing. */
    public final synchronized void select(final MediaInfo.Track... tracks) {
        this.checkOpen();
        if (this.begun) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DEMUXER_SELECT_LATE) + "Failed to select the tracks, the read already started");
        final List<MediaInfo.Track> wanted = tracks == null ? List.of() : Arrays.stream(tracks).distinct().toList();
        for (final MediaInfo.Track track: wanted) if (track == null || !this.info().tracks().contains(track))
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_SELECT_FOREIGN) + "Failed to select the track, it is not one of info().tracks(): " + track);
        this.selected = wanted;
    }

    /** Returns the next packet of the selected tracks, or null at the end. A read cut short throws. */
    public final synchronized Packet packet() throws IOException {
        this.checkOpen();
        if (this.decoded) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DEMUXER_MIXED_PACKET) + "Failed to read the packet, frame() and samples() already read this source");
        this.begin();
        this.raw = true;
        return this.next();
    }

    /** Returns the next picture of the main video track in a new buffer, or null at the end or without one. */
    public final Frame frame() throws IOException { return this.picture(null, null); }

    /** Decodes the next picture into your buffer from its position, which stays, without allocating. */
    public final Frame frame(final ByteBuffer into) throws IOException {
        if (into == null || into.isReadOnly()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_NULL_BUFFER) + "Failed to read the picture due to null or read-only buffer");
        return this.picture(into, null);
    }

    /**
     * Decodes the next picture over a frame you no longer need, writing only what changed when it is one of the last 16
     * this demuxer returned. You must not have written on its pixels, nor use it afterwards.
     */
    public final Frame frame(final Frame old) throws IOException {
        if (old == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_NULL_FRAME) + "Failed to read the picture due to null frame");
        return this.picture(null, old);
    }

    /** Returns the next block of sound of the main audio track, or null at the end or without one. */
    public final synchronized Samples samples() throws IOException {
        this.start();
        if (this.sound == null) return null;
        while (true) {
            this.checkOpen();
            Samples block = this.sound.decoder().samples();
            if (block == null) {
                if (this.sound.drained) {
                    // THE RESAMPLER GIVES ITS TAIL ONCE, AFTER THE DECODER GAVE ITS OWN
                    if (this.pcm == null || this.sound.finished) return null;
                    this.sound.finished = true;
                    final Samples tail = this.pcm.samples(null);
                    return tail.count() == 0 ? null : tail;
                }
                this.feed(this.sound);
                continue;
            }
            if (this.floorMs != Frame.NO_TIME && block.timeMs() != Frame.NO_TIME && block.timeMs() < this.floorMs) {
                // THE BLOCK THAT SPANS THE TARGET LOSES ONLY WHAT SOUNDS BEFORE IT
                final long early = this.floorMs - block.timeMs();
                if (early < 0L || early >= Integer.MAX_VALUE) continue;
                final long skip = early * block.sampleRate() / 1_000L;
                if (skip >= block.count()) continue;
                final int bytes = (int) skip * block.channels() * block.type().bytes();
                final ByteBuffer rest = block.pcm().duplicate().order(block.pcm().order());
                rest.position(rest.position() + bytes);
                block = new Samples(rest.slice().order(block.pcm().order()), block.type(), block.sampleRate(), block.channels(), this.floorMs);
            }
            if (this.pcm != null) block = this.pcm.samples(block);
            if (block.count() > 0) return block;
        }
    }

    /** Returns a new decoder for one of its tracks, to run on your own thread. It outlives this demuxer and you close it. */
    public final Decoder decoder(final MediaInfo.Track track) throws IOException {
        this.checkOpen();
        if (track == null || !this.info().tracks().contains(track)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_NULL_TRACK) + "Failed to create the decoder, the track is not one of info().tracks(): " + track);
        return this.open(track);
    }

    /** Sets what frame() or samples() deliver, before the first call; one for pictures and one for sound. The demuxer closes it. */
    public final synchronized void resample(final Resampler resampler) {
        this.checkOpen();
        if (resampler == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_NULL_RESAMPLER) + "Failed to set the resampler due to null resampler");
        if (this.raw || this.decoded) {
            resampler.close();
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DEMUXER_RESAMPLE_LATE) + "Failed to set the resampler, the read already started");
        }
        final Resampler old = resampler.pictures() ? this.pictures : this.pcm;
        if (old != null && old != resampler) old.close();
        if (resampler.pictures()) this.pictures = resampler;
        else this.pcm = resampler;
    }

    /** Moves to timeMs, false when the source cannot seek. Pictures and sound resume exactly there, packets at the keyframe before it. */
    public final synchronized boolean seek(final long timeMs) throws IOException {
        this.checkOpen();
        final long target = Math.max(0L, timeMs);
        this.begin();
        if (!this.move(target)) return false;
        this.floorMs = target;
        // THE CANVAS STARTS OVER, SO WHAT CHANGED SINCE AN EARLIER FRAME SAYS NOTHING ABOUT IT
        Arrays.fill(this.recent, null);
        if (this.video != null) this.video.reset();
        if (this.video != null && this.video.decoder instanceof final FFDecoder ffmpeg) ffmpeg.floor(target);
        if (this.sound != null) this.sound.reset();
        if (this.sound != null && this.sound.decoder instanceof final FFDecoder ffmpeg) ffmpeg.floor(target);
        if (this.pcm != null) this.pcm.flush();
        return true;
    }

    /** Returns the live, read-only list of what went wrong without stopping the read. */
    public final List<Warning> warnings() { return this.warnings.view(); }

    /** Stops the read in progress, frees everything and closes the source; a second call does nothing. */
    @Override
    public final void close() {
        if (this.closed.compareAndSet(false, true)) this.interrupt();
        synchronized (this) {
            if (this.freed) return;
            this.freed = true;
            if (this.video != null) this.video.close();
            if (this.sound != null) this.sound.close();
            if (this.pictures != null) this.pictures.close();
            if (this.pcm != null) this.pcm.close();
            this.free();
        }
    }

    // PROTECTED HOOKS
    /** Returns the next packet of any track, or null only at the real end; its track is the very object of {@link #info()}. Packets of tracks nobody selected are dropped. */
    protected abstract Packet read() throws IOException;

    /** Moves to the keyframe at or before timeMs, false when the source cannot seek. */
    protected abstract boolean move(long timeMs) throws IOException;

    /** Opens a decoder for one track. */
    protected Decoder open(final MediaInfo.Track track) throws IOException { return Registry.decoder(this.info().muldex(), track); }

    /** Learns which tracks will be read, once, before the first read or seek. */
    protected void selected(final List<MediaInfo.Track> tracks) {}

    /** Cuts the read in progress short, from any thread. Everything after it is a close. */
    protected void interrupt() {}

    /** Frees what the demuxer holds and closes its source; called once, with no read in progress. */
    protected void free() {}

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed.get()) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DEMUXER_CLOSED) + "Failed to use the demuxer, it is closed");
    }

    // SETTLES THE SELECTION BEFORE THE FIRST READ
    private void begin() {
        if (this.begun) return;
        this.begun = true;
        if (this.selected == null) {
            final MediaInfo.Track picture = this.info().video();
            final MediaInfo.Track audio = this.info().audio();
            this.selected = picture == null ? audio == null ? List.of() : List.of(audio) : audio == null ? List.of(picture) : List.of(picture, audio);
        }
        this.selected(this.selected);
    }

    // OPENS THE DECODERS OF THE MAIN TRACKS ON THE FIRST PICTURE OR SOUND
    private void start() throws IOException {
        this.checkOpen();
        if (this.raw) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DEMUXER_MIXED_DECODE) + "Failed to decode, packet() already read this source");
        if (this.decoded) return;
        this.begin();
        for (final MediaInfo.Track track: this.selected) {
            if (track.kind() == MediaType.AUDIO ? this.sound != null : this.video != null) continue;
            if (track.kind() == MediaType.AUDIO) this.sound = new Stage(track);
            else this.video = new Stage(track);
        }
        this.decoded = true;
    }

    private Packet next() throws IOException {
        while (true) {
            this.checkOpen();
            final Packet packet = this.read();
            if (packet != null && !this.selected.contains(packet.track())) {
                packet.close();
                continue;
            }
            // A READ THE CLOSE CUT SHORT IS NOT THE END
            if (packet == null) this.checkOpen();
            return packet;
        }
    }

    private synchronized Frame picture(final ByteBuffer into, final Frame old) throws IOException {
        this.start();
        if (this.video == null) return null;
        final Stage stage = this.video;
        final Decoder decoder = stage.decoder();
        // A BUFFER TOO SMALL IS REFUSED BEFORE THE DECODER MOVES, SO THE PICTURE IS NOT LOST
        final MediaInfo.Track track = decoder.track();
        if (into != null && track.format() != null && track.bits() > 0) {
            final long bytes = this.pictures != null ? this.pictures.bytes(track.width(), track.height()) : track.format().frameBytes(track.width(), track.height(), track.bits());
            if (into.remaining() < bytes)
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_SMALL_BUFFER) + "Failed to read the picture due to a buffer smaller than it: " + into.remaining() + " of " + bytes + " bytes");
        }
        while (true) {
            this.checkOpen();
            // THE HOUSE-MADE DECODERS HAND THEIR CANVAS OVER, SO ONLY THE BUFFER THE CALLER KEEPS IS WRITTEN
            if (decoder instanceof final CanvasDecoder canvas) {
                while (!stage.drained && canvas.wants()) this.feed(stage);
                if (!canvas.advance()) {
                    if (stage.drained) return null;
                    this.feed(stage);
                    continue;
                }
                if (this.early(canvas.timeMs(), canvas.durationMs())) continue;
                if (this.pictures != null) return this.deliver(canvas.peek(), into, old);
                final ByteBuffer peek = canvas.peek().pixels();
                final int bytes = peek.remaining();
                final ByteBuffer target = this.target(bytes, into, old).order(peek.order());
                canvas.copy(target, old != null && target == old.pixels() ? this.held(target) : -1L);
                return this.remember(canvas.frame(target), canvas.serial());
            }
            final IFrame frame = decoder.frame();
            if (frame == null) {
                if (stage.drained) return null;
                this.feed(stage);
                continue;
            }
            if (this.early(frame.timeMs(), frame.durationMs())) {
                if (frame instanceof final VirtualFrame virtual) virtual.close();
                continue;
            }
            try {
                return this.deliver(frame.download(), into, old);
            } finally {
                if (frame instanceof final VirtualFrame virtual) virtual.close();
            }
        }
    }

    // WHETHER A PICTURE IS OVER BEFORE THE LAST SEEK'S TARGET
    private boolean early(final long timeMs, final long durationMs) {
        return this.floorMs != Frame.NO_TIME && timeMs != Frame.NO_TIME && timeMs <= this.floorMs - Math.max(1L, durationMs);
    }

    // HANDS A PICTURE OVER IN THE BUFFER THE CALLER CHOSE, CONVERTED WHEN ASKED
    private Frame deliver(final Frame frame, final ByteBuffer into, final Frame old) throws IOException {
        if (this.pictures != null) {
            if (into != null) return this.pictures.frame(frame, into);
            final boolean fits = old != null && !old.pixels().isReadOnly() && old.pixels().remaining() == this.pictures.bytes(frame.width(), frame.height());
            return this.pictures.frame(frame, fits ? old.pixels() : null);
        }
        if (into == null && old == null) return frame;
        final ByteBuffer source = frame.pixels();
        final ByteBuffer target = this.target(source.remaining(), into, old).order(source.order());
        target.put(target.position(), source, source.position(), source.remaining());
        return new Frame(target, frame.width(), frame.height(), frame.format(), frame.bits(), frame.color(), frame.timeMs(), frame.durationMs());
    }

    // THE BUFFER A PICTURE GOES INTO: THE CALLER'S, THE ONE OF ITS OLD FRAME WHEN IT FITS, OR A NEW ONE
    private ByteBuffer target(final int bytes, final ByteBuffer into, final Frame old) {
        if (into != null) {
            if (into.remaining() < bytes)
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DEMUXER_SHORT_BUFFER) + "Failed to read the picture due to a buffer smaller than it: " + into.remaining() + " of " + bytes + " bytes");
            return into.slice(into.position(), bytes);
        }
        if (old != null && !old.pixels().isReadOnly() && old.pixels().remaining() == bytes) return old.pixels();
        return ByteBuffer.allocateDirect(bytes);
    }

    private long held(final ByteBuffer pixels) {
        for (int i = 0; i < RECENT; i++) if (this.recent[i] != null && this.recent[i].get() == pixels) return this.recentSerial[i];
        return -1L;
    }

    private Frame remember(final Frame frame, final long serial) {
        int slot = -1;
        for (int i = 0; i < RECENT && slot < 0; i++) if (this.recent[i] != null && this.recent[i].get() == frame.pixels()) slot = i;
        if (slot < 0) {
            slot = this.recentNext;
            this.recentNext = (this.recentNext + 1) % RECENT;
            this.recent[slot] = new WeakReference<>(frame.pixels());
        }
        this.recentSerial[slot] = serial;
        return frame;
    }

    // GIVES A DECODER ITS NEXT PACKET, HOLDING THE ONES OF THE OTHER TRACK FOUND ON THE WAY, OR DRAINS IT AT THE END
    private void feed(final Stage stage) throws IOException {
        final Stage other = stage == this.video ? this.sound : this.video;
        while (true) {
            Packet packet = stage.pending.poll();
            if (packet != null) stage.pendingBytes -= packet.data().remaining();
            else packet = this.next();
            if (packet == null) {
                stage.drained = true;
                stage.decoder().packet(null);
                return;
            }
            if (packet.track() == stage.track && stage.keyless && !packet.key()) {
                packet.close();
                continue;
            }
            if (packet.track() == stage.track) {
                stage.keyless = false;
                if (stage.lost) this.warnings.add(IT, WaterMedia.WARN_DEMUXER_DROPPED, "Part of " + stage.track + " was dropped, the other track was read too far ahead of it");
                stage.lost = false;
                try {
                    stage.decoder().packet(packet);
                } catch (final IOException | RuntimeException | Error e) {
                    packet.close();
                    throw e;
                }
                return;
            }
            if (other == null || packet.track() != other.track) {
                packet.close();
                continue;
            }
            other.hold(packet);
        }
    }

    // NESTED TYPES
    // ONE TRACK DECODED HERE: ITS DECODER, OPENED ON FIRST USE, AND THE PACKETS READ BEFORE IT WANTED THEM
    private final class Stage {
        private final MediaInfo.Track track;
        private final ArrayDeque<Packet> pending = new ArrayDeque<>();
        private Decoder decoder;
        private long pendingBytes;
        private boolean lost, drained, finished;
        private boolean keyless; // THE PICTURES WERE DROPPED UP TO HERE AND NONE COUNTS UNTIL A KEYFRAME

        private Stage(final MediaInfo.Track track) { this.track = track; }

        private Decoder decoder() throws IOException {
            if (this.decoder != null) return this.decoder;
            this.decoder = Demuxer.this.decoder(this.track);
            // PICTURES BEFORE THE TARGET NEVER GET COPIED OUT OF FFMPEG
            if (Demuxer.this.floorMs != Frame.NO_TIME && this.decoder instanceof final FFDecoder ffmpeg) ffmpeg.floor(Demuxer.this.floorMs);
            return this.decoder;
        }

        // PAST THE LIMIT THE OLDEST GO. A PICTURE TRACK GOES ON FROM A KEYFRAME, SO ITS DECODER NEVER STARTS IN THE MIDDLE OF A GROUP
        private void hold(final Packet packet) {
            if (this.keyless && !packet.key()) {
                packet.close();
                return;
            }
            this.keyless = false;
            this.pending.add(packet);
            this.pendingBytes += packet.data().remaining();
            while (this.pendingBytes > PENDING_BYTES && this.pending.size() > 1) {
                do this.drop();
                while (this.track.kind() != MediaType.AUDIO && !this.pending.isEmpty() && !this.pending.peek().key());
                this.keyless = this.track.kind() != MediaType.AUDIO && this.pending.isEmpty();
                if (!this.lost && this.decoder != null) this.decoder.flush();
                this.lost = true;
            }
        }

        private void drop() {
            final Packet packet = this.pending.poll();
            this.pendingBytes -= packet.data().remaining();
            packet.close();
        }

        private void reset() {
            while (!this.pending.isEmpty()) this.drop();
            this.lost = false;
            this.keyless = false;
            this.drained = false;
            this.finished = false;
            if (this.decoder != null) this.decoder.flush();
        }

        private void close() {
            while (!this.pending.isEmpty()) this.drop();
            if (this.decoder != null) this.decoder.close();
        }
    }
}
