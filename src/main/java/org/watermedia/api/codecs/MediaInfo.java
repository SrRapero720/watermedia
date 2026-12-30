package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * What a source holds.
 *
 * @param muldex     its file format
 * @param durationMs its length, 0 when unknown or live
 * @param tracks     its pictures and sound, covers included
 * @param metadata   its metadata, read-only
 */
public record MediaInfo(Muldex muldex, long durationMs, List<Track> tracks, MediaMetadata metadata) {
    public MediaInfo {
        if (muldex == null || tracks == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MEDIAINFO_NULL) + "Failed to create the media info due to null format or tracks");
        durationMs = Math.max(0L, durationMs);
        for (final Track track: tracks) if (track == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MEDIAINFO_NULL_TRACK) + "Failed to create the media info due to a null track");
        tracks = List.copyOf(tracks);
        metadata = metadata == null ? MediaMetadata.EMPTY : metadata.frozen();
    }

    // PUBLIC API
    /** Returns the main picture track, a video or an image but never a cover, or null. Demuxers list the main tracks first. */
    public Track video() {
        for (final Track track: this.tracks) if (track.kind() != MediaType.AUDIO && !track.cover()) return track;
        return null;
    }

    /** Returns the main audio track, or null. */
    public Track audio() {
        for (final Track track: this.tracks) if (track.kind() == MediaType.AUDIO) return track;
        return null;
    }

    // NESTED TYPES
    /** One track: picture fields stay zero or null for sound and sound fields stay zero for pictures. */
    public static class Track {
        private final int index;
        private final String codec;
        private final MediaType kind;
        private final int width;
        private final int height;
        private final PixelFormat format;
        private final int bits;
        private final Colorimetry color;
        private final boolean alpha;
        private final boolean cover;
        private final float fps;
        private final int frameCount;
        private final int repeat;
        private final int sampleRate;
        private final int channels;
        private final long bitrate;
        private final String language;
        private final ByteBuffer config;

        /** Creates a track with everything a source states; config is shared, not copied. */
        public Track(final int index, final String codec, final MediaType kind, final int width, final int height, final PixelFormat format,
                     final int bits, final Colorimetry color, final boolean alpha, final boolean cover, final float fps, final int frameCount,
                     final int repeat, final int sampleRate, final int channels, final long bitrate, final String language, final ByteBuffer config) {
            if (codec == null || codec.isBlank()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_TRACK_CODEC) + "Failed to create the track due to missing codec");
            if (kind != MediaType.IMAGE && kind != MediaType.VIDEO && kind != MediaType.AUDIO) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_TRACK_KIND) + "Failed to create the track, it is neither picture nor sound: " + kind);
            this.index = index;
            this.codec = Registry.canonical(codec);
            this.kind = kind;
            this.width = width;
            this.height = height;
            this.format = format;
            this.bits = bits;
            this.color = color;
            this.alpha = alpha;
            this.cover = cover;
            this.fps = fps;
            this.frameCount = frameCount;
            this.repeat = repeat;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bitrate = bitrate;
            this.language = language;
            this.config = config == null ? null : config.slice().asReadOnlyBuffer().order(config.order());
        }

        // PUBLIC API
        /** Creates a picture track of 8-bit sRGB with the least a format needs to state. */
        public static Track video(final int index, final String codec, final int width, final int height, final float fps) {
            final MediaType kind = Codec.kind(codec);
            if (kind == MediaType.AUDIO) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_TRACK_NOT_PICTURE) + "Failed to create the picture track, " + codec + " is sound");
            return new Track(index, codec, kind == null ? MediaType.VIDEO : kind, width, height, null, 8, Colorimetry.SRGB, false, false, fps, 0, 0, 0, 0, 0L, null, null);
        }

        /** Creates a sound track with the least a format needs to state. */
        public static Track audio(final int index, final String codec, final int sampleRate, final int channels) {
            final MediaType kind = Codec.kind(codec);
            if (kind != null && kind != MediaType.AUDIO) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_TRACK_NOT_SOUND) + "Failed to create the sound track, " + codec + " is a picture");
            return new Track(index, codec, MediaType.AUDIO, 0, 0, null, 0, null, false, false, 0f, 0, 0, sampleRate, channels, 0L, null, null);
        }

        /** Returns its position in {@link MediaInfo#tracks()}. */
        public final int index() { return this.index; }
        /** Returns a {@link Codec} name, or FFmpeg's own name in uppercase. */
        public final String codec() { return this.codec; }
        /** Returns {@code IMAGE}, {@code VIDEO} or {@code AUDIO}. */
        public final MediaType kind() { return this.kind; }
        /** Returns the width in pixels. */
        public final int width() { return this.width; }
        /** Returns the height in pixels. */
        public final int height() { return this.height; }
        /** Returns the layout its decoder delivers, null when it has no {@link PixelFormat}. */
        public final PixelFormat format() { return this.format; }
        /** Returns the real precision of its samples. */
        public final int bits() { return this.bits; }
        /** Returns how its values map to color, null for sound. */
        public final Colorimetry color() { return this.color; }
        /** Returns whether it can carry transparency. */
        public final boolean alpha() { return this.alpha; }
        /** Returns whether it is the cover of the media instead of its content. */
        public final boolean cover() { return this.cover; }
        /** Returns the average frames per second, 0 when unknown. */
        public final float fps() { return this.fps; }
        /** Returns the frames, 0 when unknown. */
        public final int frameCount() { return this.frameCount; }
        /** Returns the plays of an animation, 0 for forever. */
        public final int repeat() { return this.repeat; }
        /** Returns the sample frames per second. */
        public final int sampleRate() { return this.sampleRate; }
        /** Returns the channels. */
        public final int channels() { return this.channels; }
        /** Returns the bits per second, 0 when the source does not state it. */
        public final long bitrate() { return this.bitrate; }
        /** Returns the BCP-47 or ISO 639 tag, or null. */
        public final String language() { return this.language; }
        /** Returns the bytes the codec starts from, as a read-only view the caller may move, or null. */
        public final ByteBuffer config() { return this.config == null ? null : this.config.duplicate().order(this.config.order()); }

        @Override
        public String toString() {
            return this.kind + " " + this.codec + (this.kind == MediaType.AUDIO ? " " + this.sampleRate + "Hz x" + this.channels : " " + this.width + "x" + this.height);
        }
    }
}
