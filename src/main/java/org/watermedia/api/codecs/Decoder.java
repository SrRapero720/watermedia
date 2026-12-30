package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

import java.io.IOException;

/**
 * Turns the packets of one track into pictures or sound. Feed a packet, then read until null, and feed null once at the
 * end. It is used from one thread at a time and outlives the demuxer that created it.
 */
public abstract class Decoder extends Codec {
    protected Decoder(final MediaInfo.Track track) { super(track); }

    // PUBLIC API
    /**
     * Feeds one packet, which the decoder closes once used, or null to drain what the codec holds at the end. A damaged
     * packet of a video or a song only costs what it held; one of an image throws {@link CodecException}.
     */
    public abstract void packet(Packet packet) throws IOException;

    /** Returns the next picture, or null when it needs another packet. */
    public IFrame frame() throws IOException {
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DECODER_NO_PICTURE) + "Failed to read the picture, " + this.track.codec() + " is sound, call samples()");
    }

    /** Returns the next block of sound, or null when it needs another packet. */
    public Samples samples() throws IOException {
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DECODER_NO_SOUND) + "Failed to read the samples, " + this.track.codec() + " is a picture, call frame()");
    }

    /** Drops what the codec holds, after a seek. */
    public abstract void flush();
}
