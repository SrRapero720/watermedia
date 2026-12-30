package org.watermedia.api.codecs;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.common.PartFile;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.Warning;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.Warnings;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Writes a file: declared tracks first, then pictures, sound or packets.
 *
 * <p>Each track takes either pictures or sound encoded here, or packets of its own encoder or of another source. It is used
 * from one thread at a time; {@link #close()} and {@link #abort()} may come from any other and wait for the call in progress.
 */
public abstract class Muxer implements Closeable {
    private static final Marker IT = MarkerManager.getMarker(Muxer.class.getSimpleName());

    protected final Muldex muldex;
    protected final Encoding encoding;
    protected final Warnings warnings = new Warnings();
    private final List<Output> outputs = new ArrayList<>(2);
    private boolean begun;   // THE HEADER IS OUT, OR ITS WRITE FAILED
    private boolean fed;     // SOME PICTURE, SOUND OR PACKET CAME IN
    private boolean failed;  // AN ENCODER OR THE TARGET FAILED, SO THE FILE CAN ONLY BE DROPPED
    private boolean closed;
    private PartFile target;            // THE FILE OF THIS FORMAT, NAMED ONCE IT IS WHOLE, OR NULL WHEN IT NAMES ITS OWN
    private BooleanSupplier cancelled;  // WHETHER THE WORK WAS GIVEN UP WHILE THE FILE WAS BEING FINISHED

    protected Muxer(final Muldex muldex, final Encoding encoding) {
        if (muldex == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_NULL_FORMAT) + "Failed to create the muxer due to null format");
        this.muldex = muldex;
        this.encoding = encoding == null ? Encoding.DEFAULT.repeat(0) : encoding.repeat() < 0 ? encoding.repeat(0) : encoding;
    }

    // PUBLIC API
    /** Declares an 8-bit video track and returns it with the chosen codec, the first available of codecs, or of the format when none is named. */
    public final MediaInfo.Track video(final int width, final int height, final float fps, final String... codecs) throws IOException {
        return this.video(width, height, fps, 8, Colorimetry.BT709, codecs);
    }

    /** Declares a video track of more than 8 bits or HDR; a codec that cannot carry it takes 8-bit BT.709 and leaves a warning. */
    public final synchronized MediaInfo.Track video(final int width, final int height, final float fps, final int bits, final Colorimetry color, final String... codecs) throws IOException {
        if (width <= 0 || height <= 0 || PixelFormat.RGBA.frameBytes(width, height, 8) > Integer.MAX_VALUE) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_SIZE) + "Failed to declare the video due to invalid size: " + width + "x" + height);
        if (!(fps > 0f && fps <= 1_000f)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_FPS) + "Failed to declare the video due to frame rate out of range (0,1000]: " + fps);
        if (color == null || bits != 8 && bits != 10 && bits != 12 && bits != 16) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_DEPTH) + "Failed to declare the video due to null color or bits other than 8, 10, 12 or 16: " + bits);
        this.checkDeclare(false);
        // ONE THAT CANNOT KEEP THE TRANSPARENCY OR THE EXACT PICTURE ASKED FOR LEAVES ITS PLACE TO THE NEXT
        Encoder encoder = null;
        UnsupportedFormatException refused = null;
        for (final String name: this.choose(false, codecs)) {
            try {
                encoder = Registry.encoder(this.muldex, new MediaInfo.Track(this.outputs.size(), name, Codec.kind(name), width, height, null, bits, color,
                        this.encoding.alpha(), false, fps, 0, this.encoding.repeat(), 0, 0, 0L, null, null), this.encoding);
                break;
            } catch (final UnsupportedFormatException e) {
                if (refused == null) refused = e;
            }
        }
        if (encoder == null) throw refused;
        final String codec = encoder.track().codec();
        this.outputs.add(new Output(encoder.track(), encoder));
        if (encoder.track().width() != width || encoder.track().height() != height)
            this.warnings.add(IT, WaterMedia.WARN_MUXER_ODD_SIZE, codec + " needs even sides: " + width + "x" + height + " is stretched to " + encoder.track().width() + "x" + encoder.track().height());
        if (encoder.track().bits() < bits || color.transfer() != Colorimetry.Transfer.SDR && encoder.track().color().transfer() != color.transfer())
            this.warnings.add(IT, WaterMedia.WARN_MUXER_DEPTH, codec + " cannot carry " + bits + "-bit " + color.transfer() + " here, the video is written as " + encoder.track().bits() + "-bit " + encoder.track().color().transfer());
        return encoder.track();
    }

    /** Declares the audio track and returns it with the chosen codec, the first available of codecs, or of the format when none is named. */
    public final synchronized MediaInfo.Track audio(final int sampleRate, final int channels, final String... codecs) throws IOException {
        if (sampleRate < 4_000 || sampleRate > 384_000 || channels < 1 || channels > 8)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_SOUND) + "Failed to declare the audio due to rate out of [4000,384000] or channels out of [1,8]: " + sampleRate + "Hz x" + channels);
        this.checkDeclare(true);
        final Encoder encoder = Registry.encoder(this.muldex, MediaInfo.Track.audio(this.outputs.size(), this.choose(true, codecs).get(0), sampleRate, channels), this.encoding);
        this.outputs.add(new Output(encoder.track(), encoder));
        return encoder.track();
    }

    /** Declares a track of another source, copied as it comes through {@link #packet(Packet)}, and returns it. */
    public final synchronized MediaInfo.Track track(final MediaInfo.Track source) {
        if (source == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_NULL_TRACK) + "Failed to declare the copy due to null track");
        this.checkDeclare(source.kind() == MediaType.AUDIO);
        if (!this.carries(source)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_COPY) + "Failed to declare the copy, " + this.muldex + " cannot take a copied " + source.codec() + " track, encode it");
        this.outputs.add(new Output(source, null));
        return source;
    }

    /** Returns the encoder of a declared track, to run on your own thread and feed {@link #packet(Packet)}. Drain it before the muxer closes, and close it yourself. */
    public final synchronized Encoder encoder(final MediaInfo.Track track) {
        this.checkOpen();
        final Output output = this.output(track);
        if (output.encoder == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_COPY_ENCODER) + "Failed to give the encoder, the track is a copy without one");
        output.mode(true);
        output.handed = true;
        return output.encoder;
    }

    /** Encodes and writes one picture, read during the call; a {@link VirtualFrame} stays yours to close. */
    public final synchronized void frame(final IFrame frame) throws IOException {
        this.checkOpen();
        if (frame == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_NULL_FRAME) + "Failed to write the picture due to null frame");
        final Output output = this.output(false);
        output.mode(false);
        this.guard(() -> output.encoder.frame(frame), true);
        this.fed = true;
        this.guard(() -> this.drain(output), false);
    }

    /** Encodes and writes one block of sound, read during the call. */
    public final synchronized void samples(final Samples samples) throws IOException {
        this.checkOpen();
        if (samples == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_NULL_SAMPLES) + "Failed to write the samples due to null samples");
        final Output output = this.output(true);
        output.mode(false);
        if (samples.count() == 0) return;
        this.guard(() -> output.encoder.samples(samples), true);
        this.fed = true;
        this.guard(() -> this.drain(output), false);
    }

    /** Writes one packet and closes it, even when it fails. */
    public final synchronized void packet(final Packet packet) throws IOException {
        if (packet == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_NULL_PACKET) + "Failed to write the packet due to null packet");
        try (packet) {
            this.checkOpen();
            final Output output = this.output(packet.track());
            output.mode(true);
            this.guard(() -> this.write(output, packet), false);
            this.fed = true;
        }
    }

    /** Returns the live, read-only list of what the file could not honor. */
    public final List<Warning> warnings() { return this.warnings.view(); }

    /** Drops the file and frees everything, never throws; does nothing after {@link #close()}. */
    public final synchronized void abort() {
        if (this.closed) return;
        this.closed = true;
        this.drop();
    }

    /**
     * Drains the encoders and finishes the file; a second call does nothing. After a failed write it only drops the file, since that call already threw.
     *
     * @throws IllegalStateException when nothing was written; no file is left
     * @throws IOException           when an encoder or the target fails; no file is left
     */
    @Override
    public final synchronized void close() throws IOException {
        if (this.closed) return;
        this.closed = true;
        // THE CALL THAT FAILED ALREADY THREW, AND A FILE CUT THERE WOULD LOOK WHOLE
        if (this.failed) {
            this.drop();
            return;
        }
        if (!this.fed) {
            this.drop();
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_EMPTY) + "Failed to finish the " + this.muldex + " file due to no data, use abort() to drop it");
        }
        try {
            for (final Output output: this.outputs) {
                if (output.encoder == null || output.packets) continue;
                if (output.encoder.track().kind() == MediaType.AUDIO) output.encoder.samples(null);
                else output.encoder.frame(null);
                this.drain(output);
            }
            this.header();
            this.finish();
            if (this.cancelled != null && this.cancelled.getAsBoolean()) this.drop();
            else if (this.target != null) this.target.commit();
        } catch (final IOException | RuntimeException | Error e) {
            this.drop();
            throw e;
        }
        this.free();
    }

    // PROTECTED HOOKS
    /** Writes the header, once, before the first packet; the tracks are in the order {@link #write(int, Packet)} numbers them. */
    protected void begin(final List<MediaInfo.Track> tracks) throws IOException {}

    /** Writes one packet of the track numbered {@code index}; the base closes it. */
    protected abstract void write(int index, Packet packet) throws IOException;

    /** Writes what goes after the last packet and closes the target stream. */
    protected abstract void finish() throws IOException;

    /** Closes the target stream of an unfinished file, which is deleted for you; it may throw, nobody hears it. */
    protected abstract void discard() throws IOException;

    /** Returns whether a track of another source can be copied into this format. */
    protected boolean carries(final MediaInfo.Track source) { return this.muldex.codecs().contains(source.codec()); }

    // INTERNAL API
    // MAKES THIS MUXER NAME ITS FILE ONLY ONCE IT IS WHOLE
    final Muxer over(final PartFile file) {
        this.target = file;
        return this;
    }

    // ASKED ONCE THE FILE IS WRITTEN AND BEFORE IT GETS ITS NAME
    final void cancelled(final BooleanSupplier cancelled) { this.cancelled = cancelled; }

    // PRIVATE HELPERS
    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_CLOSED) + "Failed to use the muxer, it is closed");
        if (this.failed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_FAILED) + "Failed to use the muxer, an earlier write failed");
    }

    private void checkDeclare(final boolean audio) {
        this.checkOpen();
        if (this.fed || this.begun) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_LATE_TRACK) + "Failed to declare the track, the file already has data");
        for (final Output output: this.outputs) if (audio == (output.track.kind() == MediaType.AUDIO))
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_SECOND_TRACK) + "Failed to declare the track, the file already has one of its kind");
    }

    // THE CODECS OF THE LIST THIS INSTALL ENCODES INTO THE FORMAT, AT LEAST ONE
    private List<String> choose(final boolean audio, final String... codecs) throws UnsupportedFormatException {
        final List<String> wanted = new ArrayList<>();
        if (codecs == null || codecs.length == 0) {
            for (final String codec: this.muldex.codecs()) if (audio == (Codec.kind(codec) == MediaType.AUDIO)) wanted.add(codec);
        } else for (final String codec: codecs) {
            final String name = Registry.known(codec);
            if (!this.muldex.codecs().contains(name) || audio != (Codec.kind(name) == MediaType.AUDIO))
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_CODEC) + "Failed to declare the " + (audio ? "audio" : "video") + ", " + this.muldex + " cannot carry it in " + name + ", only " + this.muldex.codecs());
            wanted.add(name);
        }
        if (wanted.isEmpty()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MUXER_KIND) + "Failed to declare the " + (audio ? "audio" : "video") + ", " + this.muldex + " carries none, only " + this.muldex.codecs());
        final List<String> available = wanted.stream().filter(codec -> Registry.encodes(this.muldex, codec)).toList();
        if (!available.isEmpty()) return available;
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_MUXER_NO_ENCODER) + "Failed to declare the " + (audio ? "audio" : "video") + " of " + this.muldex + " in " + wanted + ", this install encodes " + this.muldex.encoders());
    }

    private Output output(final boolean audio) {
        for (final Output output: this.outputs) if (audio == (output.track.kind() == MediaType.AUDIO)) return output;
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_UNDECLARED) + "Failed to write the " + (audio ? "samples, declare the track with audio(...)" : "picture, declare the track with video(...)"));
    }

    private Output output(final MediaInfo.Track track) {
        for (final Output output: this.outputs) if (output.track == track) return output;
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_FOREIGN_TRACK) + "Failed to find the track, declare it first: " + track);
    }

    private void drain(final Output output) throws IOException {
        while (true) {
            try (final Packet packet = output.encoder.packet()) {
                if (packet == null) return;
                this.write(output, packet);
            }
        }
    }

    private void write(final Output output, final Packet packet) throws IOException {
        this.header();
        this.write(this.outputs.indexOf(output), packet);
    }

    private void header() throws IOException {
        if (this.begun) return;
        this.begun = true;
        this.begin(this.outputs.stream().map(output -> output.track).toList());
    }

    // MARKS THE FILE AS LOST WHEN ITS ENCODER OR TARGET FAILS, WHILE AN ARGUMENT THE ENCODER REFUSED LEAVES IT AS IT WAS
    private void guard(final Step step, final boolean refusable) throws IOException {
        try {
            step.run();
        } catch (final IOException | RuntimeException | Error e) {
            this.failed = !refusable || !(e instanceof IllegalArgumentException);
            throw e;
        }
    }

    // A REGISTERED ENCODER THAT FAILS TO CLOSE NEVER KEEPS THE OTHERS FROM IT. ONE HANDED OUT MAY BE RUNNING ON ANOTHER THREAD
    // RIGHT NOW, SO ONLY ITS HOLDER CLOSES IT
    private void free() {
        for (final Output output: this.outputs) if (output.encoder != null && !output.handed)
            try { output.encoder.close(); } catch (final RuntimeException e) { LOGGER.warn(IT, "Could not close the {} encoder", output.track.codec(), e); }
    }

    private void drop() {
        this.free();
        // THE FILE GOES FIRST, SO A FORMAT THAT ONLY CLOSES ITS STREAM ON discard() LEAVES NOTHING BEHIND
        try { if (this.target != null) this.target.drop(); } catch (final IOException e) { LOGGER.warn(IT, "Could not delete the unfinished {} file", this.muldex, e); }
        try { this.discard(); } catch (final IOException | RuntimeException e) { LOGGER.warn(IT, "Could not drop the unfinished {} file", this.muldex, e); }
    }

    // NESTED TYPES
    @FunctionalInterface
    private interface Step { void run() throws IOException; }

    // ONE DECLARED TRACK, ITS ENCODER UNLESS IT IS A COPY, AND WHETHER IT TAKES PACKETS INSTEAD OF PICTURES OR SOUND
    private static final class Output {
        private final MediaInfo.Track track;
        private final Encoder encoder;
        private boolean packets, chosen;
        private boolean handed; // ITS ENCODER BELONGS TO WHOEVER ASKED FOR IT

        private Output(final MediaInfo.Track track, final Encoder encoder) {
            this.track = track;
            this.encoder = encoder;
        }

        private void mode(final boolean packets) {
            if (this.chosen && this.packets != packets || !packets && this.encoder == null)
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MUXER_MIXED) + "Failed to write to the track, it takes " + (this.encoder == null || this.packets ? "packets" : "pictures or sound") + " and never both");
            this.packets = packets;
            this.chosen = true;
        }
    }
}
