package org.watermedia.api.codecs;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Loader;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.encoders.FFEncoder;
import org.watermedia.api.codecs.encoders.GifEncoder;
import org.watermedia.api.codecs.encoders.PngEncoder;
import org.watermedia.api.codecs.readers.GifReader;
import org.watermedia.api.codecs.readers.JpegReader;
import org.watermedia.api.codecs.readers.NetpbmReader;
import org.watermedia.api.codecs.readers.PngReader;
import org.watermedia.api.codecs.readers.WebPReader;
import org.watermedia.api.codecs.svg.SvgReader;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.LogCallback;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avfilter;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.natives.ffmpeg.global.swresample;
import org.watermedia.natives.ffmpeg.global.swscale;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.ThreadTool;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Codec entry point: the house-made image and animation codecs, and the FFmpeg natives that process audio and video.
 *
 * <p>{@link #reader(ByteBuffer)} scans the buffer's leading bytes against the supported
 * format headers, identifies the format, advances the buffer position past the matched header,
 * and returns the matching {@link ImageReader}. Readers parse only the format body.
 *
 * <p><b>Experimental:</b> {@link #decode}, {@link #reader}, {@link #sniff} and {@link #encoder}, plus the readers,
 * encoders and filters they hand out, may change or break in any update, so mods should not use them yet. The status
 * queries {@link #ffmpegLoaded()}, {@link #ffmpegError()} and {@link #vulkanDecode()} are safe to call.
 */
public final class CodecsAPI extends WaterMedia.Module {
    private static final Marker IT = MarkerManager.getMarker(CodecsAPI.class.getSimpleName());

    // METADATA KEYS: VALUES ARE JDK TYPES ONLY, SO EVERY HOST CAN READ THEM
    /** ICC colour profile, decompressed, as {@code byte[]}; published by PNG, JPEG and WebP. */
    public static final String METAKEY_ICC_PROFILE = "icc_profile";
    /** EXIF payload as {@code byte[]} starting at its TIFF header; published by PNG, JPEG and WebP. */
    public static final String METAKEY_EXIF = "exif";
    /** XMP packet as {@code byte[]}; published by PNG, JPEG and WebP. */
    public static final String METAKEY_XMP = "xmp";
    /** EXIF orientation already applied to the delivered pixels, as {@code Integer}; published by JPEG and WebP. */
    public static final String METAKEY_ORIENTATION = "orientation";
    /** Loop count exactly as the container declares it, as {@code Integer}; {@link LegacyImageData#repeat()} carries the normalized plays. */
    public static final String METAKEY_LOOP_COUNT = "loop_count";

    /** PNG tEXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_TEXT = "png.text";
    /** PNG zTXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_COMPRESSED_TEXT = "png.compressed_text";
    /** PNG iTXt entries as {@code Map<String, List<String>>}, keyword to values. */
    public static final String PNG_METAKEY_INTERNATIONAL_TEXT = "png.international_text";
    /** PNG gAMA as {@code Double}, the encoding gamma. */
    public static final String PNG_METAKEY_GAMMA = "png.gamma";
    /** PNG cHRM as {@code double[8]}: white point, red, green and blue x/y pairs. */
    public static final String PNG_METAKEY_CHROMATICITIES = "png.chromaticities";
    /** PNG sRGB rendering intent as {@code Integer}. */
    public static final String PNG_METAKEY_SRGB = "png.srgb";
    /** PNG sBIT as {@code int[]}, one entry per channel. */
    public static final String PNG_METAKEY_SIGNIFICANT_BITS = "png.significant_bits";
    /** PNG cICP as {@code int[4]}: colour primaries, transfer function, matrix coefficients, full-range flag. */
    public static final String PNG_METAKEY_CICP = "png.cicp";
    /** PNG mDCV as {@code double[10]}: red, green, blue and white x/y pairs, then maximum and minimum luminance. */
    public static final String PNG_METAKEY_MASTERING_DISPLAY_COLOR_VOLUME = "png.mastering_display_color_volume";
    /** PNG cLLI as {@code double[2]} in cd/m²: maximum content light level and maximum frame-average light level. */
    public static final String PNG_METAKEY_CONTENT_LIGHT_LEVEL = "png.content_light_level";
    /** PNG pHYs as {@code long[3]}: pixels per unit on x and y, then the unit specifier. */
    public static final String PNG_METAKEY_PHYSICAL_PIXEL_DIMENSIONS = "png.physical_pixel_dimensions";
    /** PNG hIST as {@code int[]}, one frequency per palette entry. */
    public static final String PNG_METAKEY_HISTOGRAM = "png.histogram";
    /** PNG sPLT entries as {@code Map<String, int[]>}, palette name to its entries flattened as R, G, B, A, frequency. */
    public static final String PNG_METAKEY_SUGGESTED_PALETTES = "png.suggested_palettes";
    /** PNG tIME as {@code LocalDateTime}. */
    public static final String PNG_METAKEY_LAST_MODIFIED_TIME = "png.last_modified_time";
    /** Unknown PNG ancillary chunks as {@code Map<String, List<byte[]>>}, chunk type to raw payloads. */
    public static final String PNG_METAKEY_ANCILLARY_CHUNK = "png.ancillary_chunk";

    /** GIF application extensions as {@code Map<String, List<byte[]>>}, identifier plus authentication code to payloads. */
    public static final String GIF_METAKEY_APPLICATION_EXTENSION = "gif.application_extension";

    // FORMAT SIGNATURES: THE FIRST GROUP DISPATCHES reader, EVERY GROUP FEEDS sniff
    private static final byte[] PNG_HEADER = { (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A };
    private static final byte[] JPEG_HEADER = { (byte) 0xFF, (byte) 0xD8 };
    private static final byte[] GIF87_HEADER = { 'G', 'I', 'F', '8', '7', 'a' };
    private static final byte[] GIF89_HEADER = { 'G', 'I', 'F', '8', '9', 'a' };
    private static final byte[] RIFF_HEADER = { 'R', 'I', 'F', 'F' };
    private static final byte[] WEBP_HEADER = { 'W', 'E', 'B', 'P' };

    // ADDITIONAL IMAGE SIGNATURES (USED ONLY BY sniff)
    private static final byte[] BMP_HEADER = { 'B', 'M' };
    private static final byte[] TIFF_LE_HEADER = { 0x49, 0x49, 0x2A, 0x00 };
    private static final byte[] TIFF_BE_HEADER = { 0x4D, 0x4D, 0x00, 0x2A };
    private static final byte[] PSD_HEADER = { '8', 'B', 'P', 'S' };
    private static final byte[] ICO_HEADER = { 0x00, 0x00, 0x01, 0x00 };
    private static final byte[] CUR_HEADER = { 0x00, 0x00, 0x02, 0x00 };
    private static final byte[] JP2_HEADER = { 0x00, 0x00, 0x00, 0x0C, 0x6A, 0x50, 0x20, 0x20, 0x0D, 0x0A, (byte) 0x87, 0x0A };
    private static final byte[] J2K_HEADER = { (byte) 0xFF, 0x4F, (byte) 0xFF, 0x51 };
    private static final byte[] JXL_CODESTREAM_HEADER = { (byte) 0xFF, 0x0A };
    private static final byte[] JXL_CONTAINER_HEADER = { 0x00, 0x00, 0x00, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, (byte) 0x87, 0x0A };
    private static final byte[] DDS_HEADER = { 'D', 'D', 'S', ' ' };
    private static final byte[] ICNS_HEADER = { 'i', 'c', 'n', 's' };
    private static final byte[] QOI_HEADER = { 'q', 'o', 'i', 'f' };
    private static final byte[] FLIF_HEADER = { 'F', 'L', 'I', 'F' };
    private static final byte[] EXR_HEADER = { 0x76, 0x2F, 0x31, 0x01 };
    private static final byte[] XCF_HEADER = { 'g', 'i', 'm', 'p', ' ', 'x', 'c', 'f', ' ' };
    private static final byte[] KTX_HEADER = { (byte) 0xAB, 'K', 'T', 'X', ' ' };

    // VIDEO CONTAINER / RAW-STREAM SIGNATURES
    private static final byte[] FTYP_HEADER = { 'f', 't', 'y', 'p' }; // ISO BMFF, AT OFFSET 4
    private static final byte[] EBML_HEADER = { 0x1A, 0x45, (byte) 0xDF, (byte) 0xA3 }; // MATROSKA / WEBM
    private static final byte[] FLV_HEADER = { 'F', 'L', 'V' };
    private static final byte[] ASF_HEADER = { 0x30, 0x26, (byte) 0xB2, 0x75, (byte) 0x8E, 0x66, (byte) 0xCF, 0x11 }; // WMV / WMA
    private static final byte[] MPEG_PS_HEADER = { 0x00, 0x00, 0x01, (byte) 0xBA }; // MPEG PROGRAM STREAM
    private static final byte[] MPEG_SEQ_HEADER = { 0x00, 0x00, 0x01, (byte) 0xB3 }; // MPEG VIDEO SEQUENCE
    private static final byte[] H264_NAL_HEADER = { 0x00, 0x00, 0x00, 0x01 }; // RAW H.264/H.265 ANNEX B
    private static final byte[] REALMEDIA_HEADER = { 0x2E, 'R', 'M', 'F' };
    private static final byte[] MXF_HEADER = { 0x06, 0x0E, 0x2B, 0x34 };

    // AUDIO SIGNATURES
    private static final byte[] ID3_HEADER = { 'I', 'D', '3' }; // MP3 WITH ID3v2 TAG
    private static final byte[] FLAC_HEADER = { 'f', 'L', 'a', 'C' };
    private static final byte[] MIDI_HEADER = { 'M', 'T', 'h', 'd' };
    private static final byte[] AU_HEADER = { 0x2E, 's', 'n', 'd' };
    private static final byte[] AMR_HEADER = { '#', '!', 'A', 'M', 'R' };
    private static final byte[] CAF_HEADER = { 'c', 'a', 'f', 'f' };
    private static final byte[] DSF_HEADER = { 'D', 'S', 'D', ' ' };
    private static final byte[] MPC_SV8_HEADER = { 'M', 'P', 'C', 'K' };
    private static final byte[] MPC_SV7_HEADER = { 'M', 'P', '+' };
    private static final byte[] WAVPACK_HEADER = { 'w', 'v', 'p', 'k' };
    private static final byte[] APE_HEADER = { 'M', 'A', 'C', ' ' };
    private static final byte[] TTA_HEADER = { 'T', 'T', 'A', '1' };
    private static final byte[] REALAUDIO_HEADER = { 0x2E, 'r', 'a', (byte) 0xFD };
    private static final byte[] AC3_HEADER = { 0x0B, 0x77 };
    private static final byte[] DTS_HEADER = { 0x7F, (byte) 0xFE, (byte) 0x80, 0x01 };

    // RIFF / FORM SUBTYPES (AT OFFSET 8)
    private static final byte[] RIFF_WAVE = { 'W', 'A', 'V', 'E' };
    private static final byte[] RIFF_AVI = { 'A', 'V', 'I', ' ' };
    private static final byte[] FORM_HEADER = { 'F', 'O', 'R', 'M' };
    private static final byte[] AIFF_HEADER = { 'A', 'I', 'F', 'F' };
    private static final byte[] AIFC_HEADER = { 'A', 'I', 'F', 'C' };

    // OGG IS A SHARED CONTAINER; THE CODEC ID IN ITS FIRST PAGE DECIDES THE TYPE
    private static final byte[] OGG_HEADER = { 'O', 'g', 'g', 'S' };

    // TEXT SUBTITLES
    private static final byte[] WEBVTT_HEADER = { 'W', 'E', 'B', 'V', 'T', 'T' };
    private static final byte[] ASS_HEADER = { '[', 'S', 'c', 'r', 'i', 'p', 't', ' ', 'I', 'n', 'f', 'o', ']' };

    // BYTES SCANNED FOR THE SVG ROOT ELEMENT (PROLOG/COMMENTS/DOCTYPE MAY PRECEDE <svg>)
    private static final int SVG_SNIFF_WINDOW_BYTES = 4_096;
    // BYTES READ FROM THE STREAM FOR SNIFFING; COVERS THE MPEG-TS 188-BYTE SYNC CHECK AND MATCHES
    // THE SVG SNIFF WINDOW SO sniff ACCEPTS THE SAME PROLOG-HEAVY SVGS AS reader
    private static final int PROBE_SIZE = SVG_SNIFF_WINDOW_BYTES;

    // FFMPEG LIBRARIES IN LOAD ORDER, WITH THE MAJOR AND MINOR THE BINDINGS WERE COMPILED AGAINST (INLINED BY JAVAC, NOTHING LOADS HERE)
    private static final String[] FFMPEG_LIBRARIES = { "avutil", "swresample", "avcodec", "avformat", "swscale", "avfilter" };
    private static final int[] FFMPEG_VERSIONS = {
            avutil.LIBAVUTIL_VERSION_MAJOR << 16 | avutil.LIBAVUTIL_VERSION_MINOR << 8,
            swresample.LIBSWRESAMPLE_VERSION_MAJOR << 16 | swresample.LIBSWRESAMPLE_VERSION_MINOR << 8,
            avcodec.LIBAVCODEC_VERSION_MAJOR << 16 | avcodec.LIBAVCODEC_VERSION_MINOR << 8,
            avformat.LIBAVFORMAT_VERSION_MAJOR << 16 | avformat.LIBAVFORMAT_VERSION_MINOR << 8,
            swscale.LIBSWSCALE_VERSION_MAJOR << 16 | swscale.LIBSWSCALE_VERSION_MINOR << 8,
            avfilter.LIBAVFILTER_VERSION_MAJOR << 16 | avfilter.LIBAVFILTER_VERSION_MINOR << 8
    };

    // NATIVE STATE IS PUBLISHED ONCE, WHEN THE MODULE LOADS
    private static final AtomicBoolean LOADED = new AtomicBoolean(); // FLIPS ON THE FIRST CONSTRUCTION, WHEN WATERMEDIA STARTS
    private static volatile boolean ffmpegLoaded;
    private static volatile Throwable ffmpegFailure;
    private static volatile boolean vulkanHwDecode; // THE BUILD DECODES WITH VULKAN VIDEO AND ITS BINDINGS LINK (PROBED AT BOOT)

    /** Creates the codecs module; {@link WaterMedia#start} calls it once per process and a second call throws. */
    public CodecsAPI() {
        if (!LOADED.compareAndSet(false, true)) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_LOADED) + "Failed to load CodecsAPI, it is already loaded");
    }

    // PUBLIC API: READERS, ENCODERS AND SNIFFING
    /**
     * Opens an {@link ImageReader} for the given source. The buffer is left positioned after the
     * consumed format header. The reader returns frames in its own {@link PixelFormat}: BGRA for
     * every format except a grayscale JPEG, which returns GRAY. Use
     * {@link #reader(ByteBuffer, PixelFormat)} to request a specific output layout.
     *
     * @throws UnsupportedFormatException if the leading bytes don't match any supported format
     * @throws IOException                on malformed bitstream
     * @throws IllegalArgumentException   when {@code source} is null
     */
    public static ImageReader reader(final ByteBuffer source) throws IOException {
        return reader(source, null);
    }

    /**
     * Opens an {@link ImageReader} for the given source that delivers frames in the specified
     * {@link PixelFormat}: {@link PixelFormat#BGRA}, {@link PixelFormat#RGBA} or
     * {@link PixelFormat#GRAY}, converted by the reader when it is not its own layout. When
     * {@code requestedFormat} is {@code null} the reader delivers its own layout without converting.
     * The source buffer is shared with the reader, not copied, so its contents must not change until
     * the reader is closed; when the reader refuses the body the buffer position is left where it was.
     *
     * @throws UnsupportedFormatException if the leading bytes don't match any supported format
     * @throws IOException                on malformed bitstream
     * @throws IllegalArgumentException   when {@code source} is null or the matched reader is asked for another layout
     */
    public static ImageReader reader(final ByteBuffer source, final PixelFormat requestedFormat) throws IOException {
        if (source == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_READER_NULL_SOURCE) + "Failed to open the image reader due to null source");
        final int start = source.position();
        try {
            if (DataTool.startsWith(source, start, PNG_HEADER)) {
                source.position(start + PNG_HEADER.length);
                return new PngReader(source, requestedFormat);
            }
            if (DataTool.startsWith(source, start, JPEG_HEADER)) {
                source.position(start + JPEG_HEADER.length);
                return new JpegReader(source, requestedFormat);
            }
            if (DataTool.startsWith(source, start, GIF87_HEADER) || DataTool.startsWith(source, start, GIF89_HEADER)) {
                source.position(start + GIF89_HEADER.length);
                return new GifReader(source, requestedFormat);
            }
            if (DataTool.startsWith(source, start, RIFF_HEADER) && DataTool.startsWith(source, start + 8, WEBP_HEADER)) {
                // THE RIFF SIZE BOUNDS THE FILE: BYTES BEYOND IT (TRAILING JUNK, A CONCATENATED FILE) ARE NOT CHUNKS
                final long riffBytes = 8L + Integer.toUnsignedLong(Integer.reverseBytes(source.getInt(start + 4)));
                final ByteBuffer webp = source.duplicate();
                webp.limit((int) Math.min(source.limit(), start + riffBytes)).position(Math.min(webp.limit(), start + 12));
                source.position(start + 12);
                return new WebPReader(webp, requestedFormat);
            }
            if (source.limit() - start >= 2 && source.get(start) == 'P') {
                final int version = source.get(start + 1) & 0xFF;
                if (version >= '1' && version <= '7') {
                    source.position(start + 2);
                    return new NetpbmReader(source, version - '0', requestedFormat);
                }
            }
            if (looksLikeSvg(probeText(source, start))) {
                // SVG HAS NO FIXED HEADER: THE WHOLE DOCUMENT IS THE BODY, SO LEAVE THE POSITION AT start
                source.position(start);
                return new SvgReader(source, requestedFormat);
            }
        } catch (final IOException | RuntimeException refused) { // A READER THAT REFUSES ITS BODY LEAVES THE BUFFER UNTOUCHED
            source.position(start);
            throw refused;
        }

        source.position(start);
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_CODECS_READER_FORMAT) + "Failed to open the image reader due to unsupported image format at buffer position " + start);
    }

    /**
     * Decodes every frame of an encoded image in the reader's own layout: BGRA for every format
     * except a grayscale JPEG, which stays one luma byte per pixel; {@link LegacyImageData#format()}
     * tells which. Use {@link #decode(byte[], PixelFormat)} when a uniform layout matters.
     *
     * @param data the whole encoded file
     * @return the decoded frames, their layout, delays and repeat count
     * @throws IOException on unsupported format or malformed bitstream
     * @see #reader(ByteBuffer)
     */
    public static LegacyImageData decode(final byte[] data) throws IOException {
        return decode(data, null);
    }

    /**
     * Decodes every frame of an encoded image into the requested pixel layout, closing the
     * underlying reader before returning.
     *
     * @param data            the whole encoded file
     * @param requestedFormat {@link PixelFormat#BGRA}, {@link PixelFormat#RGBA} or {@link PixelFormat#GRAY}, or {@code null} for the reader's own layout
     * @return the decoded frames, their layout, delays and repeat count
     * @throws IOException on unsupported format or malformed bitstream
     * @throws IllegalArgumentException when {@code data} is null or the matched reader is asked for another layout
     * @see #reader(ByteBuffer, PixelFormat)
     */
    public static LegacyImageData decode(final byte[] data, final PixelFormat requestedFormat) throws IOException {
        if (data == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_DECODE_NULL_DATA) + "Failed to decode the image due to null data");
        return decode(ByteBuffer.wrap(data), requestedFormat);
    }

    /** Decodes every frame of an encoded image held in a buffer; see {@link #decode(byte[])}. */
    public static LegacyImageData decode(final ByteBuffer source) throws IOException {
        return decode(source, null);
    }

    /** Decodes every frame of an encoded image held in a buffer into the requested layout; see {@link #decode(byte[], PixelFormat)}. */
    public static LegacyImageData decode(final ByteBuffer source, final PixelFormat requestedFormat) throws IOException {
        try (final ImageReader reader = reader(source, requestedFormat)) {
            return reader.readAll();
        }
    }

    /** Decodes every frame of an encoded image read from a stream, which stays open; see {@link #decode(byte[])}. */
    public static LegacyImageData decode(final InputStream in) throws IOException {
        return decode(in, null);
    }

    /**
     * Decodes every frame of an encoded image read from a stream into the requested layout. The
     * stream is read to its end, at most {@link ImageReader#MAX_DECODED_BYTES} encoded bytes, and
     * stays open; see {@link #decode(byte[], PixelFormat)}.
     */
    public static LegacyImageData decode(final InputStream in, final PixelFormat requestedFormat) throws IOException {
        if (in == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_DECODE_NULL_STREAM) + "Failed to decode the image due to null stream");
        return decode(ByteBuffer.wrap(IOTool.readLimited(in, ImageReader.MAX_DECODED_BYTES, -1L, 0L)), requestedFormat);
    }

    /**
     * Opens an {@link LegacyEncoder} that writes {@code container} into {@code file}, replacing it; FFmpeg containers
     * encode into {@code <file>.part} and rename it over the target once finished.
     *
     * @param container the format to write
     * @param file      the target file
     * @param video     the video track, or null for an audio-only encode
     * @param audio     the audio track, or null for none
     * @throws IllegalArgumentException when a track does not fit the container or its codec refuses the track
     * @throws IOException              when FFmpeg or the codec is unavailable, or the file cannot be written
     */
    public static LegacyEncoder encoder(final Container container, final Path file, final LegacyEncoder.Video video, final LegacyEncoder.Audio audio) throws IOException {
        if (file == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_ENCODER_NULL_FILE) + "Failed to open the encoder due to null target file");
        LegacyEncoder.check(container, video, audio);
        return switch (container) {
            case PNG -> new PngEncoder(new LazyFile(file), video);
            case GIF -> new GifEncoder(new LazyFile(file), video);
            default -> new FFEncoder(container, file, null, video, audio);
        };
    }

    /**
     * Opens an {@link LegacyEncoder} that writes {@code container} into {@code out}; once open, the encoder owns the
     * stream and closes it, while a refused open leaves it with the caller. Audio and video containers encode into
     * a private temporary file, since MP4 and Matroska patch their header once the last frame is in, and copy it
     * to {@code out} on {@link LegacyEncoder#close()}.
     *
     * @param container the format to write
     * @param out       the target stream
     * @param video     the video track, or null for an audio-only encode
     * @param audio     the audio track, or null for none
     * @throws IllegalArgumentException when a track does not fit the container or its codec refuses the track
     * @throws IOException              when FFmpeg or the codec is unavailable, or setup fails
     */
    public static LegacyEncoder encoder(final Container container, final OutputStream out, final LegacyEncoder.Video video, final LegacyEncoder.Audio audio) throws IOException {
        if (out == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_ENCODER_NULL_OUT) + "Failed to open the encoder due to null output stream");
        LegacyEncoder.check(container, video, audio);
        return switch (container) {
            case PNG -> new PngEncoder(out, video);
            case GIF -> new GifEncoder(out, video);
            default -> new FFEncoder(container, null, out, video, audio);
        };
    }

    /**
     * Sniffs the {@link MediaType} of a stream by matching its leading bytes against the known
     * container, codec and raw-format signatures across images, video and audio. This is the
     * authoritative classifier when a server reports an ambiguous MIME type (such as
     * {@code application/octet-stream}), where the content type and the URL extension are
     * unreliable.
     *
     * <p>Reads up to {@value #PROBE_SIZE} bytes and never closes {@code in}; the caller keeps
     * ownership of the stream. The probed bytes are consumed, so a caller that also needs the body
     * must buffer or re-open the stream.
     *
     * @param in the stream to inspect; its leading bytes are consumed
     * @return the detected type, or {@link MediaType#UNKNOWN} when nothing matches
     * @throws IOException if reading the stream fails
     * @throws IllegalArgumentException when {@code in} is null
     */
    public static MediaType sniff(final InputStream in) throws IOException {
        if (in == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_SNIFF_NULL_STREAM) + "Failed to sniff the media type due to null stream");
        return sniff(ByteBuffer.wrap(in.readNBytes(PROBE_SIZE)));
    }

    /**
     * Sniffs the {@link MediaType} of buffered bytes by matching their leading bytes the same way
     * {@link #sniff(InputStream)} does; the buffer position is left untouched.
     *
     * @param source the bytes to inspect, from their position
     * @return the detected type, or {@link MediaType#UNKNOWN} when nothing matches
     * @throws IllegalArgumentException when {@code source} is null
     */
    public static MediaType sniff(final ByteBuffer source) {
        if (source == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_CODECS_SNIFF_NULL_SOURCE) + "Failed to sniff the media type due to null source");
        final byte[] h = new byte[Math.min(source.remaining(), PROBE_SIZE)];
        source.get(source.position(), h);
        if (h.length < 2) return MediaType.UNKNOWN;
        final ByteBuffer b = ByteBuffer.wrap(h);

        // RIFF FAMILY: THE FORM TYPE AT OFFSET 8 DECIDES (WAVE=AUDIO, AVI=VIDEO, WEBP=IMAGE)
        if (DataTool.startsWith(b, 0, RIFF_HEADER)) {
            if (DataTool.startsWith(b, 8, WEBP_HEADER)) return MediaType.IMAGE;
            if (DataTool.startsWith(b, 8, RIFF_AVI)) return MediaType.VIDEO;
            if (DataTool.startsWith(b, 8, RIFF_WAVE)) return MediaType.AUDIO;
            return MediaType.UNKNOWN;
        }

        // ISO BASE MEDIA (MP4/MOV/HEIF/AVIF/3GP/M4A...): THE BRAND AT OFFSET 8 DECIDES
        if (DataTool.startsWith(b, 4, FTYP_HEADER)) return ofFtyp(12 > h.length ? "" : new String(h, 8, 4, StandardCharsets.US_ASCII));

        // AIFF / AIFF-C
        if (DataTool.startsWith(b, 0, FORM_HEADER) && (DataTool.startsWith(b, 8, AIFF_HEADER) || DataTool.startsWith(b, 8, AIFC_HEADER)))
            return MediaType.AUDIO;

        // IMAGES: EXACT MAGIC
        if (DataTool.startsWith(b, 0, PNG_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, JPEG_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, GIF87_HEADER) || DataTool.startsWith(b, 0, GIF89_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, BMP_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, TIFF_LE_HEADER) || DataTool.startsWith(b, 0, TIFF_BE_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, PSD_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, JP2_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, J2K_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, JXL_CONTAINER_HEADER) || DataTool.startsWith(b, 0, JXL_CODESTREAM_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, ICO_HEADER) || DataTool.startsWith(b, 0, CUR_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, DDS_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, ICNS_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, QOI_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, FLIF_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, EXR_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, XCF_HEADER)) return MediaType.IMAGE;
        if (DataTool.startsWith(b, 0, KTX_HEADER)) return MediaType.IMAGE;
        if (h[0] == 'P' && h[1] >= '1' && h[1] <= '7') return MediaType.IMAGE; // NETPBM (PBM/PGM/PPM/PAM)
        if (h[0] == '#' && h[1] == '?') return MediaType.IMAGE; // RADIANCE HDR ("#?RADIANCE" / "#?RGBE")
        if (looksLikeSvg(probeText(b, 0))) return MediaType.IMAGE; // SVG (XML, ROOT <svg>)

        // VIDEO: CONTAINERS AND RAW STREAMS
        if (DataTool.startsWith(b, 0, EBML_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, FLV_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, ASF_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, MPEG_PS_HEADER) || DataTool.startsWith(b, 0, MPEG_SEQ_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, H264_NAL_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, REALMEDIA_HEADER)) return MediaType.VIDEO;
        if (DataTool.startsWith(b, 0, MXF_HEADER)) return MediaType.VIDEO;
        // MPEG-TS: THE 0x47 SYNC BYTE REPEATS EVERY 188 BYTES
        if (h.length > 188 && (h[0] & 0xFF) == 0x47 && (h[188] & 0xFF) == 0x47) return MediaType.VIDEO;

        // AUDIO: CONTAINERS AND CODECS
        if (DataTool.startsWith(b, 0, ID3_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, FLAC_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, MIDI_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, AU_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, AMR_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, CAF_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, DSF_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, MPC_SV8_HEADER) || DataTool.startsWith(b, 0, MPC_SV7_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, WAVPACK_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, APE_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, TTA_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, REALAUDIO_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, AC3_HEADER)) return MediaType.AUDIO;
        if (DataTool.startsWith(b, 0, DTS_HEADER)) return MediaType.AUDIO;

        // OGG: SCAN THE FIRST PAGE FOR THE CODEC ID; VIDEO CODECS WIN, ELSE AUDIO
        if (DataTool.startsWith(b, 0, OGG_HEADER)) {
            final String head = new String(h, 0, Math.min(h.length, 64), StandardCharsets.ISO_8859_1);
            if (head.contains("theora") || head.contains("OVP80") || head.contains("daala")) return MediaType.VIDEO;
            return MediaType.AUDIO; // VORBIS / OPUS / SPEEX / FLAC / DEFAULT
        }

        // MP3 / AAC-ADTS FRAME SYNC (11 BITS SET). CHECKED LATE SO THE FF-PREFIXED IMAGE
        // FORMATS (JPEG, JPEG2000, JPEG-XL) ARE MATCHED FIRST.
        if ((h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) return MediaType.AUDIO;

        // TEXT SUBTITLES: TOLERATE A LEADING UTF-8 BOM
        final int t = (h.length >= 3 && (h[0] & 0xFF) == 0xEF && (h[1] & 0xFF) == 0xBB && (h[2] & 0xFF) == 0xBF) ? 3 : 0;
        if (DataTool.startsWith(b, t, WEBVTT_HEADER) || DataTool.startsWith(b, t, ASS_HEADER)) return MediaType.SUBTITLES;

        return MediaType.UNKNOWN;
    }

    // PUBLIC API: REGISTRY
    /**
     * Registers a codec by its classes, from any thread and even before WaterMedia starts; one of them may be null. FFmpeg's own
     * implementation of a name goes first in the formats it opens.
     *
     * @param name    codec name, ignoring case
     * @param kind    {@code IMAGE}, {@code VIDEO} or {@code AUDIO}
     * @param decoder public class with a public {@code (MediaInfo.Track)} constructor, or null
     * @param encoder public class with a public {@code (MediaInfo.Track, Encoding)} constructor, or null
     * @throws IllegalArgumentException when the name is taken or a class lacks its constructor
     */
    public static void register(final String name, final MediaType kind, final Class<? extends Decoder> decoder, final Class<? extends Encoder> encoder) {
        Registry.register(name, kind, decoder, encoder);
    }

    /**
     * Registers a file format by its classes, from any thread and even before WaterMedia starts; one of them may be null.
     *
     * @param muldex  the format, with the codecs it carries
     * @param type    what {@link #sniff(ByteBuffer)} answers for it
     * @param magic   bytes its files start with, or empty to open it only when forced
     * @param demuxer public class with a public {@code (ByteBuffer)} constructor, or null
     * @param muxer   public class with a public {@code (OutputStream, Encoding)} constructor, or null
     * @throws IllegalArgumentException when the name is taken or a class lacks its constructor
     */
    public static void register(final Muldex muldex, final MediaType type, final byte[] magic, final Class<? extends Demuxer> demuxer, final Class<? extends Muxer> muxer) {
        Registry.register(muldex, type, magic, demuxer, muxer);
    }

    // PUBLIC API: FFMPEG
    /** Returns whether the FFmpeg natives initialized successfully at boot. */
    public static boolean ffmpegLoaded() {
        return ffmpegLoaded;
    }

    /** Returns whether the FFmpeg natives failed to initialize at boot. */
    public static boolean ffmpegError() {
        return ffmpegFailure != null;
    }

    /**
     * Returns whether this FFmpeg build decodes with Vulkan Video and its natives expose the
     * {@code hwcontext_vulkan} bindings (probed once at boot). When {@code true}, a player drawing
     * through a {@code VKEngine} decodes on the engine's own device, or on a twin of it whose images
     * the engine imports, as far as the {@code VKContext.deviceInfo()} of that device allows; every
     * other engine keeps decoding in software or through the host's accelerators.
     */
    public static boolean vulkanDecode() {
        return vulkanHwDecode;
    }

    // INTERNAL API
    // BOOTS THE FFMPEG NATIVES THAT DECODE AND ENCODE AUDIO AND VIDEO; ONLY CLIENTS RUN IT
    @Override
    protected void start(final String name, final Path tmp, final Path cwd, final boolean clientSide) {
        // THE BINARIES MODULE EXTRACTS NOTHING ON A DEDICATED SERVER, SO THERE IS NOTHING TO LOAD
        if (!clientSide) return;
        // THE NATIVES COME FROM THE BINARIES MODULE OR FROM A COMPLETE NATIVE SET IN codecs.ffmpeg.customPath
        final boolean binaries = CodecsAPI.class.getClassLoader().getResource("org/watermedia/binaries/WaterMediaBinaries.class") != null;
        final Path customPath = WaterMediaConfig.codecs.ffmpeg.customPath;
        if (!binaries && (customPath == null || customPath.toString().isBlank())) {
            LOGGER.warn(IT, "FFmpeg is unavailable: WaterMedia Binaries is not installed");
            return;
        }
        startFFmpeg(binaries ? WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID) : null); // LOGS ITS OWN FAILURE AND LEAVES ffmpegError() SET
    }

    // UTILITY
    // BOOTS THE FFMPEG NATIVES: POINTS JAVACPP AT THE CUSTOM FOLDER AND THE EXTRACTED BINARIES (NULL WITHOUT THEM), LOGS THE BUILD
    // BANNER AND PROBES HARDWARE ACCELERATION. DOES NOTHING WHEN DISABLED BY CONFIG
    private static void startFFmpeg(final Path installed) {
        LOGGER.info(IT, "Starting FFMPEG...");
        if (WaterMediaConfig.codecs.ffmpeg.disable) {
            LOGGER.warn(IT, "FFMPEG startup was cancelled, user settings disables it");
            return;
        }

        final Custom custom = customFolder(WaterMediaConfig.codecs.ffmpeg.customPath);
        try {
            if (installed == null && (custom == null || !custom.bindings()))
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_BINARIES) + "Failed to start FFMPEG due to unavailable verified binaries"
                        + ", install WaterMedia Binaries or put a complete native set in codecs.ffmpeg.customPath");
            // THE CUSTOM FOLDER GOES FIRST. A COMPLETE SET LOADS ALONE; BARE LIBRARIES LOAD BEFORE THE BUNDLED ONES AND THE BINDINGS OF THE
            // BINARIES LINK TO THE LIBRARY OF EACH NAME THAT IS ALREADY LOADED
            final String paths = custom == null ? installed.toString() : custom.bindings() ? custom.folder().toString() : custom.folder() + File.pathSeparator + installed;

            System.setProperty("org.bytedeco.javacpp.platform.preloadpath", paths);
            System.setProperty("org.bytedeco.javacpp.pathsFirst", "true");

            final String currentLibPath = System.getProperty("java.library.path");
            if (currentLibPath == null || currentLibPath.isEmpty()) System.setProperty("java.library.path", paths);
            else if (!currentLibPath.contains(paths)) System.setProperty("java.library.path", paths + File.pathSeparator + currentLibPath);

            LOGGER.info(IT, "Configured JavaCPP bindings with: {}", paths);

            // FABRIC LOADS EVERY MOD IN ONE CLASSLOADER, SO THE JAVACPP OF ANOTHER MOD CAN TAKE THE PLACE OF OURS. ONE OLDER THAN 1.5.11 FORGETS
            // THE NAME OF OUR JNI BINDINGS ON EVERY STRUCT AND ASKS FOR THE ONES OF THE FFMPEG IT CAME WITH
            if (!"jniwmavutil".equals(Loader.loadProperties(AVFrame.class, Loader.loadProperties(), true).getProperty("platform.library"))) {
                final CodeSource origin = Loader.class.getProtectionDomain().getCodeSource();
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_FOREIGN) + "Failed to start FFMPEG due to another module replacing JavaCPP with an older one: "
                        + (origin == null || origin.getLocation() == null ? "unknown jar" : origin.getLocation()) + ", remove that module/mod");
            }

            // THE GPU DRIVERS OF LINUX ONLY LOAD IN THE LIBVA OF THE SYSTEM, WHICH KNOWS THEIR FOLDER AND VERSION. LIBAVUTIL LOADS FIRST TO LINK THAT
            // LIBVA AND ITS LIBDRM, AND JAVACPP TAKES THE THREE NAMES AS LOADED, SO THE BUNDLED COPIES ONLY SERVE A SYSTEM THAT LACKS ANY OF THEM
            if ("linux".equals(IOTool.os())) {
                final Path library = (custom == null ? installed : custom.folder()).toAbsolutePath().resolve("libavutil.so." + (FFMPEG_VERSIONS[0] >> 16));
                try {
                    System.load(library.toString());
                    for (final String name: new String[] { "va@.2", "drm@.2", "va-drm@.2" }) Loader.loadLibrary(CodecsAPI.class, new URL[] { library.toUri().toURL() }, name);
                } catch (final UnsatisfiedLinkError e) {
                    LOGGER.warn(IT, "Using the bundled libva and libdrm, VA-API decoding needs the ones of the system", e);
                }
            }

            // EACH CALL LOADS ITS LIBRARY AND ITS BINDINGS, IN THE ORDER OF FFMPEG_LIBRARIES
            final int[] loaded = { avutil.avutil_version(), swresample.swresample_version(), avcodec.avcodec_version(),
                    avformat.avformat_version(), swscale.swscale_version(), avfilter.avfilter_version() };
            LOGGER.info(IT, "=== FFMPEG Build Info ===");
            for (int i = 0; i < loaded.length; i++) LOGGER.info(IT, "• {}: {}", FFMPEG_LIBRARIES[i], FFTool.parseVersion(loaded[i]));

            // JAVACPP TAKES A LIBRARY THAT FAILS TO LOAD FROM THE NEXT FOLDER, WHICH WOULD MIX TWO BUILDS: ALL MUST SHARE ONE FOLDER.
            // THE LOADER KEYS ARE THE PRESET NAMES (avutil-61 ON WINDOWS, avutil@.61 ELSEWHERE), A BARE VALUE CAME FROM System.loadLibrary.
            // THE MAJOR LEAVES OUT THE FFMPEG THAT ANOTHER MOD LOADS THROUGH THE SAME JAVACPP
            final Path[] folders = new Path[FFMPEG_LIBRARIES.length];
            for (final Map.Entry<String, String> file: Loader.getLoadedLibraries().entrySet()) {
                for (int i = 0; i < FFMPEG_LIBRARIES.length; i++) {
                    final int major = FFMPEG_VERSIONS[i] >> 16;
                    if (!file.getKey().equals(FFMPEG_LIBRARIES[i] + "-" + major) && !file.getKey().equals(FFMPEG_LIBRARIES[i] + "@." + major)) continue;
                    final Path parent = Path.of(file.getValue()).getParent();
                    folders[i] = parent == null ? null : parent.toAbsolutePath().normalize();
                }
            }
            final Path folder = folders[0];
            final StringBuilder origins = new StringBuilder();
            boolean mixed = false;
            for (int i = 0; i < folders.length; i++) {
                mixed |= !Objects.equals(folders[i], folder);
                origins.append(i == 0 ? "" : ", ").append(FFMPEG_LIBRARIES[i]).append(' ').append(folders[i]);
            }
            if (mixed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_MIXED) + "Failed to start FFMPEG due to libraries from different folders: "
                    + origins + ", every library of codecs.ffmpeg.customPath must load with its own dependencies");

            // THE NATIVES CAN BE OLDER THAN THE HEADERS OF THE BINDINGS: A CUSTOM BUILD OR THE BINARIES OF ANOTHER VERSION. ONLY THE SAME MAJOR
            // WITH AN EQUAL OR NEWER MINOR KEEPS EVERY SYMBOL AND FIELD THEY USE
            for (int i = 0; i < loaded.length; i++) {
                if (loaded[i] >> 16 == FFMPEG_VERSIONS[i] >> 16 && loaded[i] >= FFMPEG_VERSIONS[i]) continue;
                final String versions = FFMPEG_LIBRARIES[i] + " " + FFTool.parseVersion(loaded[i]) + ", it needs " + (FFMPEG_VERSIONS[i] >> 16) + "." + (FFMPEG_VERSIONS[i] >> 8 & 0xFF)
                        + " or a newer " + (FFMPEG_VERSIONS[i] >> 16) + ".x";
                if (custom != null && custom.folder().equals(folder))
                    throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_CUSTOM) + "Failed to start FFMPEG due to an incompatible build in " + custom.folder() + ": " + versions);
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_OUTDATED) + "Failed to start FFMPEG due to an outdated WaterMedia Binaries: " + versions);
            }
            // ONLY THE BUNDLED BUILD IS KNOWN TO EXPORT ITS VULKAN DECODER POOLS (VKEngine.importPicture)
            FFTool.bundled(installed != null && installed.toAbsolutePath().normalize().equals(folder));

            // FFMPEG'S OWN LINES GO TO THE WATERMEDIA LOGGER UNDER THE FFmpeg MARKER INSTEAD OF THE PROCESS STDERR
            NativeLog.install();

            try {
                final BytePointer config = avformat.avformat_configuration();
                LOGGER.info(IT, "Configuration: {}", FFTool.string(config, "unavailable"));
            } catch (final Exception e) {
                LOGGER.warn(IT, "Configuration: unavailable", e);
            }

            LOGGER.info(IT, "Hardware Acceleration:");
            int hwType = avutil.AV_HWDEVICE_TYPE_NONE;
            int hwCount = 0;
            boolean vulkanInBuild = false;
            do {
                hwType = avutil.av_hwdevice_iterate_types(hwType);
                if (hwType == avutil.AV_HWDEVICE_TYPE_NONE) break;

                final BytePointer hwName = avutil.av_hwdevice_get_type_name(hwType);
                final String hwNameStr = FFTool.string(hwName, null);
                if (hwNameStr != null) {
                    LOGGER.info(IT, "• {}", hwNameStr);
                    if ("vulkan".equals(hwNameStr)) vulkanInBuild = true;
                    hwCount++;
                }
                IOTool.closeQuietly(hwName);
            } while (true);

            if (hwCount == 0) LOGGER.info(IT, "  (none available)");

            // THE hwcontext_vulkan BINDINGS MUST LINK: A jniavutil BUILT WITHOUT THEM (SEE binaries/tools/NATIVE_REBUILD.md) HAS NO
            // av_vk_frame_alloc SYMBOL, SO PLAYERS KEEP DECODING OFF THE ENGINE'S DEVICE
            final boolean vulkanDecode = vulkanInBuild && FFTool.vulkanBindings();
            vulkanHwDecode = vulkanDecode;
            LOGGER.info(IT, "Vulkan decoding: {}", vulkanDecode ? "available to Vulkan engines whose device supports video decoding" : "unavailable in these natives");

            FFTool.startTLS();
            if (!FFTool.patched()) LOGGER.warn(IT, "FFMPEG lacks the WaterMedia network patches: HLS and DASH segments check HTTPS against the certificates of the build, and sources sending cookies or login headers are refused");
            final BytePointer license = avformat.avformat_license();
            // av_version_info IS THE FFMPEG RELEASE; THE BUILD INFO ABOVE LISTS THE OWN VERSION OF EACH LIBRARY
            LOGGER.info(IT, "FFMPEG started, running version {} under {} from {}", FFTool.string(avutil.av_version_info(), "unknown"), FFTool.string(license, "unknown"),
                    FFTool.bundled() ? "WaterMedia Binaries" : folder);
            IOTool.closeQuietly(license);
            ffmpegLoaded = true;
        } catch (final Exception | LinkageError t) {
            // A CUSTOM LIBRARY THAT FAILS TO LINK LACKS A DEPENDENCY OR A SYMBOL THE BUNDLED BINDINGS IMPORT (THE VULKAN ONES OF AVUTIL ON WINDOWS)
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_CODECS_FFMPEG_LOG) + "Failed to load FFMPEG{}", custom != null && t instanceof LinkageError
                    ? " from " + custom.folder() + ", its natives need every library they depend on" + (custom.bindings() ? "" : " and, on Windows, Vulkan support") : "", t);
            vulkanHwDecode = false;
            ffmpegFailure = t;
        }
    }

    // THE CUSTOM FFMPEG FOLDER, OR NULL WHEN UNSET OR UNUSABLE: EVERY LIBRARY OF FFMPEG_LIBRARIES UNDER THE COMPILED MAJOR, WITH EVERY JNI
    // BINDING (A COMPLETE SET) OR NONE. JAVACPP WOULD TAKE A MISSING LIBRARY OR BINDING FROM THE BINARIES AND MIX TWO BUILDS
    private static Custom customFolder(final Path path) {
        if (path == null || path.toString().isBlank()) return null;
        final String os = IOTool.os();
        final Path folder = path.toAbsolutePath().normalize();
        // THE FILE NAMES OF THE PRESETS: A LIBRARY NAMED BY ITS MAJOR (avutil-61.dll) AND ITS JNI BINDING (jniwmavutil.dll)
        final String[] names = switch (String.valueOf(os)) {
            case "windows" -> new String[] { "%s-%d.dll", "jniwm%s.dll" };
            case "macos" -> new String[] { "lib%s.%d.dylib", "libjniwm%s.dylib" };
            default -> new String[] { "lib%s.so.%d", "libjniwm%s.so" };
        };
        int bindings = 0;
        for (int i = 0; i < FFMPEG_LIBRARIES.length; i++) {
            final String library = String.format(Locale.ROOT, names[0], FFMPEG_LIBRARIES[i], FFMPEG_VERSIONS[i] >> 16);
            if (!Files.isRegularFile(folder.resolve(library))) {
                LOGGER.warn(IT, "Ignoring codecs.ffmpeg.customPath {} due to missing {}, it needs every shared library of an FFmpeg {} build", folder, library, avutil.FFMPEG_VERSION.split("\\.")[0]);
                return null;
            }
            if (Files.isRegularFile(folder.resolve(String.format(Locale.ROOT, names[1], FFMPEG_LIBRARIES[i])))) bindings++;
        }
        if (bindings != 0 && bindings != FFMPEG_LIBRARIES.length) {
            LOGGER.warn(IT, "Ignoring codecs.ffmpeg.customPath {} due to partial JNI bindings ({} of {}), it needs all of them or none", folder, bindings, FFMPEG_LIBRARIES.length);
            return null;
        }
        // THE MACOS BINDINGS LOAD @loader_path/libavutil.61.dylib, THE COPY BESIDE THEM, SO BARE LIBRARIES ONLY WORK WITH BINDINGS OF THEIR OWN
        if (bindings == 0 && "macos".equals(os)) {
            LOGGER.warn(IT, "Ignoring codecs.ffmpeg.customPath {} on macOS without its own JNI bindings, the bundled ones only link the FFmpeg beside them", folder);
            return null;
        }
        return new Custom(folder, bindings != 0);
    }

    // CLASSIFIES AN ISO-BMFF MAJOR BRAND. STILL-IMAGE (HEIF/AVIF) AND AUDIO-ONLY BRANDS ARE
    // ENUMERATED; EVERY OTHER BRAND IS A MOVIE CONTAINER (isom, mp4x, qt, m4v, 3gp, dash, mj2...).
    private static MediaType ofFtyp(final String brand) {
        final String v = brand.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("avif") || v.startsWith("avis")
                || v.startsWith("heic") || v.startsWith("heix") || v.startsWith("heim") || v.startsWith("heis")
                || v.startsWith("hevc") || v.startsWith("hevx") || v.startsWith("hevm") || v.startsWith("hevs")
                || v.startsWith("mif1") || v.startsWith("msf1"))
            return MediaType.IMAGE;
        if (v.startsWith("m4a") || v.startsWith("m4b") || v.startsWith("m4p")
                || v.startsWith("f4a") || v.startsWith("f4b") || v.startsWith("aac"))
            return MediaType.AUDIO;
        return MediaType.VIDEO;
    }

    // EXTRACTS THE LEADING TEXT FOR SVG SNIFFING (NO BINARY MAGIC EXISTS): SKIPS A UTF BOM,
    // DROPS NUL BYTES SO UTF-16 MARKUP STILL READS AS ASCII, AND CAPS THE SCANNED WINDOW
    private static String probeText(final ByteBuffer src, final int start) {
        final int limit = src.limit();
        int p = start;
        if (limit - p >= 3 && (src.get(p) & 0xFF) == 0xEF && (src.get(p + 1) & 0xFF) == 0xBB && (src.get(p + 2) & 0xFF) == 0xBF) p += 3;
        else if (limit - p >= 2 && (((src.get(p) & 0xFF) == 0xFF && (src.get(p + 1) & 0xFF) == 0xFE) || ((src.get(p) & 0xFF) == 0xFE && (src.get(p + 1) & 0xFF) == 0xFF))) p += 2;
        final int end = Math.min(limit, p + SVG_SNIFF_WINDOW_BYTES);
        final StringBuilder sb = new StringBuilder(Math.max(16, end - p));
        for (int i = p; i < end; i++) {
            final int b = src.get(i) & 0xFF;
            if (b != 0) sb.append((char) b);
        }
        return sb.toString();
    }

    // WALKS THE XML PROLOG (DECLARATION, COMMENTS, DOCTYPE) AND CHECKS THAT THE FIRST ELEMENT IS <svg>
    private static boolean looksLikeSvg(final String s) {
        int i = 0;
        final int n = s.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= n || s.charAt(i) != '<') return false;
            if (s.startsWith("<?", i)) { final int e = s.indexOf("?>", i); if (e < 0) return false; i = e + 2; continue; }
            if (s.startsWith("<!--", i)) { final int e = s.indexOf("-->", i); if (e < 0) return false; i = e + 3; continue; }
            if (s.startsWith("<!", i)) {
                // DOCTYPE OR MARKUP DECLARATION: AN INTERNAL DTD SUBSET [ ... ] MAY CONTAIN '>' (e.g. <!ENTITY ...>)
                // BEFORE THE REAL END, SO SKIP PAST THE MATCHING ']' FIRST WHEN A SUBSET IS PRESENT
                final int gt = s.indexOf('>', i);
                if (gt < 0) return false;
                final int bracket = s.indexOf('[', i);
                if (bracket >= 0 && bracket < gt) {
                    final int endBracket = s.indexOf(']', bracket);
                    final int close = endBracket < 0 ? -1 : s.indexOf('>', endBracket);
                    if (close < 0) return false;
                    i = close + 1;
                } else {
                    i = gt + 1;
                }
                continue;
            }
            int k = i + 1;
            while (k < n && !Character.isWhitespace(s.charAt(k)) && s.charAt(k) != '>' && s.charAt(k) != '/') k++;
            String name = s.substring(i + 1, k);
            final int colon = name.indexOf(':');
            if (colon >= 0) name = name.substring(colon + 1);
            return name.equalsIgnoreCase("svg");
        }
        return false;
    }

    // NESTED TYPES
    // A USABLE codecs.ffmpeg.customPath: ITS FOLDER AND WHETHER IT BRINGS ITS OWN JNI BINDINGS (A COMPLETE SET THAT LOADS ALONE)
    private record Custom(Path folder, boolean bindings) {}

    // OPENS THE FILE ON THE FIRST WRITE, SO AN ENCODER THAT REFUSES ITS TRACKS OR GETS NO FRAMES LEAVES IT UNTOUCHED
    private static final class LazyFile extends OutputStream {
        private final Path file;
        private OutputStream out;

        private LazyFile(final Path file) { this.file = file; }

        @Override public void write(final int b) throws IOException { this.open().write(b); }
        @Override public void write(final byte[] b, final int off, final int len) throws IOException { this.open().write(b, off, len); }
        @Override public void flush() throws IOException { if (this.out != null) this.out.flush(); }
        @Override public void close() throws IOException { if (this.out != null) this.out.close(); }

        private OutputStream open() throws IOException {
            if (this.out == null) this.out = new BufferedOutputStream(Files.newOutputStream(this.file));
            return this.out;
        }
    }

    private static final class NativeLog extends LogCallback {
        private static final Marker FFMPEG = MarkerManager.getMarker("FFmpeg");
        private static final int FRAGMENT_BYTES = 1_023; // THE MOST THE NATIVE TRAMPOLINE HANDS OVER, THE REST OF A LONGER LINE IS CUT
        private static final int CAPACITY = 4_096; // LINES WAITING FOR THE LOG THREAD; PAST IT A LINE IS DROPPED, NEVER WAITED FOR
        private static final BlockingQueue<Line> LINES = new ArrayBlockingQueue<>(CAPACITY);
        private static final AtomicLong DROPPED = new AtomicLong();
        private static NativeLog installed; // KEEPS THE NATIVE THUNK REACHABLE WHILE FFMPEG MAY CALL IT
        private static boolean droppedWarned;

        // FFMPEG BUILDS A LINE IN FRAGMENTS, EACH THREAD ITS OWN, AND IT GOES OUT ONCE ITS NEWLINE ARRIVES OR A FULL FRAGMENT LOST IT
        private final ThreadLocal<StringBuilder> pending = ThreadLocal.withInitial(StringBuilder::new);

        // INSTALLED ONCE, BY THE THREAD THAT STARTS FFMPEG
        private static void install() {
            if (installed != null) return;
            installed = new NativeLog();
            // setLogCallback INSTALLS THE TRAMPOLINE BEFORE IT STORES THE CALLBACK: SILENT MEANWHILE, A LINE IN BETWEEN WOULD CALL NULL
            final int level = avutil.av_log_get_level();
            avutil.av_log_set_level(avutil.AV_LOG_QUIET);
            avutil.setLogCallback(installed);
            avutil.av_log_set_level(level);
            ThreadTool.thread("FFmpeg-Log", NativeLog::drain);
            // A DECODER THREAD THAT LOGS WHILE THE JVM SHUTS DOWN WOULD ENTER A DYING VM: FROM THERE ON THE TRAMPOLINE CALLS NOTHING
            Runtime.getRuntime().addShutdownHook(new Thread(() -> avutil.av_log_set_level(avutil.AV_LOG_QUIET), "FFmpeg-Log-Quiet"));
        }

        @Override
        public void call(final int level, final BytePointer message) {
            // NOTHING MAY THROW BACK INTO THE NATIVE FFMPEG FRAMES THAT CALLED THIS
            try {
                final byte[] fragment = message.getStringBytes();
                final StringBuilder line = this.pending.get().append(new String(fragment, StandardCharsets.UTF_8));
                if (line.isEmpty() || line.charAt(line.length() - 1) != '\n' && fragment.length < FRAGMENT_BYTES) return;
                final String text = line.toString().strip();
                line.setLength(0);
                if (!text.isEmpty() && !LINES.offer(new Line(level & 0xFF, text))) DROPPED.incrementAndGet();
            } catch (final Throwable ignored) {}
        }

        // THE LOG THREAD: FFMPEG ERRORS AS ERROR, WARNINGS AS WARN AND EVERYTHING ELSE AS DEBUG, BECAUSE ITS INFO LINES NAME EVERY URL IT
        // OPENS (AN HLS PLAYLIST OPENS ONE PER SEGMENT, WITH THE VIEWER'S ADDRESS IN IT ON YOUTUBE)
        private static void drain() {
            try {
                while (true) {
                    final Line line = LINES.take();
                    final Level level = line.level() <= avutil.AV_LOG_ERROR ? Level.ERROR : line.level() <= avutil.AV_LOG_WARNING ? Level.WARN : Level.DEBUG;
                    LOGGER.log(level, FFMPEG, "{}", line.text());
                    final long dropped = DROPPED.getAndSet(0);
                    if (dropped > 0 && !droppedWarned) LOGGER.warn(FFMPEG, "Dropped {} FFmpeg log lines, they came faster than the log could take them", dropped);
                    droppedWarned |= dropped > 0;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private record Line(int level, String text) {}
    }
}
