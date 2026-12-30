package org.watermedia.api.codecs;

import org.watermedia.api.codecs.ffmpeg.FFTransmuxer;
import org.watermedia.api.util.Warning;

import java.io.IOException;
import java.util.List;

// THE PUBLIC FACE OF A CHANGE WRITTEN BY FFMPEG
final class NativeTransmuxer extends Transmuxer {
    private final FFTransmuxer job;

    NativeTransmuxer(final FFTransmuxer job) { this.job = job; }

    // PUBLIC API
    @Override public void video(final String... codecs) { this.job.video(codecs); }
    @Override public void audio(final String... codecs) { this.job.audio(codecs); }
    @Override public boolean run() throws IOException { return this.job.run(); }
    @Override public float progress() { return this.job.progress(); }
    @Override public String encoder() { return this.job.encoder(); }
    @Override public List<Warning> warnings() { return this.job.warnings(); }
    @Override public void abort() { this.job.abort(); }
    @Override public void close() { this.job.close(); }
}
