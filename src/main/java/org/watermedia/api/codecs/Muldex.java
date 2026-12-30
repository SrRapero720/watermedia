package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.tools.DataTool;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.watermedia.api.codecs.Codec.*;

/** A file format: the codecs it carries, opened by its demuxer and its muxer. Two are equal when their names are. */
public final class Muldex {
    // HOUSE-MADE
    /** PNG, and APNG when it holds more than one frame. */
    public static final Muldex PNG = new Muldex("PNG", Codec.PNG);
    /** GIF, still or animated. */
    public static final Muldex GIF = new Muldex("GIF", Codec.GIF);
    /** WebP, still or animated; read only. */
    public static final Muldex WEBP = new Muldex("WEBP", VP8L, VP8);
    /** JPEG; read only. */
    public static final Muldex JPEG = new Muldex("JPEG", Codec.JPEG);
    /** Netpbm (PBM, PGM, PPM, PAM); read only. */
    public static final Muldex NETPBM = new Muldex("NETPBM", Codec.NETPBM);
    /** SVG, rasterized; read only. */
    public static final Muldex SVG = new Muldex("SVG", Codec.SVG);
    /** DDS texture, uploaded to the GPU as it is. */
    public static final Muldex DDS = new Muldex("DDS", BC1, BC3, BC7);

    // FFMPEG
    /** MP4 (ISO BMFF). */
    public static final Muldex MP4 = new Muldex("MP4", H264, HEVC, AV1, VP9, AAC, OPUS, Codec.MP3, FLAC);
    /** QuickTime MOV. */
    public static final Muldex MOV = new Muldex("MOV", H264, HEVC, PRORES, AAC, PCM);
    /** Matroska, which also takes copies of any codec FFmpeg accepts in it. */
    public static final Muldex MKV = new Muldex("MKV", H264, HEVC, AV1, VP8, VP9, PRORES, AAC, OPUS, VORBIS, Codec.MP3, FLAC, PCM);
    /** WebM, the Matroska profile for the web. */
    public static final Muldex WEBM = new Muldex("WEBM", AV1, VP9, VP8, OPUS, VORBIS);
    /** Ogg, sound only. */
    public static final Muldex OGG = new Muldex("OGG", OPUS, VORBIS, FLAC);
    /** MP3, sound only. */
    public static final Muldex MP3 = new Muldex("MP3", Codec.MP3);
    /** M4A, the sound-only MP4. */
    public static final Muldex M4A = new Muldex("M4A", AAC);

    private final String name;
    private final List<String> codecs;

    /** Creates a format to register; the order of its codecs is the default preference. */
    public Muldex(final String name, final String... codecs) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MULDEX_NAME) + "Failed to create the format due to missing name");
        final Set<String> unique = new LinkedHashSet<>();
        if (codecs != null) for (final String codec: codecs) unique.add(Registry.canonical(codec));
        this.name = name.strip().toUpperCase(Locale.ROOT);
        this.codecs = List.copyOf(unique);
    }

    // PUBLIC API
    /** Returns the name, in uppercase. */
    public String name() { return this.name; }
    /** Returns every codec the format carries, available here or not. */
    public List<String> codecs() { return this.codecs; }
    /** Returns the codecs this install can decode from this format, in preference order. */
    public List<String> decoders() { return this.codecs.stream().filter(codec -> Registry.decodes(this, codec)).toList(); }
    /** Returns the codecs this install can encode into this format, in preference order. */
    public List<String> encoders() { return this.codecs.stream().filter(codec -> Registry.encodes(this, codec)).toList(); }

    @Override public boolean equals(final Object other) { return other instanceof final Muldex muldex && muldex.name.equals(this.name); }
    @Override public int hashCode() { return this.name.hashCode(); }
    @Override public String toString() { return this.name; }
}
