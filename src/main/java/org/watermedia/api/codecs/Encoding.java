package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;

/**
 * How to encode. Every setting returns another instance, starting from {@link #DEFAULT}.
 *
 * @param quality      0 (smallest) to 100 (best), or -1 when unset, which encodes at {@link #DEFAULT_QUALITY}
 * @param bitrate      video bits per second, 0 when unset
 * @param audioBitrate audio bits per second, 0 for the codec default
 * @param fps          most frames per second of a re-encode, 0 for no limit
 * @param effort       time an encoder may spend on each frame
 * @param hardware     whether GPU encoders are tried before the software ones
 * @param lossless     whether the picture must come back exact
 * @param alpha        whether transparency must be kept
 * @param repeat       plays of an animation, 0 for forever, or -1 when unset, which keeps the ones of the source or never ends
 * @param metadata     title, authors and projection, read-only
 */
public record Encoding(int quality, long bitrate, long audioBitrate, float fps, Effort effort, boolean hardware, boolean lossless,
                       boolean alpha, int repeat, MediaMetadata metadata) {
    /** Quality of an encode that sets none: a balanced size for lossy codecs. */
    public static final int DEFAULT_QUALITY = 50;
    /** Default quality, software encoders and endless animations. */
    public static final Encoding DEFAULT = new Encoding(-1, 0L, 0L, 0f, Effort.VERYFAST, false, false, false, -1, MediaMetadata.EMPTY);

    public Encoding {
        if (quality < -1 || quality > 100) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_QUALITY) + "Failed to create the encoding due to quality out of range [0,100]: " + quality);
        if (quality >= 0 && bitrate > 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_BOTH) + "Failed to create the encoding, quality and bitrate exclude each other");
        if (bitrate < 0 || audioBitrate < 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_BITRATE) + "Failed to create the encoding due to negative bitrate");
        if (!(fps >= 0f && fps <= 1_000f)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_FPS) + "Failed to create the encoding due to frame rate out of range [0,1000]: " + fps);
        if (repeat < -1) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_REPEAT) + "Failed to create the encoding due to negative repeat count: " + repeat);
        if (effort == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_EFFORT) + "Failed to create the encoding due to null effort");
        metadata = metadata == null ? MediaMetadata.EMPTY : metadata.frozen();
    }

    // PUBLIC API
    /** Aims for a constant quality from 0 to 100, dropping the bitrate. */
    public Encoding quality(final int quality) {
        if (quality < 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_ENCODING_SET_QUALITY) + "Failed to set the quality due to a value out of range [0,100]: " + quality);
        return new Encoding(quality, 0L, this.audioBitrate, this.fps, this.effort, this.hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Aims for video bits per second, dropping the quality. */
    public Encoding bitrate(final long bitrate) {
        return new Encoding(-1, bitrate, this.audioBitrate, this.fps, this.effort, this.hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Aims for audio bits per second. */
    public Encoding audioBitrate(final long audioBitrate) {
        return new Encoding(this.quality, this.bitrate, audioBitrate, this.fps, this.effort, this.hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Limits the frames per second of a re-encode. */
    public Encoding fps(final float max) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, max, this.effort, this.hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Sets the time an encoder may spend on each frame. */
    public Encoding effort(final Effort effort) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, effort, this.hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Tries GPU encoders before the software ones. */
    public Encoding hardware(final boolean hardware) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, this.effort, hardware, this.lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Asks for an exact picture; an encoder that cannot give it refuses with {@link UnsupportedFormatException}. */
    public Encoding lossless(final boolean lossless) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, this.effort, this.hardware, lossless, this.alpha, this.repeat, this.metadata);
    }

    /** Asks for transparency; an encoder that cannot keep it refuses with {@link UnsupportedFormatException}. */
    public Encoding alpha(final boolean alpha) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, this.effort, this.hardware, this.lossless, alpha, this.repeat, this.metadata);
    }

    /** Sets the plays of an animation, 0 for forever. */
    public Encoding repeat(final int repeat) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, this.effort, this.hardware, this.lossless, this.alpha, repeat, this.metadata);
    }

    /** Sets the metadata the file carries. */
    public Encoding metadata(final MediaMetadata metadata) {
        return new Encoding(this.quality, this.bitrate, this.audioBitrate, this.fps, this.effort, this.hardware, this.lossless, this.alpha, this.repeat, metadata);
    }

    /** Returns the quality to encode at, {@link #DEFAULT_QUALITY} when unset. */
    public int qualityOrDefault() { return this.quality < 0 ? DEFAULT_QUALITY : this.quality; }

    // NESTED TYPES
    /** Time an encoder may spend on each frame, by the preset names of x264: a slower one gives more quality at the same size. */
    public enum Effort { ULTRAFAST, SUPERFAST, VERYFAST, FASTER, FAST, MEDIUM, SLOW, SLOWER, VERYSLOW, PLACEBO }
}
