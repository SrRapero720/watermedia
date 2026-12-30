package org.watermedia.tools;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIOContext;
import org.watermedia.natives.ffmpeg.avutil.AVChannelLayout;
import org.watermedia.natives.ffmpeg.avutil.AVClass;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVPixFmtDescriptor;
import org.watermedia.natives.ffmpeg.global.avformat;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.TreeSet;

import static org.watermedia.natives.ffmpeg.global.avutil.*;

/** FFmpeg helpers shared by the codecs and the FFmpeg player: pixel formats, native errors and strings, native origin and TLS. */
public final class FFTool {
    /** 8-bit packed BGRA, the layout every scaler conversion produces. */
    public static final Pixels BGRA = new Pixels(PixelFormat.BGRA, 8);

    // NATIVE STATE, PUBLISHED ONCE WHEN FFMPEG STARTS AND KEPT FOR THE LIFE OF THE PROCESS
    private static volatile boolean bundled;
    private static volatile boolean patched;
    private static volatile Certificates certificates;

    private FFTool() {}

    // FORMATS AND NATIVES
    /** Maps an FFmpeg pixel format to its engine layout, or null when no engine layout matches. */
    public static Pixels pixels(final int avPixFmt) {
        return switch (avPixFmt) {
            // 8-BIT PLANAR YUV
            case AV_PIX_FMT_YUV420P, AV_PIX_FMT_YUVJ420P -> new Pixels(PixelFormat.YUV420P, 8);
            case AV_PIX_FMT_YUV422P, AV_PIX_FMT_YUVJ422P -> new Pixels(PixelFormat.YUV422P, 8);
            case AV_PIX_FMT_YUV444P, AV_PIX_FMT_YUVJ444P -> new Pixels(PixelFormat.YUV444P, 8);
            // 8-BIT SEMI-PLANAR
            case AV_PIX_FMT_NV12 -> new Pixels(PixelFormat.NV12, 8);
            case AV_PIX_FMT_NV21 -> new Pixels(PixelFormat.NV21, 8);
            // 8-BIT PACKED RGB
            case AV_PIX_FMT_BGRA  -> BGRA;
            case AV_PIX_FMT_RGBA  -> new Pixels(PixelFormat.RGBA, 8);
            case AV_PIX_FMT_RGB24 -> new Pixels(PixelFormat.RGB, 8);
            // 8-BIT GRAYSCALE
            case AV_PIX_FMT_GRAY8 -> new Pixels(PixelFormat.GRAY, 8);
            // 8-BIT PACKED YUV
            case AV_PIX_FMT_YUYV422 -> new Pixels(PixelFormat.YUYV, 8);
            case AV_PIX_FMT_UYVY422 -> new Pixels(PixelFormat.UYVY, 8);
            // 8-BIT YUVA (4-PLANE)
            case AV_PIX_FMT_YUVA420P -> new Pixels(PixelFormat.YUVA420P, 8);
            case AV_PIX_FMT_YUVA422P -> new Pixels(PixelFormat.YUVA422P, 8);
            case AV_PIX_FMT_YUVA444P -> new Pixels(PixelFormat.YUVA444P, 8);
            // 10-BIT PLANAR YUV
            case AV_PIX_FMT_YUV420P10LE -> new Pixels(PixelFormat.YUV420P, 10);
            case AV_PIX_FMT_YUV422P10LE -> new Pixels(PixelFormat.YUV422P, 10);
            case AV_PIX_FMT_YUV444P10LE -> new Pixels(PixelFormat.YUV444P, 10);
            // 10-BIT YUVA
            case AV_PIX_FMT_YUVA420P10LE -> new Pixels(PixelFormat.YUVA420P, 10);
            case AV_PIX_FMT_YUVA422P10LE -> new Pixels(PixelFormat.YUVA422P, 10);
            case AV_PIX_FMT_YUVA444P10LE -> new Pixels(PixelFormat.YUVA444P, 10);
            // 12-BIT PLANAR YUV
            case AV_PIX_FMT_YUV420P12LE -> new Pixels(PixelFormat.YUV420P, 12);
            case AV_PIX_FMT_YUV422P12LE -> new Pixels(PixelFormat.YUV422P, 12);
            case AV_PIX_FMT_YUV444P12LE -> new Pixels(PixelFormat.YUV444P, 12);
            // 12-BIT YUVA
            case AV_PIX_FMT_YUVA422P12LE -> new Pixels(PixelFormat.YUVA422P, 12);
            case AV_PIX_FMT_YUVA444P12LE -> new Pixels(PixelFormat.YUVA444P, 12);
            // 16-BIT PLANAR YUV
            case AV_PIX_FMT_YUV420P16LE -> new Pixels(PixelFormat.YUV420P, 16);
            case AV_PIX_FMT_YUV422P16LE -> new Pixels(PixelFormat.YUV422P, 16);
            case AV_PIX_FMT_YUV444P16LE -> new Pixels(PixelFormat.YUV444P, 16);
            // 16-BIT YUVA
            case AV_PIX_FMT_YUVA420P16LE -> new Pixels(PixelFormat.YUVA420P, 16);
            case AV_PIX_FMT_YUVA422P16LE -> new Pixels(PixelFormat.YUVA422P, 16);
            case AV_PIX_FMT_YUVA444P16LE -> new Pixels(PixelFormat.YUVA444P, 16);
            // P010/P016: LEFT-SHIFTED 10/16-BIT NV12, MAPPED AS 16-BIT (bitScale=1.0 IS CORRECT)
            case AV_PIX_FMT_P010LE, AV_PIX_FMT_P016LE -> new Pixels(PixelFormat.NV12, 16);
            // HIGH-BIT GRAYSCALE
            case AV_PIX_FMT_GRAY10LE  -> new Pixels(PixelFormat.GRAY, 10);
            case AV_PIX_FMT_GRAY12LE  -> new Pixels(PixelFormat.GRAY, 12);
            case AV_PIX_FMT_GRAY16LE  -> new Pixels(PixelFormat.GRAY, 16);
            case AV_PIX_FMT_GRAYF32LE -> new Pixels(PixelFormat.GRAY, 32);
            // 16-BIT PACKED RGB
            case AV_PIX_FMT_RGB48LE  -> new Pixels(PixelFormat.RGB, 16);
            case AV_PIX_FMT_RGBA64LE -> new Pixels(PixelFormat.RGBA, 16);
            default -> null;
        };
    }

    /** Maps an 8-bit engine layout to its FFmpeg pixel format; block-compressed layouts have none. */
    public static int avPixelFormat(final PixelFormat format) {
        return switch (format) {
            case GRAY -> AV_PIX_FMT_GRAY8;
            case RGB -> AV_PIX_FMT_RGB24;
            case RGBA -> AV_PIX_FMT_RGBA;
            case BGRA -> AV_PIX_FMT_BGRA;
            case YUYV -> AV_PIX_FMT_YUYV422;
            case UYVY -> AV_PIX_FMT_UYVY422;
            case NV12 -> AV_PIX_FMT_NV12;
            case NV21 -> AV_PIX_FMT_NV21;
            case YUV420P -> AV_PIX_FMT_YUV420P;
            case YUV422P -> AV_PIX_FMT_YUV422P;
            case YUV444P -> AV_PIX_FMT_YUV444P;
            case YUVA420P -> AV_PIX_FMT_YUVA420P;
            case YUVA422P -> AV_PIX_FMT_YUVA422P;
            case YUVA444P -> AV_PIX_FMT_YUVA444P;
            default -> throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTOOL_PIXEL_FORMAT) + "Failed to map the pixel format due to no FFmpeg equivalent: " + format);
        };
    }

    /** Maps an engine layout of {@code bits} per sample to its FFmpeg pixel format, or {@code AV_PIX_FMT_NONE} when it has none. */
    public static int avPixelFormat(final PixelFormat format, final int bits) {
        if (format.compressed()) return AV_PIX_FMT_NONE;
        return switch (bits) {
            case 8 -> avPixelFormat(format);
            case 10 -> switch (format) {
                case GRAY -> AV_PIX_FMT_GRAY10LE;
                case YUV420P -> AV_PIX_FMT_YUV420P10LE;
                case YUV422P -> AV_PIX_FMT_YUV422P10LE;
                case YUV444P -> AV_PIX_FMT_YUV444P10LE;
                case YUVA420P -> AV_PIX_FMT_YUVA420P10LE;
                case YUVA422P -> AV_PIX_FMT_YUVA422P10LE;
                case YUVA444P -> AV_PIX_FMT_YUVA444P10LE;
                default -> AV_PIX_FMT_NONE;
            };
            case 12 -> switch (format) {
                case GRAY -> AV_PIX_FMT_GRAY12LE;
                case YUV420P -> AV_PIX_FMT_YUV420P12LE;
                case YUV422P -> AV_PIX_FMT_YUV422P12LE;
                case YUV444P -> AV_PIX_FMT_YUV444P12LE;
                case YUVA422P -> AV_PIX_FMT_YUVA422P12LE;
                case YUVA444P -> AV_PIX_FMT_YUVA444P12LE;
                default -> AV_PIX_FMT_NONE;
            };
            case 16 -> switch (format) {
                case GRAY -> AV_PIX_FMT_GRAY16LE;
                case RGB -> AV_PIX_FMT_RGB48LE;
                case RGBA -> AV_PIX_FMT_RGBA64LE;
                case BGRA -> AV_PIX_FMT_BGRA64LE;
                case NV12 -> AV_PIX_FMT_P016LE; // P010 TOO: ITS SAMPLES COME SHIFTED UP TO 16 BITS
                case YUV420P -> AV_PIX_FMT_YUV420P16LE;
                case YUV422P -> AV_PIX_FMT_YUV422P16LE;
                case YUV444P -> AV_PIX_FMT_YUV444P16LE;
                case YUVA420P -> AV_PIX_FMT_YUVA420P16LE;
                case YUVA422P -> AV_PIX_FMT_YUVA422P16LE;
                case YUVA444P -> AV_PIX_FMT_YUVA444P16LE;
                default -> AV_PIX_FMT_NONE;
            };
            case 32 -> format == PixelFormat.GRAY ? AV_PIX_FMT_GRAYF32LE : AV_PIX_FMT_NONE;
            default -> AV_PIX_FMT_NONE;
        };
    }

    /**
     * Maps the color tags of a frame or a stream; what it leaves unspecified falls back to {@link Colorimetry#guess}. RGB has no
     * matrix and spans every code, and gray of any depth and the legacy YUVJ layouts default to the full range, as swscale treats them.
     */
    public static Colorimetry color(final int avPixFmt, final int width, final int height, final int space, final int range,
                                    final int location, final int transfer, final int primaries) {
        final AVPixFmtDescriptor desc = av_pix_fmt_desc_get(avPixFmt);
        final int flags = isNull(desc) ? 0 : (int) desc.flags();
        final boolean gray = !isNull(desc) && desc.nb_components() > 0 && desc.nb_components() <= 2
                && (flags & (AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_PAL | AV_PIX_FMT_FLAG_HWACCEL)) == 0;
        final Colorimetry guess = Colorimetry.guess(gray ? PixelFormat.GRAY : null, width, height);
        final Colorimetry.Matrix matrix = switch (space) {
            case AVCOL_SPC_BT709, AVCOL_SPC_SMPTE240M -> Colorimetry.Matrix.BT709;
            case AVCOL_SPC_BT470BG, AVCOL_SPC_SMPTE170M, AVCOL_SPC_FCC -> Colorimetry.Matrix.BT601;
            case AVCOL_SPC_BT2020_NCL, AVCOL_SPC_BT2020_CL -> Colorimetry.Matrix.BT2020;
            default -> guess.matrix();
        };
        final Colorimetry.Transfer curve = transfer == AVCOL_TRC_SMPTE2084 ? Colorimetry.Transfer.PQ
                : transfer == AVCOL_TRC_ARIB_STD_B67 ? Colorimetry.Transfer.HLG : Colorimetry.Transfer.SDR;
        if ((flags & (AV_PIX_FMT_FLAG_RGB | AV_PIX_FMT_FLAG_PAL)) != 0)
            return new Colorimetry(Colorimetry.Matrix.RGB, true, false, false, curve, primaries == AVCOL_PRI_BT2020);
        final boolean jpeg = avPixFmt == AV_PIX_FMT_YUVJ420P || avPixFmt == AV_PIX_FMT_YUVJ422P || avPixFmt == AV_PIX_FMT_YUVJ444P
                || avPixFmt == AV_PIX_FMT_YUVJ411P || avPixFmt == AV_PIX_FMT_YUVJ440P;
        final boolean full = range == AVCOL_RANGE_JPEG || range != AVCOL_RANGE_MPEG && (jpeg || guess.full());
        final boolean tagged = location != AVCHROMA_LOC_UNSPECIFIED;
        final boolean cositedX = tagged
                ? location == AVCHROMA_LOC_LEFT || location == AVCHROMA_LOC_TOPLEFT || location == AVCHROMA_LOC_BOTTOMLEFT
                : guess.cositedX();
        final boolean cositedY = tagged ? location == AVCHROMA_LOC_TOPLEFT || location == AVCHROMA_LOC_TOP : guess.cositedY();
        final boolean wide = primaries == AVCOL_PRI_BT2020 || primaries == AVCOL_PRI_UNSPECIFIED && matrix == Colorimetry.Matrix.BT2020;
        return new Colorimetry(matrix, full, cositedX, cositedY, curve, wide);
    }

    /** Sets the channel order the engines play: FFmpeg's default one, but quad for 4, as OpenAL's quad is FL FR BL BR while the default 4.0 carries a center. */
    public static void layout(final AVChannelLayout layout, final int channels) {
        if (channels == 4) av_channel_layout_from_mask(layout, AV_CH_LAYOUT_QUAD);
        else av_channel_layout_default(layout, channels);
    }

    /** Maps an FFmpeg sample format, packed or planar, to its PCM sample type, or null when it has none. */
    public static SampleType sampleType(final int avSampleFormat) {
        return switch (avSampleFormat) {
            case AV_SAMPLE_FMT_U8, AV_SAMPLE_FMT_U8P -> SampleType.U8;
            case AV_SAMPLE_FMT_S16, AV_SAMPLE_FMT_S16P -> SampleType.S16;
            case AV_SAMPLE_FMT_S32, AV_SAMPLE_FMT_S32P -> SampleType.S32;
            case AV_SAMPLE_FMT_FLT, AV_SAMPLE_FMT_FLTP -> SampleType.FLT;
            case AV_SAMPLE_FMT_DBL, AV_SAMPLE_FMT_DBLP -> SampleType.DBL;
            default -> null;
        };
    }

    /** Maps a PCM sample type to its packed (interleaved) FFmpeg sample format. */
    public static int avSampleFormat(final SampleType type) {
        return switch (type) {
            case U8 -> AV_SAMPLE_FMT_U8;
            case S16 -> AV_SAMPLE_FMT_S16;
            case S32 -> AV_SAMPLE_FMT_S32;
            case FLT -> AV_SAMPLE_FMT_FLT;
            case DBL -> AV_SAMPLE_FMT_DBL;
        };
    }

    /** Decodes a negative FFmpeg return code into its native message. */
    public static String error(final int code) {
        final byte[] detail = new byte[256];
        return av_strerror(code, detail, detail.length) >= 0 ? new String(detail, StandardCharsets.UTF_8).trim() : "unknown native error";
    }

    /** Creates an exception naming the failed FFmpeg operation, its native message and its code. */
    public static IOException failure(final String operation, final int code) {
        return new IOException(DataTool.errCode(WaterMedia.ERR_FFTOOL_OPERATION) + "Failed to run FFmpeg operation " + operation + ": " + error(code) + " (" + code + ")");
    }

    /** Returns whether a native pointer is missing or null. */
    public static boolean isNull(final Pointer pointer) { return pointer == null || pointer.isNull(); }

    /** Keeps an open file served without ranges from starting over in the middle when its connection drops: the read fails instead. */
    public static void keepPosition(final AVFormatContext context) {
        // reconnect_streamed ASKS FOR THE BODY AGAIN FROM ITS FIRST BYTE, WHICH ONLY A LIVE FEED (NO LENGTH) CONTINUES WITH
        final AVIOContext io = context.pb();
        if (!isNull(io) && io.seekable() == 0 && avformat.avio_size(io) > 0) av_opt_set_int(io, "reconnect_streamed", 0, AV_OPT_SEARCH_CHILDREN);
    }

    /** Reads a native string, or returns {@code orElse} as text when the pointer is null. */
    public static String string(final BytePointer pointer, final Object orElse) {
        return !isNull(pointer) ? pointer.getString() : orElse != null ? String.valueOf(orElse) : null;
    }

    /** Returns a library version packed by {@code AV_VERSION_INT}, such as {@code avformat_version()}, as {@code major.minor.micro}. */
    public static String parseVersion(final int version) {
        return (version >> 16) + "." + ((version >> 8) & 0xFF) + "." + (version & 0xFF);
    }

    /** Returns whether the natives link the Vulkan bindings of libavutil; a JNI library built without them lacks their symbols. */
    public static boolean vulkanBindings() {
        try {
            final Pointer extensions = av_vk_get_optional_device_extensions(new IntPointer(1));
            if (isNull(extensions)) return false;
            av_free(extensions);
            return true;
        } catch (final RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** Returns whether the loaded natives came from WaterMedia Binaries, whose FFmpeg exports its Vulkan decoder pools. */
    public static boolean bundled() { return bundled; }

    /** Records whether the loaded natives came from WaterMedia Binaries; the FFmpeg boot calls it once. */
    public static void bundled(final boolean value) { bundled = value; }

    /**
     * Returns whether the loaded natives carry the WaterMedia network patches, which hand the TLS policy to nested HLS and
     * DASH connections and keep credential headers on their origin; {@link #startTLS()} probes it.
     */
    public static boolean patched() { return patched; }

    // NATIVE TLS
    /** Exports the JVM trust anchors as the PEM bundle every input verifies against, a file of the temporary directory named after its content, after probing the patched transport options; unpatched natives must verify peers by default. */
    public static void startTLS() throws Exception {
        // THE PATCHES ADD THESE OPTIONS: HTTP KEEPS THE TLS POLICY AND THE CREDENTIAL ORIGIN, HLS AND DASH HAND THEM TO NESTED REQUESTS
        boolean complete = true;
        for (final String protocol: new String[] { "http", "https", "hls", "dash" }) {
            final boolean http = protocol.equals("http") || protocol.equals("https");
            final AVClass type;
            if (http) {
                type = avformat.avio_protocol_get_class(protocol);
            } else {
                final var format = avformat.av_find_input_format(protocol);
                type = isNull(format) ? null : format.priv_class();
            }
            if (isNull(type)) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_TRANSPORT) + "Failed to start native TLS due to unavailable transport: " + protocol);
            try (final var object = new PointerPointer<AVClass>(1).put(type)) {
                for (final String option: http ? new String[] { "tls_verify", "ca_file", "header_origin" } : new String[] { "protocol_opts" })
                    complete &= !isNull(av_opt_find(object, option, null, 0, AV_OPT_SEARCH_FAKE_OBJ));
            }
        }
        // AN UNPATCHED BUILD (A CUSTOM ONE) LEAVES NESTED CONNECTIONS TO THE DEFAULTS OF ITS tls PROTOCOL, WHICH MUST VERIFY THE PEER
        if (!complete) {
            final AVClass tls = avformat.avio_protocol_get_class("tls");
            boolean verifies = false;
            if (!isNull(tls)) try (final var object = new PointerPointer<AVClass>(1).put(tls)) {
                final var verify = av_opt_find(object, "tls_verify", null, 0, AV_OPT_SEARCH_FAKE_OBJ);
                verifies = !isNull(verify) && verify.default_val_i64() == 1;
            }
            if (!verifies) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_PATCHES) + "Failed to start native TLS due to FFmpeg natives that skip certificate checks on nested connections, use the bundled FFmpeg");
        }

        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        final var anchors = new TreeSet<String>();
        final var encoder = Base64.getMimeEncoder(64, new byte[] { '\n' });
        for (final var manager: factory.getTrustManagers()) {
            if (manager instanceof final X509TrustManager trust)
                for (final var certificate: trust.getAcceptedIssuers())
                    anchors.add(encoder.encodeToString(certificate.getEncoded()));
        }
        if (anchors.isEmpty()) throw new CertificateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_NO_ANCHORS) + "Failed to export the trust anchors due to no certificate authorities in the JVM truststore");
        final var pem = new StringBuilder();
        for (final String certificate: anchors)
            pem.append("-----BEGIN CERTIFICATE-----\n").append(certificate).append("\n-----END CERTIFICATE-----\n");

        // THE NAME COMES FROM THE CONTENT: EVERY START WITH THIS TRUSTSTORE REUSES ONE FILE, SO A KILLED PROCESS LEAVES NO ORPHAN
        final byte[] bytes = pem.toString().getBytes(StandardCharsets.US_ASCII);
        final Path bundle = WaterMedia.tmp().resolve("watermedia-ca-" + HexFormat.of().formatHex(DataTool.sha256(bytes), 0, 8) + ".pem");

        // THE NAME PROVES NOTHING ABOUT A FILE FOUND ON DISK: ANYTHING BUT THE EXACT BYTES IS REWRITTEN
        if (!Files.isRegularFile(bundle, LinkOption.NOFOLLOW_LINKS) || Files.size(bundle) != bytes.length || !Arrays.equals(Files.readAllBytes(bundle), bytes)) {
            Files.createDirectories(bundle.getParent());
            // WRITTEN IN PLACE AND CUT AT THE END: A PROCESS STARTING AT ONCE WRITES THE SAME BYTES OVER THESE,
            // SO A BUNDLE ALREADY IN USE NEVER SHRINKS, AND A WRITE CUT BY A KILL IS REPAIRED BY THE NEXT START
            try (final FileChannel channel = FileChannel.open(bundle, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 final OutputStream output = Channels.newOutputStream(channel)) {
                output.write(bytes);
                channel.truncate(bytes.length);
            }
        }

        // ONLY A COMPLETE BUNDLE BECOMES AVAILABLE TO INPUTS
        final String file = bundle.toString();
        final var nested = new AVDictionary(null);
        final var serialized = new BytePointer((Pointer) null);
        try {
            // NATIVE ESCAPING PRESERVES WINDOWS DRIVE LETTERS AND SPECIAL CHARACTERS IN THE CA PATH.
            if (av_dict_set(nested, "tls_verify", "1", 0) < 0 || av_dict_set(nested, "ca_file", file, 0) < 0
                    || av_dict_get_string(nested, serialized, (byte) '=', (byte) ':') < 0)
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_NESTED) + "Failed to configure nested HTTPS verification");
            patched = complete;
            certificates = new Certificates(file, serialized.getString(StandardCharsets.UTF_8));
        } finally {
            av_free(serialized);
            av_dict_free(nested);
        }
    }

    /** Requires certificate and peer-name verification for an input and its nested connections. */
    public static void configureTLS(final AVDictionary options) {
        if (options == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_NULL_OPTIONS) + "Failed to configure TLS due to null options");
        final Certificates current = certificates;
        if (current == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_NOT_READY) + "Failed to configure TLS, native HTTPS verification has not initialized");
        if (av_dict_set(options, "verify", null, 0) < 0 || av_dict_set(options, "cafile", null, 0) < 0
                || av_dict_set(options, "verifyhost", null, 0) < 0
                || av_dict_set(options, "tls_verify", "1", 0) < 0 || av_dict_set(options, "ca_file", current.file(), 0) < 0
                || av_dict_set(options, "protocol_opts", current.protocols(), 0) < 0)
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFTOOL_TLS_NATIVE) + "Failed to configure native HTTPS verification");
    }

    // NESTED TYPES
    /** Engine pixel layout and sample precision of an FFmpeg pixel format. */
    public record Pixels(PixelFormat format, int bits) {}

    // THE PEM BUNDLE PATH AND THE SERIALIZED NESTED OPTIONS EVERY INPUT RECEIVES
    private record Certificates(String file, String protocols) {}
}
