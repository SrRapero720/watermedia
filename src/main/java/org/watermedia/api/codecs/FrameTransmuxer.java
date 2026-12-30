package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.Warning;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.Warnings;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

// A CHANGE WITH A HOUSE-MADE OR REGISTERED FORMAT ON EITHER SIDE. ITS PACKETS MEAN NOTHING TO THE OTHER ONE, SO EVERY TRACK GOES
// THROUGH PICTURES AND SOUND
final class FrameTransmuxer extends Transmuxer {
    private static final float DEFAULT_FPS = 30f; // A STILL OR A SOURCE THAT STATES NO RATE

    private final Opening<Demuxer> source;
    private final Writing target;
    private final Muldex muldex;
    private final Encoding encoding;
    private final Closeable[] ends;
    private final Warnings warnings = new Warnings();
    private String[] videoCodecs = {}, audioCodecs = {};
    private boolean ran;
    private volatile Demuxer demuxer; // PUBLISHED FOR abort()
    private volatile boolean aborted;
    private volatile float progress;
    private volatile String encoder;

    // ends ARE THE STREAMS OF THE CALLER ON EITHER SIDE, CLOSED EVEN WHEN THE RUN NEVER REACHES THEM
    FrameTransmuxer(final Opening<Demuxer> source, final Muldex muldex, final Encoding encoding, final Writing target, final Closeable... ends) {
        this.ends = ends;
        this.source = source;
        this.muldex = muldex;
        this.encoding = encoding;
        this.target = target;
    }

    // PUBLIC API
    @Override public void video(final String... codecs) { this.videoCodecs = codecs == null ? new String[0] : codecs.clone(); }
    @Override public void audio(final String... codecs) { this.audioCodecs = codecs == null ? new String[0] : codecs.clone(); }
    @Override public float progress() { return this.progress; }
    @Override public String encoder() { return this.encoder; }
    @Override public List<Warning> warnings() { return this.warnings.view(); }

    @Override
    public boolean run() throws IOException {
        if (this.ran) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_TRANSMUXER_RERUN) + "Failed to run the change of format, it already ran");
        this.ran = true;
        Muxer muxer = null;
        try (final Demuxer demuxer = this.source.open()) {
            this.demuxer = demuxer;
            if (this.aborted) return false;
            final MediaInfo info = demuxer.info();
            final boolean pictures = info.video() != null && this.carries(false);
            final boolean sound = info.audio() != null && this.carries(true);
            if (!pictures && !sound) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_TRANSMUXER_NO_TRACK) + "Failed to change the format, " + this.muldex + " carries none of the tracks of the " + info.muldex() + " source");
            final List<MediaInfo.Track> wanted = new ArrayList<>(2);
            if (pictures) wanted.add(info.video());
            if (sound) wanted.add(info.audio());
            demuxer.select(wanted.toArray(MediaInfo.Track[]::new));

            // THE TARGET KEEPS WHAT THE SOURCE SAYS ABOUT ITSELF UNLESS THE CALLER SAID MORE
            final Encoding encoding = this.encoding.metadata().empty() ? this.encoding.metadata(info.metadata()) : this.encoding;
            final MediaInfo.Track video = info.video();
            muxer = this.target.open(pictures && video.kind() == MediaType.IMAGE && video.frameCount() > 1 ? encoding.repeat(video.repeat()) : encoding);
            final float limit = pictures && encoding.fps() > 0f && (video.fps() <= 0f || video.fps() > encoding.fps()) ? encoding.fps() : 0f;
            final float fps = limit > 0f ? limit : pictures && video.fps() > 0f ? Math.min(1_000f, video.fps()) : DEFAULT_FPS;
            if (pictures) this.encoder = muxer.video(video.width(), video.height(), fps, video.bits() > 8 ? video.bits() : 8, video.color(), this.videoCodecs).codec();
            if (sound) muxer.audio(info.audio().sampleRate(), info.audio().channels(), this.audioCodecs);

            // THE TRACK THAT IS BEHIND GOES NEXT, SO NEITHER WAITS LONG IN MEMORY
            Frame frame = pictures ? demuxer.frame() : null;
            Samples samples = sound ? demuxer.samples() : null;
            long nextMs = 0L;
            while (frame != null || samples != null) {
                if (this.aborted) return false;
                final long timeMs;
                if (samples == null || frame != null && frame.timeMs() <= samples.timeMs()) {
                    timeMs = frame.timeMs();
                    // A RATE LIMIT KEEPS THE FIRST PICTURE OF EACH INTERVAL
                    if (limit == 0f || timeMs == Frame.NO_TIME || timeMs >= nextMs) {
                        muxer.frame(frame);
                        if (limit > 0f && timeMs != Frame.NO_TIME) nextMs = (long) ((Math.floor(timeMs * limit / 1_000.0 + 0.001) + 1) * 1_000.0 / limit);
                    }
                    frame = demuxer.frame(frame);
                } else {
                    timeMs = samples.timeMs();
                    muxer.samples(samples);
                    samples = demuxer.samples();
                }
                if (info.durationMs() > 0 && timeMs != Frame.NO_TIME) this.progress = Math.max(this.progress, Math.min(1f, (float) timeMs / info.durationMs()));
            }
            if (this.aborted) return false;
            this.warnings.join(muxer.warnings());
            muxer.close();
            muxer = null;
            this.progress = 1f;
            return true;
        } catch (final IOException | RuntimeException e) {
            // THE CUT READ OF AN ABORT IS NOT A FAILURE
            if (this.aborted) return false;
            throw e;
        } finally {
            this.demuxer = null;
            if (muxer != null) muxer.abort();
            for (final Closeable end: this.ends) IOTool.closeQuietly(end);
        }
    }

    @Override
    public void abort() {
        this.aborted = true;
        final Demuxer reading = this.demuxer;
        if (reading != null) reading.close();
    }

    @Override
    public void close() {
        this.abort();
        if (!this.ran) for (final Closeable end: this.ends) IOTool.closeQuietly(end);
    }

    // UTILITY
    private boolean carries(final boolean audio) {
        for (final String codec: this.muldex.encoders()) if (audio == (Codec.kind(codec) == MediaType.AUDIO)) return true;
        return false;
    }

    // NESTED TYPES
    @FunctionalInterface
    interface Opening<T> { T open() throws IOException; }

    @FunctionalInterface
    interface Writing { Muxer open(Encoding encoding) throws IOException; }
}
