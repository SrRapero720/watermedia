package org.watermedia.api.codecs;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.ffmpeg.FFCodecs;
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
final class Registry {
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
    static String canonical(final String codec) {
        if (codec == null || codec.isBlank()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_NAME) + "Failed to read the codec due to missing name");
        return codec.strip().toUpperCase(Locale.ROOT);
    }

    static MediaType kind(final String codec) {
        final String name = canonical(codec);
        final MediaType kind = KINDS.get(name);
        if (kind != null) return kind;
        final Implementation registered = CODECS.get(name);
        return registered == null ? null : registered.kind();
    }

    // THE CANONICAL NAME OF A CODEC A CALLER CHOSE, REFUSED WITH THE VALID ONES WHEN NOBODY KNOWS IT
    static String known(final String codec) {
        final String name = canonical(codec);
        if (kind(name) != null) return name;
        final TreeSet<String> names = new TreeSet<>(KINDS.keySet());
        names.addAll(CODECS.keySet());
        throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_UNKNOWN) + "Failed to find the codec " + codec + ", the known ones are " + String.join(", ", names));
    }

    // REGISTRATION
    static void register(final String codec, final MediaType kind, final Class<? extends Decoder> decoder, final Class<? extends Encoder> encoder) {
        final String name = canonical(codec);
        if (kind != MediaType.IMAGE && kind != MediaType.VIDEO && kind != MediaType.AUDIO)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_KIND) + "Failed to register the codec " + name + ", it is neither picture nor sound: " + kind);
        if (decoder == null && encoder == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_EMPTY) + "Failed to register the codec " + name + " due to no decoder and no encoder");
        // THE NAMES FFMPEG KNOWS CAN GET A FALLBACK FOR WHEN IT IS MISSING. THE HOUSE-MADE ONES ALWAYS WORK
        final MediaType builtIn = KINDS.get(name);
        if (builtIn == MediaType.IMAGE) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_HOUSE) + "Failed to register the codec " + name + ", WaterMedia already implements it");
        if (builtIn != null && builtIn != kind) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_OTHER_KIND) + "Failed to register the codec " + name + " as " + kind + ", it is " + builtIn);
        final Implementation implementation = new Implementation(kind,
                decoder == null ? null : constructor(decoder, MediaInfo.Track.class), encoder == null ? null : constructor(encoder, MediaInfo.Track.class, Encoding.class));
        if (CODECS.putIfAbsent(name, implementation) != null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CODEC_TAKEN) + "Failed to register the codec " + name + ", the name is already taken");
        LOGGER.info(IT, "Registered the codec {} with decoder {} and encoder {}", name, decoder, encoder);
    }

    static synchronized void register(final Muldex muldex, final MediaType type, final byte[] magic, final Class<? extends Demuxer> demuxer, final Class<? extends Muxer> muxer) {
        if (muldex == null || type == null || magic == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_NULL) + "Failed to register the format due to null format, type or signature");
        if (demuxer == null && muxer == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_EMPTY) + "Failed to register the format " + muldex + " due to no demuxer and no muxer");
        if (house(muldex) || FFMPEG_FORMATS.contains(muldex.name()) || format(muldex) != null)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_FORMAT_TAKEN) + "Failed to register the format " + muldex + ", the name is already taken");
        FORMATS.add(new Format(muldex, type, magic.clone(), demuxer == null ? null : constructor(demuxer, ByteBuffer.class),
                muxer == null ? null : constructor(muxer, OutputStream.class, Encoding.class)));
        LOGGER.info(IT, "Registered the format {} with demuxer {} and muxer {}", muldex, demuxer, muxer);
    }

    // FORMATS
    static boolean house(final Muldex muldex) { return HOUSE_FORMATS.contains(muldex.name()); }

    static boolean ffmpeg(final Muldex muldex) { return FFMPEG_FORMATS.contains(muldex.name()); }

    static Format format(final Muldex muldex) {
        for (final Format format: FORMATS) if (format.muldex().equals(muldex)) return format;
        return null;
    }

    // THE REGISTERED FORMAT WHOSE SIGNATURE STARTS AT offset, OR NULL. AN EMPTY ONE ONLY OPENS WHEN FORCED
    static Format format(final ByteBuffer source, final int offset) {
        for (final Format format: FORMATS) if (format.magic().length > 0 && DataTool.startsWith(source, offset, format.magic())) return format;
        return null;
    }

    // CODECS
    static boolean decodes(final Muldex muldex, final String codec) {
        if (muldex.equals(Muldex.DDS)) return false; // THE GPU SAMPLES ITS BLOCKS, NOBODY DECODES THEM
        if (house(muldex)) return true;
        final Format format = format(muldex);
        if (format != null && format.demuxer() == null) return false;
        final Implementation registered = CODECS.get(codec);
        return FFCodecs.decodes(codec) || (format != null && KINDS.get(codec) == MediaType.IMAGE && !codec.startsWith("BC"))
                || registered != null && registered.decoder() != null;
    }

    static boolean encodes(final Muldex muldex, final String codec) {
        if (house(muldex)) return switch (muldex.name()) {
            case "PNG", "GIF" -> true;
            default -> false;
        };
        final Format format = format(muldex);
        if (format == null ? !ffmpeg(muldex) : format.muxer() == null) return false;
        final Implementation registered = CODECS.get(codec);
        // FFMPEG WRITES ONLY WHAT IT HAS AN ID FOR
        return FFCodecs.encodes(codec) || format != null && (codec.equals(Codec.PNG) || codec.equals(Codec.GIF))
                || registered != null && registered.encoder() != null && (format != null || FFCodecs.knows(codec));
    }

    static <T> T create(final Constructor<? extends T> constructor, final Object... arguments) throws IOException {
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
    static Decoder decoder(final Muldex muldex, final MediaInfo.Track track) throws IOException {
        final Implementation registered = CODECS.get(track.codec());
        if (registered != null && registered.decoder() != null) return create(registered.decoder(), track);
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_DECODER) + "Failed to open a decoder for " + track.codec() + " of " + muldex + ", this install decodes " + muldex.decoders());
    }

    // AN ENCODER FOR A TRACK OF A FORMAT, OPEN AND WITH ITS CONFIG
    static Encoder encoder(final Muldex muldex, final MediaInfo.Track track, final Encoding encoding) throws IOException {
        final Implementation registered = CODECS.get(track.codec());
        if (registered != null && registered.encoder() != null) return create(registered.encoder(), track, encoding);
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_REGISTRY_NO_ENCODER) + "Failed to open an encoder for " + track.codec() + " into " + muldex + ", this install encodes " + muldex.encoders());
    }

    // UTILITY
    private static <T> Constructor<? extends T> constructor(final Class<? extends T> type, final Class<?>... parameters) {
        Throwable cause = null;
        try {
            if (Modifier.isPublic(type.getModifiers()) && !Modifier.isAbstract(type.getModifiers())) return type.getConstructor(parameters);
        } catch (final NoSuchMethodException e) {
            cause = e;
        }
        final StringBuilder expected = new StringBuilder();
        for (final Class<?> parameter: parameters) expected.append(expected.isEmpty() ? "" : ", ").append(parameter.getSimpleName());
        throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_REGISTRY_CONSTRUCTOR) + "Failed to register " + type.getName() + ", it must be a public concrete class with a public constructor (" + expected + ")", cause);
    }

    // NESTED TYPES
    record Implementation(MediaType kind, Constructor<? extends Decoder> decoder, Constructor<? extends Encoder> encoder) {}

    record Format(Muldex muldex, MediaType type, byte[] magic, Constructor<? extends Demuxer> demuxer, Constructor<? extends Muxer> muxer) {}
}
