package org.watermedia.api.codecs;

import org.watermedia.api.util.Warning;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/**
 * Changes the format of a source: it copies the tracks the target can carry and encodes the rest again.
 *
 * <p>Choose the codecs, then call {@link #run()} once on your own thread. {@link #progress()}, {@link #encoder()} and
 * {@link #abort()} may come from any other. The file only appears once it is whole.
 */
public abstract class Transmuxer implements Closeable {
    Transmuxer() {}

    // PUBLIC API
    /** Names the video codecs the target may have: a source in one of them is copied, any other is encoded into the first available. */
    public abstract void video(String... codecs);

    /** Names the audio codecs the target may have: a source in one of them is copied, any other is encoded into the first available. */
    public abstract void audio(String... codecs);

    /**
     * Runs the whole change on the calling thread.
     *
     * @return whether the file was written; false after {@link #abort()}, which leaves none
     * @throws IllegalStateException on a second run
     * @throws IOException           when a source, a codec or the target fails; no file is left
     */
    public abstract boolean run() throws IOException;

    /** Returns the written share, from 0 to 1; it stays 0 when the length is unknown. */
    public abstract float progress();

    /** Returns the video encoder the run opened, such as {@code h264_nvenc}, or null while it has none. */
    public abstract String encoder();

    /** Returns the live, read-only list of what the file could not honor. */
    public abstract List<Warning> warnings();

    /** Ends the run soon, even one blocked on its source; does nothing once it ended. */
    public abstract void abort();

    /** Aborts a run in progress and frees everything; a second call does nothing. */
    @Override
    public abstract void close();
}
