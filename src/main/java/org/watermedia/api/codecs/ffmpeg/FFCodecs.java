package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.util.MediaType;
import org.watermedia.natives.ffmpeg.avcodec.AVCodec;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecDescriptor;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.FFTool;

import java.util.Locale;

/** Names of the codecs on FFmpeg's side: their ids, and what these natives decode and encode. */
public final class FFCodecs {
    private FFCodecs() {}

    // INTERNAL API
    /** Returns FFmpeg's id of a codec name, or {@code AV_CODEC_ID_NONE}; {@code PCM} is the signed 16-bit one. */
    public static int id(final String codec) {
        return switch (codec) {
            case Codec.H264 -> avcodec.AV_CODEC_ID_H264;
            case Codec.HEVC -> avcodec.AV_CODEC_ID_HEVC;
            case Codec.AV1 -> avcodec.AV_CODEC_ID_AV1;
            case Codec.VP8 -> avcodec.AV_CODEC_ID_VP8;
            case Codec.VP9 -> avcodec.AV_CODEC_ID_VP9;
            case Codec.PRORES -> avcodec.AV_CODEC_ID_PRORES;
            case Codec.PNG -> avcodec.AV_CODEC_ID_PNG;
            case Codec.GIF -> avcodec.AV_CODEC_ID_GIF;
            case Codec.JPEG -> avcodec.AV_CODEC_ID_MJPEG;
            case Codec.OPUS -> avcodec.AV_CODEC_ID_OPUS;
            case Codec.VORBIS -> avcodec.AV_CODEC_ID_VORBIS;
            case Codec.AAC -> avcodec.AV_CODEC_ID_AAC;
            case Codec.MP3 -> avcodec.AV_CODEC_ID_MP3;
            case Codec.FLAC -> avcodec.AV_CODEC_ID_FLAC;
            case Codec.PCM -> avcodec.AV_CODEC_ID_PCM_S16LE;
            // ANY OTHER ONE FFMPEG KNOWS BY ITS OWN NAME, SUCH AS MPEG2VIDEO OR AC3
            default -> {
                final AVCodecDescriptor found = CodecsAPI.ffmpegLoaded() ? avcodec.avcodec_descriptor_get_by_name(codec.toLowerCase(Locale.ROOT)) : null;
                yield FFTool.isNull(found) ? avcodec.AV_CODEC_ID_NONE : found.id();
            }
        };
    }

    /** Returns the name of a codec id: a {@link Codec} constant, or FFmpeg's own name in uppercase. */
    public static String name(final int id) {
        return switch (id) {
            case avcodec.AV_CODEC_ID_MJPEG -> Codec.JPEG;
            default -> {
                final String name = FFTool.string(avcodec.avcodec_get_name(id), "unknown").toUpperCase(Locale.ROOT);
                yield name.startsWith("PCM_") ? Codec.PCM : name;
            }
        };
    }

    /** Returns whether a codec only FFmpeg names is picture or sound, or null. */
    public static MediaType kind(final String codec) {
        final AVCodecDescriptor found = CodecsAPI.ffmpegLoaded() ? avcodec.avcodec_descriptor_get_by_name(codec.toLowerCase(Locale.ROOT)) : null;
        return FFTool.isNull(found) ? null : found.type() == avutil.AVMEDIA_TYPE_VIDEO ? MediaType.VIDEO : found.type() == avutil.AVMEDIA_TYPE_AUDIO ? MediaType.AUDIO : null;
    }

    /** Returns whether FFmpeg has an id for a codec name, which its muxers need. */
    public static boolean knows(final String codec) { return id(codec) != avcodec.AV_CODEC_ID_NONE; }

    /** Returns whether the loaded natives decode a codec. */
    public static boolean decodes(final String codec) {
        return CodecsAPI.ffmpegLoaded() && knows(codec) && !FFTool.isNull(avcodec.avcodec_find_decoder(id(codec)));
    }

    /** Returns whether the loaded natives encode a codec in software. */
    public static boolean encodes(final String codec) { return software(codec) != null; }

    /** Returns the first software encoder of a codec these natives bring, or null. */
    public static AVCodec software(final String codec) {
        if (!CodecsAPI.ffmpegLoaded()) return null;
        for (final String name: names(codec)) {
            final AVCodec found = avcodec.avcodec_find_encoder_by_name(name);
            if (!FFTool.isNull(found)) return found;
        }
        return null;
    }

    /** Returns the software encoders of a codec in preference order; the GPL ones only exist in the GPL natives. */
    public static String[] names(final String codec) {
        return switch (codec) {
            case Codec.H264 -> new String[] { "libx264", "libopenh264" };
            case Codec.HEVC -> new String[] { "libx265", "libkvazaar" };
            case Codec.AV1 -> new String[] { "libsvtav1", "libaom-av1" };
            case Codec.VP8 -> new String[] { "libvpx" };
            case Codec.VP9 -> new String[] { "libvpx-vp9" };
            case Codec.PRORES -> new String[] { "prores_ks" };
            case Codec.PCM -> new String[] { "pcm_s16le" };
            case Codec.OPUS -> new String[] { "libopus" };
            case Codec.AAC -> new String[] { "aac" };
            case Codec.MP3 -> new String[] { "libmp3lame" };
            case Codec.FLAC -> new String[] { "flac" };
            default -> new String[0]; // VORBIS TOO: FFMPEG'S OWN ENCODER IS EXPERIMENTAL
        };
    }
}
