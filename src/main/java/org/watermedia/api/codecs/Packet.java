package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

import java.io.Closeable;
import java.nio.ByteBuffer;

/** One compressed unit of a track. Whoever takes it closes it. */
public class Packet implements Closeable {
    private final MediaInfo.Track track;
    private final ByteBuffer data;
    private final long timeMs;
    private final long decodeMs;
    private final long durationMs;
    private final boolean key;

    /** Creates a packet of a codec that keeps its pictures in order; data is shared, not copied. */
    public Packet(final MediaInfo.Track track, final ByteBuffer data, final long timeMs, final long durationMs, final boolean key) {
        this(track, data, timeMs, timeMs, durationMs, key);
    }

    /** Creates a packet that is decoded at another time than it shows; data is shared, not copied. */
    public Packet(final MediaInfo.Track track, final ByteBuffer data, final long timeMs, final long decodeMs, final long durationMs, final boolean key) {
        if (track == null || data == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_PACKET_NULL) + "Failed to create the packet due to null track or data");
        this.track = track;
        this.data = data.slice().asReadOnlyBuffer().order(data.order());
        this.timeMs = timeMs;
        this.decodeMs = decodeMs;
        this.durationMs = Math.max(0L, durationMs);
        this.key = key;
    }

    // PUBLIC API
    /** Returns the track it belongs to, one of {@link MediaInfo#tracks()}. */
    public final MediaInfo.Track track() { return this.track; }
    /** Returns the compressed bytes, read-only and valid until {@link #close()}. */
    public ByteBuffer data() { return this.data.duplicate().order(this.data.order()); }
    /** Returns when it shows, in milliseconds from the start, or {@link Frame#NO_TIME}. */
    public final long timeMs() { return this.timeMs; }
    /** Returns when it must be decoded, {@link #timeMs()} unless the codec reorders its pictures. */
    public final long decodeMs() { return this.decodeMs; }
    /** Returns how long it lasts in milliseconds, 0 when unknown. */
    public final long durationMs() { return this.durationMs; }
    /** Returns whether decoding can start here. */
    public final boolean key() { return this.key; }

    /** Frees its memory; a second call does nothing. */
    @Override
    public void close() {}
}
