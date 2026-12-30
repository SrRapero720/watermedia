package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.AVRational;

/** Opens the libplacebo graph of {@link FFDecoder} to the tests of the engine that shows what comes out of it. */
public final class PlaceboGraph implements AutoCloseable {
    private final Placebo placebo;

    private PlaceboGraph(final Placebo placebo) { this.placebo = placebo; }

    /** Opens the graph for the frames of a decoder. */
    public static PlaceboGraph open(final AVFrame frame, final AVBufferRef device, final AVRational timeBase) { return new PlaceboGraph(Placebo.open(frame, device, timeBase)); }

    /** Sends a frame, or the end with null. */
    public int push(final AVFrame frame) { return this.placebo.push(frame); }

    /** Receives a converted frame. */
    public int pull(final AVFrame into) { return this.placebo.pull(into); }

    @Override
    public void close() { this.placebo.close(); }
}
