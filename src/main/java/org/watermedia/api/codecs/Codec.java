package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.util.MediaType;
import org.watermedia.tools.DataTool;

import java.io.Closeable;

/** Base of every codec implementation, and the names of the known codecs. Names ignore case. */
public abstract class Codec implements Closeable {
    // PICTURES
    public static final String H264 = "H264", HEVC = "HEVC", AV1 = "AV1", VP8 = "VP8", VP9 = "VP9", PRORES = "PRORES",
            PNG = "PNG", GIF = "GIF", VP8L = "VP8L", JPEG = "JPEG", NETPBM = "NETPBM", SVG = "SVG",
            BC1 = "BC1", BC3 = "BC3", BC7 = "BC7";
    // SOUND
    public static final String OPUS = "OPUS", VORBIS = "VORBIS", AAC = "AAC", MP3 = "MP3", FLAC = "FLAC", PCM = "PCM";

    protected MediaInfo.Track track;

    protected Codec(final MediaInfo.Track track) {
        if (track == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODEC_NULL_TRACK) + "Failed to create the codec due to null track");
        this.track = track;
    }

    // PUBLIC API
    /** Returns the track. The one of an encoder carries its config from the start. */
    public final MediaInfo.Track track() { return this.track; }

    /** Returns whether a codec carries pictures ({@code IMAGE} or {@code VIDEO}) or sound, null for an unknown name. */
    public static MediaType kind(final String codec) { return Registry.kind(codec); }

    /** Frees what the codec holds; a second call does nothing. */
    @Override
    public abstract void close();
}
