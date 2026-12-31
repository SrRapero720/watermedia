package org.watermedia.api.codecs.common;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.dds.BcEncoder;
import org.watermedia.api.codecs.dds.DdsMuxer;
import org.watermedia.api.codecs.dds.Ispc;
import org.watermedia.api.codecs.ffmpeg.FFCodecs;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.codecs.ffmpeg.FFEncoder;
import org.watermedia.api.codecs.gif.GifDecoder;
import org.watermedia.api.codecs.gif.GifDemuxer;
import org.watermedia.api.codecs.gif.GifEncoder;
import org.watermedia.api.codecs.gif.GifMuxer;
import org.watermedia.api.codecs.jpeg.JpegDecoder;
import org.watermedia.api.codecs.jpeg.JpegDemuxer;
import org.watermedia.api.codecs.netpbm.NetpbmDecoder;
import org.watermedia.api.codecs.netpbm.NetpbmDemuxer;
import org.watermedia.api.codecs.png.PngDecoder;
import org.watermedia.api.codecs.png.PngDemuxer;
import org.watermedia.api.codecs.png.PngEncoder;
import org.watermedia.api.codecs.png.PngMuxer;
import org.watermedia.api.codecs.svg.SvgDecoder;
import org.watermedia.api.codecs.svg.SvgDemuxer;
import org.watermedia.api.codecs.webp.WebpDecoder;
import org.watermedia.api.codecs.webp.WebpDemuxer;
import org.watermedia.api.util.MediaType;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.watermedia.WaterMedia.LOGGER;

// WHAT IMPLEMENTS EACH CODEC AND FORMAT: THE HOUSE-MADE ONES, FFMPEG AND THE ONES MODS REGISTER, FROM ANY THREAD AND BEFORE
// WaterMedia STARTS. A HOUSE-MADE FORMAT NEVER REACHES FFMPEG, SO IMAGES WORK WITHOUT IT
public final class Registry {
    private static final Marker IT = MarkerManager.getMarker(Registry.class.getSimpleName());

    // NAMES OF THE BUILT-IN CODECS AND WHAT EACH CARRIES
    private static final Map<String, MediaType> KINDS = Map.ofEntries(
            Map.entry("H264", MediaType.VIDEO), Map.entry("HEVC", MediaType.VIDEO), Map.entry("AV1", MediaType.VIDEO),
            Map.entry("VP8", MediaType.VIDEO), Map.entry("VP9", MediaType.VIDEO), Map.entry("PRORES", MediaType.VIDEO),
            Map.entry("PNG", MediaType.IMAGE), Map.entry("GIF", MediaType.IMAGE), Map.entry("VP8L", MediaType.IMAGE),
            Map.entry("JPEG", MediaType.IMAGE), Map.entry("NETPBM", MediaType.IMAGE), Map.entry("SVG", MediaType.IMAGE),
            Map.entry("BC1", MediaType.IMAGE), Map.entry("BC3", MediaType.IMAGE), Map.entry("BC7", MediaType.IMAGE),
            Map.entry("OPUS", MediaType.AUDIO), Map.entry("VORBIS", MediaType.AUDIO), Map.entry("AAC", MediaType.AUDIO),
            Map.entry("MP3", MediaType.AUDIO), Map.entry("FLAC", MediaType.AUDIO), Map.entry("PCM", MediaType.AUDIO));
    private static final List<String> HOUSE_FORMATS = List.of("PNG", "GIF", "WEBP", "JPEG", "NETPBM", "SVG", "DDS");
    private static final List<String> FFMPEG_FORMATS = List.of("MP4", "MOV", "MKV", "WEBM", "OGG", "MP3", "M4A");

    private static final Map<String, Implementation> CODECS = new ConcurrentHashMap<>();
    private static final List<Format> FORMATS = new CopyOnWriteArrayList<>();

    private Registry() {}

    // NAMES
    public static String canonical(final String codec) {
        if (codec == null || codec.isBlank()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_NAME) + "Failed to read the codec due to missing name");
        return codec.strip().toUpperCase(Locale.ROOT);
    }

    public static MediaType kind(final String codec) {
        final String name = canonical(codec);
        final MediaType kind = KINDS.get(name);
        if (kind != null) return kind;
        final Implementation registered = CODECS.get(name);
        return registered == null ? FFCodecs.kind(name) : registered.kind();
    }

    // THE CANONICAL NAME OF A CODEC A CALLER CHOSE, REFUSED WITH THE VALID ONES WHEN NOBODY KNOWS IT
    public static String known(final String codec) {
        final String name = canonical(codec);
        if (kind(name) != null) return name;
        final TreeSet<String> names = new TreeSet<>(KINDS.keySet());
        names.addAll(CODECS.keySet());
        throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_UNKNOWN) + "Failed to find the codec " + codec + ", the known ones are " + String.join(", ", names));
    }

    // REGISTRATION
    public static void register(final String codec, final MediaType kind, final Class<? extends Decoder> decoder, final Class<? extends Encoder> encoder) {
        final String name = canonical(codec);
        if (kind != MediaType.IMAGE && kind != MediaType.VIDEO && kind != MediaType.AUDIO)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_KIND) + "Failed to register the codec " + name + ", it is neither picture nor sound: " + kind);
        if (decoder == null && encoder == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_EMPTY) + "Failed to register the codec " + name + " due to no decoder and no encoder");
        // THE NAMES FFMPEG KNOWS CAN GET A FALLBACK FOR WHEN IT IS MISSING. WHAT IS HOUSE-MADE ALWAYS WORKS
        final MediaType builtIn = KINDS.get(name);
        if (builtIn == MediaType.IMAGE && (decoder != null || name.equals(Codec.PNG) || name.equals(Codec.GIF) || name.startsWith("BC"))) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_HOUSE) + "Failed to register the codec " + name + ", WaterMedia already implements it");
        if (builtIn != null && builtIn != kind) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_OTHER_KIND) + "Failed to register the codec " + name + " as " + kind + ", it is " + builtIn);
        final Implementation implementation = new Implementation(kind,
                decoder == null ? null : constructor(decoder, MediaInfo.Track.class), encoder == null ? null : constructor(encoder, MediaInfo.Track.class, Encoding.class));
        if (CODECS.putIfAbsent(name, implementation) != null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_TAKEN) + "Failed to register the codec " + name + ", the name is already taken");
        LOGGER.info(IT, "Registered the codec {} with decoder {} and encoder {}", name, decoder, encoder);
    }

    public static synchronized void register(final Muldex muldex, final MediaType type, final byte[] magic, final Class<? extends Demuxer> demuxer, final Class<? extends Muxer> muxer) {
        if (muldex == null || magic == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_NULL) + "Failed to register the format due to null format or signature");
        if (type != MediaType.IMAGE && type != MediaType.VIDEO && type != MediaType.AUDIO)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_TYPE) + "Failed to register the format " + muldex + ", it is neither picture nor sound: " + type);
        if (demuxer == null && muxer == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_EMPTY) + "Failed to register the format " + muldex + " due to no demuxer and no muxer");
        if (muldex.codecs().isEmpty()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_CODECS) + "Failed to register the format " + muldex + ", it names no codec");
        if (house(muldex) || FFMPEG_FORMATS.contains(muldex.name()) || format(muldex) != null)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_TAKEN) + "Failed to register the format " + muldex + ", the name is already taken");
        FORMATS.add(new Format(muldex, type, magic.clone(), demuxer == null ? null : constructor(demuxer, ByteBuffer.class),
                muxer == null ? null : constructor(muxer, OutputStream.class, Encoding.class)));
        LOGGER.info(IT, "Registered the format {} with demuxer {} and muxer {}", muldex, demuxer, muxer);
    }

    // FORMATS
    // WHETHER ANY MOD REGISTERED A FORMAT, SO A PLAYER ONLY LOOKS AT THE FIRST BYTES OF ITS SOURCE WHEN ONE DID
    public static boolean registered() { return !FORMATS.isEmpty(); }

    // HOW MANY BYTES OF A SOURCE TELL WHETHER A MOD REGISTERED ITS FORMAT, 0 WHILE NONE OF THEM OPENS ANY
    public static int signature() {
        int longest = 0;
        boolean opens = false;
        for (final Format format: FORMATS) {
            opens |= format.demuxer() != null;
            longest = Math.max(longest, format.magic().length);
        }
        return opens ? longest : 0;
    }

    public static boolean house(final Muldex muldex) { return HOUSE_FORMATS.contains(muldex.name()); }

    public static boolean ffmpeg(final Muldex muldex) { return FFMPEG_FORMATS.contains(muldex.name()); }

    public static Format format(final Muldex muldex) {
        for (final Format format: FORMATS) if (format.muldex().equals(muldex)) return format;
        return null;
    }

    // THE REGISTERED FORMAT WHOSE SIGNATURE STARTS AT offset, OR NULL. AN EMPTY ONE ONLY OPENS WHEN FORCED
    public static Format format(final ByteBuffer source, final int offset) {
        for (final Format format: FORMATS) if (format.magic().length > 0 && DataTool.startsWith(source, offset, format.magic())) return format;
        return null;
    }

    // WHETHER A SOURCE OPENS WITHOUT FFMPEG, WHICH NEEDS IT WHOLE IN MEMORY; A NULL FORMAT IS THE ONE ITS SIGNATURE NAMES. ONE THAT
    // NEVER OPENS IS REFUSED HERE, BEFORE IT IS READ
    public static boolean own(final Muldex muldex, final ByteBuffer head) throws UnsupportedFormatException {
        if (Muldex.DDS.equals(muldex)) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_DDS) + "Failed to open the DDS, its blocks go to the GPU as they are, use CodecsAPI.decode(...)");
        if (muldex != null && house(muldex)) return true;
        final Format format = muldex != null ? format(muldex) : format(head, head.position());
        if (format != null && format.demuxer() == null) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_DEMUXER) + "Failed to open the source, " + format.muldex() + " was registered without a demuxer");
        return format != null;
    }

    // THE DEMUXER OF A HOUSE-MADE OR REGISTERED FORMAT, OR NULL WHEN IT IS FOR FFMPEG
    public static Demuxer demuxer(final Muldex muldex, final ByteBuffer source) throws IOException {
        if (muldex != null && house(muldex)) return switch (muldex.name()) {
            case "PNG" -> new PngDemuxer(source);
            case "GIF" -> new GifDemuxer(source);
            case "WEBP" -> new WebpDemuxer(source);
            case "JPEG" -> new JpegDemuxer(source);
            case "NETPBM" -> new NetpbmDemuxer(source);
            case "SVG" -> new SvgDemuxer(source);
            default -> throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_DDS_DEMUXER) + "Failed to open the DDS, its blocks go to the GPU as they are, use CodecsAPI.decode(...)");
        };
        final Format format = muldex != null ? format(muldex) : format(source, source.position());
        if (format == null) return null;
        if (format.demuxer() == null) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_WRITE_ONLY) + "Failed to open the source, " + format.muldex() + " was registered without a demuxer");
        return create(format.demuxer(), source.slice());
    }

    // THE MUXER OF A HOUSE-MADE OR REGISTERED FORMAT OVER A STREAM IT OWNS FROM NOW ON
    public static Muxer muxer(final Muldex muldex, final OutputStream out, final Encoding encoding) throws IOException {
        final Encoding settings = encoding == null ? Encoding.DEFAULT : encoding;
        final Format format = format(muldex);
        if (format != null && format.muxer() != null) return create(format.muxer(), out, settings);
        return switch (muldex.name()) {
            case "PNG" -> new PngMuxer(out, settings);
            case "GIF" -> new GifMuxer(out, settings);
            case "DDS" -> new DdsMuxer(out, settings);
            default -> throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_MUXER) + "Failed to open the target, nothing writes " + muldex);
        };
    }

    // CODECS
    public static boolean decodes(final Muldex muldex, final String codec) {
        if (muldex.equals(Muldex.DDS)) return false; // THE GPU SAMPLES ITS BLOCKS, NOBODY DECODES THEM
        if (house(muldex)) return KINDS.get(codec) == MediaType.IMAGE || codec.equals(Codec.VP8);
        final Format format = format(muldex);
        if (format == null ? !CodecsAPI.ffmpegLoaded() : format.demuxer() == null) return false;
        final Implementation registered = CODECS.get(codec);
        return FFCodecs.decodes(codec) || (format != null && KINDS.get(codec) == MediaType.IMAGE && !codec.startsWith("BC"))
                || registered != null && registered.decoder() != null;
    }

    public static boolean encodes(final Muldex muldex, final String codec) {
        if (house(muldex)) return switch (muldex.name()) {
            case "PNG", "GIF" -> codec.equals(muldex.name());
            case "DDS" -> (codec.equals(Codec.BC1) || codec.equals(Codec.BC3) || codec.equals(Codec.BC7)) && Ispc.available();
            default -> false;
        };
        final Format format = format(muldex);
        if (format == null ? !ffmpeg(muldex) || !CodecsAPI.ffmpegLoaded() : format.muxer() == null) return false;
        final Implementation registered = CODECS.get(codec);
        // FFMPEG WRITES ONLY WHAT IT HAS AN ID FOR. THE PACKETS OF THE HOUSE-MADE ENCODERS ONLY MEAN SOMETHING TO THEIR OWN MUXERS
        return FFCodecs.encodes(codec) || registered != null && registered.encoder() != null && (format != null || FFCodecs.knows(codec));
    }

    public static <T> T create(final Constructor<? extends T> constructor, final Object... arguments) throws IOException {
        try {
            return constructor.newInstance(arguments);
        } catch (final InvocationTargetException e) {
            if (e.getCause() instanceof final IOException io) throw io;
            if (e.getCause() instanceof final RuntimeException runtime) throw runtime;
            if (e.getCause() instanceof final Error error) throw error;
            throw new IOException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CREATE) + "Failed to create " + constructor.getDeclaringClass().getName(), e.getCause());
        } catch (final ReflectiveOperationException e) {
            throw new IOException(DataTool.errCode(WaterMedia.ERR_REGISTRY_INSTANTIATE) + "Failed to instantiate " + constructor.getDeclaringClass().getName(), e);
        }
    }

    // A DECODER FOR A TRACK OF A FORMAT: THE HOUSE-MADE ONES FOR IMAGES, AND THE REGISTERED ONES WHERE FFMPEG HAS NONE
    public static Decoder decoder(final Muldex muldex, final MediaInfo.Track track) throws IOException {
        // A HOUSE-MADE FORMAT, AND AN IMAGE CODEC INSIDE A REGISTERED ONE OR A COVER FFMPEG WAS BUILT WITHOUT
        final boolean own = house(muldex) || format(muldex) != null;
        switch (track.codec()) {
            case Codec.PNG -> { if (own) return new PngDecoder(track); }
            case Codec.JPEG -> { if (own) return new JpegDecoder(track); }
            case Codec.GIF -> { return new GifDecoder(track); }
            case Codec.VP8L, "WEBP" -> { return new WebpDecoder(track); }
            case Codec.VP8 -> { if (house(muldex)) return new WebpDecoder(track); }
            case Codec.NETPBM -> { return new NetpbmDecoder(track); }
            case Codec.SVG -> { return new SvgDecoder(track); }
            default -> {}
        }
        if (FFCodecs.decodes(track.codec())) return FFDecoder.open(track);
        final Implementation registered = CODECS.get(track.codec());
        if (registered != null && registered.decoder() != null) return create(registered.decoder(), track);
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_DECODER) + "Failed to open a decoder for " + track.codec() + " of " + muldex + ", this install decodes " + muldex.decoders());
    }

    // AN ENCODER FOR A TRACK OF A FORMAT, OPEN AND WITH ITS CONFIG
    public static Encoder encoder(final Muldex muldex, final MediaInfo.Track track, final Encoding encoding) throws IOException {
        if (house(muldex)) switch (track.codec()) {
            case Codec.PNG -> { return new PngEncoder(track, encoding); }
            case Codec.GIF -> { return new GifEncoder(track, encoding); }
            case Codec.BC1, Codec.BC3, Codec.BC7 -> { return new BcEncoder(track, encoding); }
            default -> {}
        }
        if (FFCodecs.encodes(track.codec())) return new FFEncoder(track, encoding, muldex);
        final Implementation registered = CODECS.get(track.codec());
        if (registered != null && registered.encoder() != null) return create(registered.encoder(), track, encoding);
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_ENCODER) + "Failed to open an encoder for " + track.codec() + " into " + muldex + ", this install encodes " + muldex.encoders());
    }

    // UTILITY
    private static <T> Constructor<? extends T> constructor(final Class<? extends T> type, final Class<?>... parameters) {
        Throwable cause = null;
        boolean reachable = !Modifier.isAbstract(type.getModifiers());
        for (Class<?> outer = type; outer != null; outer = outer.getEnclosingClass()) reachable &= Modifier.isPublic(outer.getModifiers());
        try {
            if (reachable) return type.getConstructor(parameters);
        } catch (final NoSuchMethodException e) {
            cause = e;
        }
        final StringBuilder expected = new StringBuilder();
        for (final Class<?> parameter: parameters) expected.append(expected.isEmpty() ? "" : ", ").append(parameter.getSimpleName());
        throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CONSTRUCTOR) + "Failed to register " + type.getName() + ", it must be a public concrete class with a public constructor (" + expected + ")", cause);
    }

    // NESTED TYPES
    public record Implementation(MediaType kind, Constructor<? extends Decoder> decoder, Constructor<? extends Encoder> encoder) {}

    public record Format(Muldex muldex, MediaType type, byte[] magic, Constructor<? extends Demuxer> demuxer, Constructor<? extends Muxer> muxer) {}
}
