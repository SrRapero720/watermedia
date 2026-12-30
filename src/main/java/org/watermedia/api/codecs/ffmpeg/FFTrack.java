package org.watermedia.api.codecs.ffmpeg;

import org.bytedeco.javacpp.BytePointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecParameters;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVDictionaryEntry;
import org.watermedia.natives.ffmpeg.avutil.AVPixFmtDescriptor;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * A track FFmpeg reads. It owns a copy of what its codec opens with, side data included, so it outlives its demuxer; the
 * copy is freed once nobody holds the track.
 */
public final class FFTrack extends MediaInfo.Track {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final long LIMIT_US = Long.MAX_VALUE / 4; // A CRAFTED TIMESTAMP NEVER WRAPS THE SUMS AND DIFFERENCES TAKEN WITH IT
    private static final int MAX_EXACT_NUM = 4_000;          // TIME BASE NUMERATORS WHOSE PRODUCTS FIT A long

    private final AVCodecParameters parameters;
    private final AVRational base;
    private final int num, den;
    private final int stream;
    private final long startUs;

    private FFTrack(final AVCodecParameters parameters, final int num, final int den, final int stream, final long startUs, final int index, final MediaType kind,
                    final PixelFormat format, final int bits, final Colorimetry color, final boolean alpha, final boolean cover, final float fps,
                    final int frameCount, final long bitrate, final String language, final ByteBuffer config) {
        super(index, FFCodecs.name(parameters.codec_id()), kind, kind == MediaType.AUDIO ? 0 : parameters.width(), kind == MediaType.AUDIO ? 0 : parameters.height(),
                format, bits, color, alpha, cover, fps, frameCount, kind == MediaType.AUDIO ? 0 : 1, kind == MediaType.AUDIO ? parameters.sample_rate() : 0,
                kind == MediaType.AUDIO ? parameters.ch_layout().nb_channels() : 0, bitrate, language, config);
        this.parameters = parameters;
        this.num = Math.max(1, num);
        this.den = Math.max(1, den);
        this.base = avutil.av_make_q(this.num, this.den);
        this.stream = stream;
        this.startUs = startUs;
        CLEANER.register(this, () -> avcodec.avcodec_parameters_free(parameters));
    }

    // PUBLIC API
    /** Returns the codec parameters, owned by this track and never written by the caller. */
    public AVCodecParameters parameters() { return this.parameters; }
    /** Returns the unit of the timestamps of its packets, never written by the caller. */
    public AVRational timeBase() { return this.base; }
    /** Returns the index FFmpeg gave its stream when the source opened. */
    public int stream() { return this.stream; }
    /** Returns the first timestamp of the source in microseconds, already taken off every packet. */
    public long startUs() { return this.startUs; }

    /** Returns a timestamp in microseconds, rounded down. */
    public long us(final long ticks) {
        final long scale = 1_000_000L * this.num;
        final long seconds = Math.floorDiv(ticks, this.den);
        final long rest = Math.floorMod(ticks, this.den);
        if (seconds > LIMIT_US / scale || seconds < -LIMIT_US / scale) return ticks < 0 ? -LIMIT_US : LIMIT_US;
        return seconds * scale + (this.num <= MAX_EXACT_NUM ? rest * scale / this.den : (long) (rest * (double) scale / this.den));
    }

    /** Returns a timestamp in milliseconds, rounded down, or {@link Frame#NO_TIME} for a missing one. */
    public long ms(final long ticks) { return ticks == avutil.AV_NOPTS_VALUE ? Frame.NO_TIME : Math.floorDiv(this.us(ticks), 1_000L); }

    // INTERNAL API
    // THE TRACK OF A STREAM, OR NULL FOR WHAT IS NEITHER PICTURE NOR SOUND, OR SOUND THE PROBE COULD NOT MEASURE (HLS VARIANTS): ITS
    // ZERO RATE WOULD DIVIDE BY ZERO INSIDE THE RESAMPLER
    static FFTrack of(final AVStream stream, final int index, final long startUs) throws IOException {
        final AVCodecParameters source = stream.codecpar();
        final int type = source.codec_type();
        final boolean sound = type == avutil.AVMEDIA_TYPE_AUDIO;
        if (!sound && type != avutil.AVMEDIA_TYPE_VIDEO || source.codec_id() == avcodec.AV_CODEC_ID_NONE) return null;
        if (sound && (source.sample_rate() <= 0 || source.ch_layout().nb_channels() <= 0)) return null;

        final boolean cover = (stream.disposition() & avformat.AV_DISPOSITION_ATTACHED_PIC) != 0;
        final int layout = source.format();
        final AVPixFmtDescriptor descriptor = sound ? null : avutil.av_pix_fmt_desc_get(layout);
        final boolean known = !FFTool.isNull(descriptor);
        final FFTool.Pixels pixels = sound ? null : FFTool.pixels(layout);
        final int depth = known ? descriptor.comp(0).depth() : 0;
        // avg_frame_rate, ELSE r_frame_rate, EACH ONLY WHEN PLAUSIBLE: MPEG-TS REPORTS ITS 90 KHZ CLOCK AS r_frame_rate
        final double average = avutil.av_q2d(stream.avg_frame_rate());
        final double real = avutil.av_q2d(stream.r_frame_rate());
        final float fps = sound || cover ? 0f : average >= 1.0 && average <= 1_000.0 ? (float) average : real >= 1.0 && real <= 1_000.0 ? (float) real : 0f;
        final PixelFormat format = pixels != null ? pixels.format() : !known ? null : depth > 8 ? PixelFormat.RGBA : PixelFormat.BGRA;
        final Colorimetry color = sound ? null : FFTool.color(layout, source.width(), source.height(), source.color_space(), source.color_range(),
                source.chroma_location(), source.color_trc(), source.color_primaries());
        final boolean alpha = known && (descriptor.flags() & avutil.AV_PIX_FMT_FLAG_ALPHA) != 0;
        final MediaType kind = sound ? MediaType.AUDIO : cover ? MediaType.IMAGE : MediaType.VIDEO;
        final int frames = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, stream.nb_frames()));
        return new FFTrack(copy(source), stream.time_base().num(), stream.time_base().den(), stream.index(), startUs, index, kind, format, depth, color, alpha, cover,
                fps, cover ? 1 : sound ? 0 : frames, Math.max(0L, source.bit_rate()), tag(stream.metadata(), "language"), config(source));
    }

    // THE SAME TRACK WITH A MEASURED BITRATE
    FFTrack rated(final long bitrate) throws IOException {
        return new FFTrack(copy(this.parameters), this.num, this.den, this.stream, this.startUs, this.index(), this.kind(), this.format(), this.bits(), this.color(),
                this.alpha(), this.cover(), this.fps(), this.frameCount(), bitrate, this.language(), this.config());
    }

    // THE TRACK FFMPEG OPENS A DECODER WITH: ITSELF, OR THE PARAMETERS A TRACK MADE BY HAND STATES, TIMED IN MILLISECONDS
    static FFTrack of(final MediaInfo.Track track) throws IOException {
        if (track instanceof final FFTrack own) return own;
        final String codec = track.codec();
        final int id = FFCodecs.id(codec);
        final ByteBuffer config = track.config();
        final boolean sound = track.kind() == MediaType.AUDIO;
        final String missing = switch (codec) {
            case Codec.PCM -> "sample type, open it with the demuxer of its file";
            case Codec.OPUS, Codec.VORBIS, Codec.AAC, Codec.FLAC -> config == null ? "config" : track.sampleRate() <= 0 || track.channels() <= 0 ? "sample rate or channels" : null;
            case Codec.PRORES -> track.width() <= 0 || track.height() <= 0 ? "size" : null;
            default -> null;
        };
        if (missing != null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFTRACK_MISSING) + "Failed to open the decoder, the " + codec + " track does not state its " + missing);
        if (id == avcodec.AV_CODEC_ID_NONE) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFTRACK_UNKNOWN) + "Failed to open the decoder, FFmpeg does not know " + codec);

        final AVCodecParameters parameters = copy(null);
        parameters.codec_type(sound ? avutil.AVMEDIA_TYPE_AUDIO : avutil.AVMEDIA_TYPE_VIDEO).codec_id(id).width(track.width()).height(track.height()).sample_rate(track.sampleRate());
        if (sound) FFTool.layout(parameters.ch_layout(), track.channels());
        if (config != null && config.hasRemaining()) {
            final int size = config.remaining();
            // THE BITSTREAM READERS OF FFMPEG RUN PAST THE END, INTO ZEROES
            final BytePointer extradata = new BytePointer(avutil.av_mallocz(size + avcodec.AV_INPUT_BUFFER_PADDING_SIZE));
            if (extradata.isNull()) {
                avcodec.avcodec_parameters_free(parameters);
                throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRACK_CONFIG_ALLOC) + "Failed to allocate the codec config");
            }
            extradata.limit(size).asBuffer().put(config);
            parameters.extradata(extradata).extradata_size(size);
        }
        return new FFTrack(parameters, 1, 1_000, -1, 0L, track.index(), track.kind(), track.format(), track.bits(), track.color(), track.alpha(), track.cover(),
                track.fps(), track.frameCount(), track.bitrate(), track.language(), config(parameters));
    }

    // UTILITY
    // THE NON-BLANK VALUE OF A TAG, OR NULL. "und", AN UNDETERMINED LANGUAGE, COUNTS AS NONE
    static String tag(final AVDictionary tags, final String key) {
        final AVDictionaryEntry entry = avutil.av_dict_get(tags, key, null, 0);
        final String value = entry == null || FFTool.isNull(entry.value()) ? null : entry.value().getString(StandardCharsets.UTF_8).strip();
        return value == null || value.isEmpty() || value.equalsIgnoreCase("und") ? null : value;
    }

    // NEW PARAMETERS WITH THE ONES OF source, EMPTY WHEN NULL
    private static AVCodecParameters copy(final AVCodecParameters source) throws IOException {
        final AVCodecParameters parameters = avcodec.avcodec_parameters_alloc();
        if (FFTool.isNull(parameters)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFTRACK_ALLOC) + "Failed to allocate the codec parameters");
        final int copied = source == null ? 0 : avcodec.avcodec_parameters_copy(parameters, source);
        if (copied >= 0) return parameters;
        avcodec.avcodec_parameters_free(parameters);
        throw FFTool.failure("avcodec_parameters_copy", copied);
    }

    private static ByteBuffer config(final AVCodecParameters parameters) {
        final int size = parameters.extradata_size();
        if (size <= 0 || FFTool.isNull(parameters.extradata())) return null;
        final byte[] bytes = new byte[size];
        parameters.extradata().get(bytes);
        return ByteBuffer.wrap(bytes);
    }
}
