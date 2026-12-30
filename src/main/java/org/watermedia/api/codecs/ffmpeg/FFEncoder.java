package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.natives.ffmpeg.avcodec.AVCodec;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecContext;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecParameters;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avformat.AVOutputFormat;
import org.watermedia.natives.ffmpeg.avutil.AVAudioFifo;
import org.watermedia.natives.ffmpeg.avutil.AVChannelLayout;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.AVPixFmtDescriptor;
import org.watermedia.natives.ffmpeg.swresample.SwrContext;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.natives.ffmpeg.global.swresample;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * FFmpeg's encoder of one track, picture or sound. It opens when created, so a track no encoder takes fails there, and
 * {@link #track()} is the one it writes: the real size, depth and color, and the config of its codec.
 */
public final class FFEncoder extends Encoder {
    private static final Marker IT = MarkerManager.getMarker(FFEncoder.class.getSimpleName());
    private static final int VIDEO_CLOCK_HZ = 90_000;   // MPEG CLOCK: EXACT FOR EVERY COMMON FRAME RATE
    private static final int GOP_SECONDS = 2;           // A KEYFRAME EVERY TWO SECONDS KEEPS SEEKING CHEAP
    private static final int PCM_CHUNK_SAMPLES = 1_024; // FRAME SIZE OF CODECS THAT TAKE ANY, SUCH AS PCM
    private static final int MAX_SIDE = 65_535;         // THE LONGEST SIDE ANY OF THESE CODECS WRITES
    private static final int MAX_SILENCE_SECONDS = 600; // A LONGER HOLE IN THE SOUND STAYS ONE: A CRAFTED TIME WOULD FILL THE DISK
    private static final long MAX_TIME_MS = 1_000L * 3_600 * 24 * 365 * 100; // A CENTURY: IN SAMPLES OF ANY RATE IT FITS A long

    // GPU ENCODERS THAT TAKE FRAMES FROM SYSTEM MEMORY: NVIDIA, INTEL, AMD, APPLE AND WINDOWS MEDIA FOUNDATION
    private static final String[] HARDWARE = { "_nvenc", "_qsv", "_amf", "_videotoolbox", "_mf" };

    private final boolean sound;
    private final FFTrack output;
    private AVCodecContext context;
    private final ArrayDeque<AVPacket> ready = new ArrayDeque<>();
    private boolean drained, closed;
    FFAbort abort; // STOPS THE SILENCE OF A LONG HOLE. null OUTSIDE A TRANSMUX

    // PICTURES
    private final FFResampler resampler = new FFResampler();
    private AVFrame picture;                      // THE CONVERTED ONE, REUSED ONCE THE CODEC LETS IT GO
    private AVFrame shared;                       // A SHELL OVER A FRAME THE CODEC TAKES AS IT IS
    private long lastTicks = -1L;
    private long lastLength;
    private final Map<Long, Long> lengths = new HashMap<>(); // HOW LONG EACH FRAME SHOWS, BY ITS TIME, ONCE THE NEXT ONE TELLS

    // SOUND
    private SwrContext converter;
    private int inputFormat, inputRate, inputChannels;
    private AVAudioFifo fifo;
    private AVFrame converted;                    // GROWN ON DEMAND
    private AVFrame chunk;                        // ONE FRAME OF THE CODEC
    private int chunkSamples;
    private boolean shortLast;                    // THE CODEC TAKES A SHORTER LAST FRAME, ELSE IT IS PADDED WITH SILENCE
    private boolean started;
    private long position;                        // SAMPLES SENT, COUNTED FROM ZERO
    private boolean holeWarned;

    /** Opens the first encoder of the codec of {@code track} that takes it; {@code muldex} is the format its packets go into. */
    public FFEncoder(final MediaInfo.Track track, final Encoding encoding, final Muldex muldex) throws IOException { this(track, encoding, muldex, null); }

    // source IS THE TRACK A TRANSMUX ENCODES AGAIN: ITS COLOR TAGS STAY AS THEY ARE, ALSO THE HDR ONES OF AN 8-BIT RESULT, AND ITS ROTATION, HDR
    // LEVELS AND PIXEL SHAPE TRAVEL ALONG. SOUND OF MORE CHANNELS THAN THE CODEC TAKES IS MIXED DOWN INSTEAD OF REFUSED
    FFEncoder(final MediaInfo.Track track, final Encoding encoding, final Muldex muldex, final FFTrack source) throws IOException {
        super(track, encoding);
        if (!CodecsAPI.ffmpegLoaded()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFENC_NO_FFMPEG) + "Failed to open the encoder due to unavailable FFmpeg");
        this.sound = track.kind() == MediaType.AUDIO;
        // A FORMAT FFMPEG DOES NOT WRITE GETS THE CONFIG APART TOO, AS ITS MUXER READS IT FROM THE TRACK
        final String format = FFMuxer.format(muldex);
        final AVOutputFormat output = format == null ? null : avformat.av_guess_format(format, (String) null, (String) null);
        final boolean global = FFTool.isNull(output) || (output.flags() & avformat.AVFMT_GLOBALHEADER) != 0;
        try {
            this.output = this.sound ? this.openSound(global, source != null) : this.openPicture(global, muldex, source);
            this.track = this.output;
        } catch (final IOException | RuntimeException | Error e) {
            this.close();
            throw e;
        }
        LOGGER.debug(IT, "Encoding {} with {}", this.output, this.encoderName());
    }

    // PUBLIC API
    /** Returns FFmpeg's name of the encoder that opened, such as {@code h264_nvenc}. */
    public synchronized String encoderName() { return this.context == null ? null : FFTool.string(this.context.codec().name(), "?"); }

    @Override
    public synchronized void frame(final IFrame frame) throws IOException {
        if (this.sound) super.frame(frame);
        this.checkOpen();
        if (frame != null) this.frame(frame, this.timeUs(frame), Math.max(0L, frame.durationMs()) * 1_000L);
        else this.drain();
    }

    @Override
    public synchronized void samples(final Samples samples) throws IOException {
        if (!this.sound) super.samples(samples);
        this.checkOpen();
        if (samples == null) {
            this.drain();
            return;
        }
        this.checkFeed();
        final int count = samples.count();
        if (count == 0) return;
        final int format = FFTool.avSampleFormat(samples.type());
        // AN INPUT THAT CHANGES GETS A NEW CONVERTER, AFTER THE OLD ONE GIVES ITS TAIL
        if (this.converter != null && (format != this.inputFormat || samples.sampleRate() != this.inputRate || samples.channels() != this.inputChannels)) {
            this.convert(null, 0);
            swresample.swr_free(this.converter);
            this.converter = null;
        }
        if (this.converter == null) this.openConverter(format, samples.sampleRate(), samples.channels());

        final int rate = this.context.sample_rate();
        final long wanted = samples.timeMs() == Frame.NO_TIME ? -1L : Math.min(MAX_TIME_MS, Math.max(0L, samples.timeMs())) * rate / 1_000L;
        if (!this.started) {
            // THE FIRST BLOCK SAYS WHERE THE SOUND STARTS: FROM THERE ON IT IS TIMED BY COUNTING SAMPLES
            this.started = true;
            this.position = Math.max(0L, wanted);
        } else if (wanted >= 0L) {
            // SOUND THAT COMES BACK LATER THAN ITS COUNT SAYS (A HOLE IN THE SOURCE) GETS THE HOLE AS SILENCE, OR EVERYTHING AFTER IT WOULD PLAY
            // EARLY. TWO FRAMES OF SLACK ABSORB THE ROUNDING OF TIMESTAMPS
            long hole = wanted - this.position - avutil.av_audio_fifo_size(this.fifo) - swresample.swr_get_delay(this.converter, rate);
            if (hole <= this.chunkSamples * 2L) hole = 0L;
            if (hole > (long) rate * MAX_SILENCE_SECONDS) {
                // THE SOUND GOES ON AT ITS TIME WITH NOTHING BEFORE IT
                if (!this.holeWarned) LOGGER.warn(IT, "A hole of {} s in the sound is left without silence", hole / rate);
                this.holeWarned = true;
                this.position += hole;
                hole = 0L;
            }
            while (hole > 0L) {
                if (this.abort != null && this.abort.aborted()) return;
                final int piece = (int) Math.min(hole, this.converted.nb_samples());
                avutil.av_samples_set_silence(this.converted.data(), 0, piece, this.context.ch_layout().nb_channels(), this.context.sample_fmt());
                this.queue(piece);
                this.sendChunks(false);
                hole -= piece;
            }
        }

        ByteBuffer pcm = samples.pcm();
        if (!pcm.isDirect()) pcm = ByteBuffer.allocateDirect(pcm.remaining()).put(pcm.duplicate()).flip();
        try (final BytePointer data = new BytePointer(pcm); final PointerPointer<BytePointer> planes = new PointerPointer<>(1)) {
            this.convert(planes.put(0, data), count);
        }
        this.sendChunks(false);
    }

    @Override
    public synchronized Packet packet() throws IOException {
        this.checkOpen();
        final AVPacket next = this.ready.peek();
        if (next == null) return null;
        // A FRAME LASTS UNTIL THE NEXT ONE, SO THE NEWEST PACKET WAITS FOR IT OR FOR THE END
        if (!this.sound && next.pts() != avutil.AV_NOPTS_VALUE) {
            final Long length = this.lengths.remove(next.pts());
            if (length == null && !this.drained && next.pts() == this.lastTicks) return null;
            if (length != null) next.duration(length);
        }
        return new FFPacket(this.output, this.ready.poll(), false);
    }

    @Override
    public synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        for (AVPacket packet; (packet = this.ready.poll()) != null;) avcodec.av_packet_free(packet);
        if (this.context != null) avcodec.avcodec_free_context(this.context);
        this.context = null;
        if (this.converter != null) swresample.swr_free(this.converter);
        this.converter = null;
        if (this.fifo != null) avutil.av_audio_fifo_free(this.fifo);
        this.fifo = null;
        for (final AVFrame frame: new AVFrame[] { this.picture, this.shared, this.converted, this.chunk }) if (frame != null) avutil.av_frame_free(frame);
        this.picture = this.shared = this.converted = this.chunk = null;
        this.resampler.close();
    }

    // INTERNAL API
    // ENCODES A PICTURE THAT SHOWS AT AN EXACT TIME, FOR durationUs WHEN NOTHING FOLLOWS, 0 FOR ONE FRAME OF THE TRACK
    synchronized void frame(final IFrame frame, final long us, final long durationUs) throws IOException {
        this.checkOpen();
        this.checkFeed();
        AVFrame input = this.picture;
        final Colorimetry color = this.output.color();
        if (frame instanceof final FFFrame own && own.frame().format() == this.context.pix_fmt() && own.width() == this.context.width() && own.height() == this.context.height()
                && own.color().matrix() == color.matrix() && own.color().full() == color.full()) {
            // ALREADY AS THE CODEC WANTS IT: ONLY A REFERENCE GOES IN
            final int referenced = avutil.av_frame_ref(this.shared, own.frame());
            if (referenced < 0) throw FFTool.failure("av_frame_ref", referenced);
            input = this.shared;
        } else {
            final int writable = avutil.av_frame_make_writable(this.picture);
            if (writable < 0) throw FFTool.failure("av_frame_make_writable", writable);
            this.resampler.convert(frame, this.picture, color);
        }

        // STRICTLY INCREASING EVEN WHEN TWO FRAMES ROUND TO THE SAME TICK
        final long ticks = Math.max(this.lastTicks + 1L, Math.round(us * (VIDEO_CLOCK_HZ / 1_000_000.0)));
        if (this.lastTicks >= 0L) this.lengths.put(this.lastTicks, ticks - this.lastTicks);
        this.lastTicks = ticks;
        // A LENGTH THAT ONLY DIFFERS FROM THE RATE BY ITS ROUNDING TO MILLISECONDS IS THE RATE'S
        final double frameUs = 1_000_000.0 / rate(this.output.fps());
        this.lastLength = Math.max(1L, Math.round((durationUs <= 0L || Math.abs(durationUs - frameUs) < 1_000.0 ? frameUs : durationUs) * (VIDEO_CLOCK_HZ / 1_000_000.0)));
        // PRORES WRITES THE TAGS OF EACH FRAME INSTEAD OF THE ONES OF ITS TRACK
        input.colorspace(this.context.colorspace()).color_range(this.context.color_range()).color_primaries(this.context.color_primaries())
                .color_trc(this.context.color_trc()).chroma_location(this.context.chroma_sample_location());
        input.pts(ticks);
        input.pict_type(avutil.AV_PICTURE_TYPE_NONE); // THE SOURCE'S FRAME TYPE WOULD FORCE THE SAME ONE ON THE ENCODER
        try { this.send(input); }
        finally { avutil.av_frame_unref(this.shared); }
    }

    // WHETHER TRANSPARENCY IN A CODEC SURVIVES IN A FORMAT. MP4 HAS NO PLACE FOR THE ONE OF VP8 AND VP9, WHICH TRAVELS NEXT TO THEIR PACKETS
    static boolean transparent(final String codec, final Muldex muldex) {
        return codec.equals(Codec.PRORES) || !muldex.equals(Muldex.MP4) && (codec.equals(Codec.VP8) || codec.equals(Codec.VP9));
    }

    // SETUP
    // THE GPU ENCODERS WHEN ASKED FOR, THEN THE SOFTWARE ONES, AND THE FIRST THAT OPENS WINS
    private FFTrack openPicture(final boolean global, final Muldex muldex, final FFTrack source) throws IOException {
        final MediaInfo.Track wanted = this.track;
        final String codec = wanted.codec();
        if (wanted.width() > MAX_SIDE || wanted.height() > MAX_SIDE)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFENC_SIZE) + "Failed to open the encoder, no side may pass " + MAX_SIDE + " pixels: " + wanted.width() + "x" + wanted.height());
        final List<String> tried = new ArrayList<>();
        if (this.encoding.hardware() && !this.encoding.lossless() && !this.encoding.alpha()) for (final String vendor: HARDWARE) tried.add(codec.toLowerCase(Locale.ROOT) + vendor);
        tried.addAll(List.of(FFCodecs.names(codec)));

        if (this.encoding.alpha() && !transparent(codec, muldex))
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFENC_ALPHA) + "Failed to open the encoder, " + codec + " in " + muldex + " keeps no transparency, use VP9 in WEBM or PRORES in MOV");
        final double fps = rate(wanted.fps());
        final Colorimetry declared = wanted.color() == null ? Colorimetry.BT709 : wanted.color();
        final boolean hdr = declared.transfer() != Colorimetry.Transfer.SDR;
        // H.264 AND VP8 STAY AT THE 8 BITS EVERY DEVICE PLAYS
        final boolean deep = (wanted.bits() > 8 || hdr) && !codec.equals(Codec.H264) && !codec.equals(Codec.VP8);

        IOException refused = null;
        for (final String name: tried) {
            final AVCodec found = avcodec.avcodec_find_encoder_by_name(name);
            if (FFTool.isNull(found)) continue;
            this.context = avcodec.avcodec_alloc_context3(found);
            if (FFTool.isNull(this.context)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_ALLOC) + "Failed to allocate the " + name + " encoder");
            final int target = this.layout(name, supported(this.context, found, avcodec.AV_CODEC_CONFIG_PIX_FORMAT), deep);
            if (target == avutil.AV_PIX_FMT_NONE) {
                avcodec.avcodec_free_context(this.context);
                this.context = null;
                continue;
            }

            // SUBSAMPLED CHROMA NEEDS EVEN SIDES, SO AN ODD ONE GROWS BY A PIXEL THAT THE SCALER STRETCHES INTO. KVAZAAR ONLY TAKES MULTIPLES OF 8
            final AVPixFmtDescriptor layout = avutil.av_pix_fmt_desc_get(target);
            final int stepX = name.equals("libkvazaar") ? 8 : 1 << layout.log2_chroma_w();
            final int stepY = name.equals("libkvazaar") ? 8 : 1 << layout.log2_chroma_h();
            final int width = (wanted.width() + stepX - 1) / stepX * stepX;
            final int height = (wanted.height() + stepY - 1) / stepY * stepY;
            this.context.width(width).height(height).pix_fmt(target).time_base(avutil.av_make_q(1, VIDEO_CLOCK_HZ));
            // THE RATES OF NTSC ARE FRACTIONS OF 1001
            final double ntsc = fps * 1_001.0;
            this.context.framerate(fps != Math.rint(fps) && Math.abs(ntsc - Math.rint(ntsc / 1_000.0) * 1_000.0) < 0.001 ? avutil.av_make_q((int) Math.rint(ntsc), 1_001) : avutil.av_d2q(fps, 100_000));
            this.context.gop_size((int) Math.max(1L, Math.round(fps * GOP_SECONDS)));
            this.context.thread_count(0); // EVERY SOFTWARE ENCODER RUNS ONE THREAD UNLESS TOLD TO PICK ITS OWN COUNT
            if (source != null) this.context.sample_aspect_ratio(source.parameters().sample_aspect_ratio());
            if (global) this.context.flags(this.context.flags() | avcodec.AV_CODEC_FLAG_GLOBAL_HEADER);
            this.paint(declared, (layout.flags() & avutil.AV_PIX_FMT_FLAG_RGB) != 0, hdr && layout.comp(0).depth() < 10, source);
            this.tune(name, (long) (width * (double) height * fps));

            final int opened = avcodec.avcodec_open2(this.context, found, (PointerPointer<?>) null);
            if (opened >= 0) break;
            refused = FFTool.failure("avcodec_open2 (" + name + ")", opened);
            LOGGER.warn(IT, "Encoder {} refused the video ({}), trying the next one", name, FFTool.error(opened));
            avcodec.avcodec_free_context(this.context);
            this.context = null;
        }
        if (this.context == null) {
            if (refused != null) throw refused;
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFENC_MISSING) + "Failed to open the " + codec + " encoder" + (this.encoding.lossless() ? ", none here is lossless" : this.encoding.alpha() ? ", none here keeps transparency" : " due to missing natives")
                    + ", tried " + String.join(", ", tried));
        }

        this.shared = avutil.av_frame_alloc();
        this.picture = avutil.av_frame_alloc();
        if (FFTool.isNull(this.shared) || FFTool.isNull(this.picture)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_FRAMES) + "Failed to allocate the frames of the encoder");
        this.picture.format(this.context.pix_fmt()).width(this.context.width()).height(this.context.height());
        final int buffer = avutil.av_frame_get_buffer(this.picture, 0);
        if (buffer < 0) throw FFTool.failure("av_frame_get_buffer", buffer);
        final Colorimetry color = FFTool.color(this.context.pix_fmt(), this.context.width(), this.context.height(), this.context.colorspace(), this.context.color_range(),
                this.context.chroma_sample_location(), this.context.color_trc(), this.context.color_primaries());
        return FFTrack.of(this.context, wanted, color, (float) fps, source);
    }

    // THE PIXEL FORMAT AN ENCODER GETS OUT OF THE ONES IT TAKES, OR NONE WHEN IT CANNOT HONOR THE ENCODING
    private int layout(final String name, final int[] formats, final boolean deep) {
        if (this.encoding.lossless()) {
            // EXACT ONLY IN THE LAYOUT THE PICTURES COME IN, WHICH IS RGB UNLESS THE TRACK SAYS OTHERWISE
            final MediaInfo.Track wanted = this.track;
            final boolean yuv = wanted.format() != null && wanted.color() != null && wanted.color().matrix() != Colorimetry.Matrix.RGB;
            final int exact = yuv ? FFTool.avPixelFormat(wanted.format(), wanted.bits()) : this.encoding.alpha() ? avutil.AV_PIX_FMT_GBRAP : avutil.AV_PIX_FMT_GBRP;
            final boolean able = switch (name) {
                case "libx264" -> yuv;
                case "libx265", "libkvazaar", "libsvtav1", "libaom-av1", "libvpx-vp9" -> true;
                default -> false;
            };
            if (able) for (final int format: formats) if (format == exact) return exact;
            return avutil.AV_PIX_FMT_NONE;
        }
        if (this.encoding.alpha()) {
            int pick = avutil.AV_PIX_FMT_NONE;
            for (final int format: formats)
                if ((avutil.av_pix_fmt_desc_get(format).flags() & avutil.AV_PIX_FMT_FLAG_ALPHA) != 0 && (pick == avutil.AV_PIX_FMT_NONE || format == avutil.AV_PIX_FMT_YUVA420P)) pick = format;
            return pick;
        }
        // 4:2:0, AT 10 BITS FOR A DEEP TRACK, ELSE THE FIRST ONE IN SYSTEM MEMORY (PRORES IS 4:2:2 AT 10 BITS)
        if (formats.length == 0) return avutil.AV_PIX_FMT_YUV420P;
        final int[] preferred = deep ? new int[] { avutil.AV_PIX_FMT_YUV420P10LE, avutil.AV_PIX_FMT_P010LE, avutil.AV_PIX_FMT_YUV420P, avutil.AV_PIX_FMT_NV12 }
                : new int[] { avutil.AV_PIX_FMT_YUV420P, avutil.AV_PIX_FMT_NV12 };
        for (final int format: preferred) for (final int candidate: formats) if (candidate == format) return format;
        for (final int candidate: formats) if ((avutil.av_pix_fmt_desc_get(candidate).flags() & avutil.AV_PIX_FMT_FLAG_HWACCEL) == 0) return candidate;
        return avutil.AV_PIX_FMT_NONE;
    }

    // THE COLOR TAGS: THE DECLARED ONES, OR BT.709 FOR RGB AND FOR HDR IN TOO FEW BITS. NO PLAYER THEN GUESSES BT.601 FOR A SMALL FRAME.
    // VP8 IS BT.601 BY ITS OWN SPECIFICATION, WHICH ITS DECODERS OBEY WHATEVER THE FILE SAYS
    private void paint(final Colorimetry declared, final boolean rgb, final boolean shallow, final FFTrack source) {
        if (rgb) {
            this.context.colorspace(avutil.AVCOL_SPC_RGB);
            this.context.color_primaries(avutil.AVCOL_PRI_BT709);
            this.context.color_trc(avutil.AVCOL_TRC_IEC61966_2_1);
            this.context.color_range(avutil.AVCOL_RANGE_JPEG);
            return;
        }
        if (source != null && declared.matrix() != Colorimetry.Matrix.RGB) {
            final AVCodecParameters tags = source.parameters();
            this.context.colorspace(this.track.codec().equals(Codec.VP8) ? avutil.AVCOL_SPC_SMPTE170M : tags.color_space());
            this.context.color_primaries(tags.color_primaries());
            this.context.color_trc(tags.color_trc());
            this.context.color_range(tags.color_range());
            this.context.chroma_sample_location(tags.chroma_location());
            return;
        }
        final Colorimetry color = shallow || declared.matrix() == Colorimetry.Matrix.RGB && declared.transfer() == Colorimetry.Transfer.SDR && !declared.wide() ? Colorimetry.BT709 : declared;
        this.context.colorspace(this.track.codec().equals(Codec.VP8) ? avutil.AVCOL_SPC_SMPTE170M : switch (color.matrix()) {
            case BT601 -> avutil.AVCOL_SPC_SMPTE170M;
            case BT709 -> avutil.AVCOL_SPC_BT709;
            case BT2020, RGB -> avutil.AVCOL_SPC_BT2020_NCL; // WIDE OR HDR RGB
        });
        this.context.color_primaries(color.wide() ? avutil.AVCOL_PRI_BT2020 : color.matrix() == Colorimetry.Matrix.BT601 ? avutil.AVCOL_PRI_SMPTE170M : avutil.AVCOL_PRI_BT709);
        this.context.color_trc(switch (color.transfer()) {
            case SDR -> avutil.AVCOL_TRC_BT709;
            case PQ -> avutil.AVCOL_TRC_SMPTE2084;
            case HLG -> avutil.AVCOL_TRC_ARIB_STD_B67;
        });
        this.context.color_range(color.full() && color.matrix() != Colorimetry.Matrix.RGB ? avutil.AVCOL_RANGE_JPEG : avutil.AVCOL_RANGE_MPEG);
        if (!color.cositedX() && color.matrix() != Colorimetry.Matrix.RGB) this.context.chroma_sample_location(color.cositedY() ? avutil.AVCHROMA_LOC_TOP : avutil.AVCHROMA_LOC_CENTER);
        else if (color.cositedY()) this.context.chroma_sample_location(avutil.AVCHROMA_LOC_TOPLEFT);
    }

    // THE QUALITY OR THE BITRATE, THE EFFORT AND WHAT ELSE EACH ENCODER NEEDS, ON ITS OWN SCALES
    private void tune(final String name, final long pixelsPerSecond) {
        final Pointer options = this.context.priv_data();
        final int q = this.encoding.qualityOrDefault();
        final long bitrate = this.encoding.bitrate();
        final boolean lossless = this.encoding.lossless();
        final boolean constant = bitrate <= 0L && !lossless;
        if (bitrate > 0L && !lossless) {
            this.context.bit_rate(bitrate);
            // A BOUNDED PEAK KEEPS THE SIZE NEAR ITS ESTIMATE. SVT-AV1 ONLY TAKES ONE IN ITS CONSTANT QUALITY MODE
            if (!name.equals("libsvtav1")) this.context.rc_max_rate(bitrate + Math.min(Long.MAX_VALUE - bitrate, bitrate / 2L));
            this.context.rc_buffer_size((int) Math.min(Integer.MAX_VALUE, Math.min(Integer.MAX_VALUE, bitrate) * 2L));
        }
        final String preset = this.encoding.effort().name().toLowerCase(Locale.ROOT); // THE ONES OF X264, X265 AND KVAZAAR
        switch (name) {
            case "libx264", "libx265" -> {
                option(options, "preset", preset);
                if (constant) option(options, "crf", scale(q, 40, 12));
                if (lossless && name.equals("libx264")) option(options, "qp", 0);
                if (lossless && name.equals("libx265")) option(options, "x265-params", "lossless=1");
            }
            case "libopenh264" -> {
                if (!constant) {
                    option(options, "rc_mode", "bitrate");
                    return;
                }
                // NO CONSTANT QUALITY MODE: A GENEROUS BITRATE TARGET UNDER A QUANTIZER CEILING
                final int ceiling = scale(q, 45, 18);
                this.context.qmax(ceiling);
                this.context.qmin(Math.max(1, ceiling - 12));
                this.context.bit_rate(Math.max(250_000L, (long) (pixelsPerSecond * (0.05 + 0.25 * q / 100.0))));
            }
            case "libkvazaar" -> option(options, "kvazaar-params", "preset=" + preset + (constant ? ",qp=" + scale(q, 42, 14) : lossless ? ",lossless=1" : ""));
            case "libsvtav1" -> {
                option(options, "preset", this.effort(11, 10, 8, 7, 7, 6, 5, 4, 3, 2));
                if (constant) option(options, "crf", scale(q, 50, 18));
                if (lossless) option(options, "svtav1-params", "lossless=1");
            }
            case "libaom-av1" -> {
                option(options, "cpu-used", this.effort(8, 8, 6, 6, 5, 5, 4, 3, 2, 1));
                option(options, "row-mt", 1);
                if (constant) option(options, "crf", scale(q, 50, 18));
                if (constant) this.context.bit_rate(0L); // 0 BITRATE + CRF IS CONSTANT QUALITY
                if (lossless) option(options, "aom-params", "lossless=1");
            }
            case "libvpx-vp9", "libvpx" -> {
                option(options, "deadline", "good");
                option(options, "cpu-used", this.effort(6, 6, 4, 4, 3, 3, 2, 1, 1, 0));
                final boolean vp9 = name.equals("libvpx-vp9");
                if (vp9) option(options, "row-mt", 1);
                if (constant) option(options, "crf", scale(q, 50, vp9 ? 15 : 10));
                // VP8 CONSTANT QUALITY NEEDS A BITRATE CEILING NEXT TO THE CRF
                if (constant) this.context.bit_rate(vp9 ? 0L : Math.max(500_000L, Math.min(50_000_000L, pixelsPerSecond / 2L)));
                if (lossless) option(options, "lossless", 1);
                if (this.encoding.alpha()) option(options, "auto-alt-ref", 0); // ITS HIDDEN FRAMES CARRY NO TRANSPARENCY
            }
            // PRORES HAS NO BITRATE TARGET, ITS PROFILE SETS THE SIZE
            case "prores_ks" -> {
                if (this.encoding.alpha()) {
                    option(options, "profile", "4444");
                    option(options, "alpha_bits", 16);
                } else option(options, "profile", constant ? q < 25 ? "proxy" : q < 50 ? "lt" : q < 75 ? "standard" : "hq"
                        : switch (this.effort(0, 0, 1, 1, 1, 1, 2, 2, 2, 2)) { case 0 -> "lt"; case 1 -> "standard"; default -> "hq"; });
            }
            default -> {
                if (name.endsWith("_nvenc")) {
                    option(options, "preset", "p" + this.effort(1, 1, 2, 3, 3, 4, 6, 6, 7, 7));
                    option(options, "rc", "vbr");
                    if (constant) option(options, "cq", scale(q, 45, 15));
                    if (constant) this.context.bit_rate(0L); // THE 200 KBPS EVERY CONTEXT STARTS WITH WOULD CAP THE QUALITY
                } else if (name.endsWith("_qsv")) {
                    option(options, "preset", switch (this.encoding.effort()) { case ULTRAFAST, SUPERFAST -> "veryfast"; case PLACEBO -> "veryslow"; default -> preset; });
                    if (constant) this.context.global_quality(scale(q, 45, 15));
                } else if (name.endsWith("_amf")) {
                    option(options, "quality", switch (this.effort(0, 0, 0, 1, 1, 1, 2, 2, 2, 2)) { case 0 -> "speed"; case 1 -> "balanced"; default -> "quality"; });
                    if (constant) {
                        option(options, "rc", "cqp");
                        option(options, "qp_i", scale(q, 45, 15));
                        option(options, "qp_p", scale(q, 45, 15));
                    }
                } else if (name.endsWith("_videotoolbox")) {
                    if (constant) {
                        this.context.flags(this.context.flags() | avcodec.AV_CODEC_FLAG_QSCALE);
                        this.context.global_quality(Math.max(1, q) * avutil.FF_QP2LAMBDA);
                    }
                } else if (name.endsWith("_mf")) {
                    option(options, "hw_encoding", 1); // WITHOUT IT MEDIA FOUNDATION ENCODES ON THE CPU
                    if (constant) {
                        option(options, "rate_control", "quality");
                        option(options, "quality", q);
                    }
                } else LOGGER.debug(IT, "No mapping for {}, it keeps its own defaults", name);
            }
        }
    }

    private FFTrack openSound(final boolean global, final boolean downmix) throws IOException {
        final MediaInfo.Track wanted = this.track;
        final AVCodec codec = FFCodecs.software(wanted.codec());
        if (codec == null) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFENC_SOUND_MISSING) + "Failed to open the " + wanted.codec() + " encoder due to missing natives");
        this.context = avcodec.avcodec_alloc_context3(codec);
        if (FFTool.isNull(this.context)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_SOUND_ALLOC) + "Failed to allocate the " + wanted.codec() + " encoder");

        // SAMPLE FORMAT: 16 BITS, WHAT MOST SOUND IS, WHEN THE CODEC TAKES IT, ITS FIRST ONE OTHERWISE
        final int[] formats = supported(this.context, codec, avcodec.AV_CODEC_CONFIG_SAMPLE_FORMAT);
        int format = formats.length == 0 ? avutil.AV_SAMPLE_FMT_S16 : formats[0];
        for (final int candidate: formats) if (candidate == avutil.AV_SAMPLE_FMT_S16) format = candidate;

        // SAMPLE RATE: THE INPUT'S WHEN TAKEN, ELSE THE CLOSEST ABOVE IT (OPUS GOES TO 48 KHZ), ELSE THE HIGHEST
        final int[] rates = supported(this.context, codec, avcodec.AV_CODEC_CONFIG_SAMPLE_RATE);
        int rate = rates.length == 0 ? wanted.sampleRate() : -1;
        int highest = 0;
        for (final int candidate: rates) {
            highest = Math.max(highest, candidate);
            if (candidate >= wanted.sampleRate() && (rate < 0 || candidate < rate)) rate = candidate;
        }
        if (rate < 0) rate = highest;

        // CHANNEL LAYOUT: THE CODEC'S OWN FOR THAT CHANNEL COUNT, OR THE DEFAULT ONE WHEN IT TAKES ANY. A DOWNMIX TAKES ITS WIDEST BELOW IT
        try (final PointerPointer<Pointer> list = new PointerPointer<>(1); final IntPointer count = new IntPointer(1)) {
            final int found = avcodec.avcodec_get_supported_config(this.context, codec, avcodec.AV_CODEC_CONFIG_CHANNEL_LAYOUT, 0, list, count);
            final Pointer entries = list.get(0);
            if (found < 0 || FFTool.isNull(entries) || count.get() <= 0) {
                FFTool.layout(this.context.ch_layout(), wanted.channels());
            } else {
                final AVChannelLayout layouts = new AVChannelLayout(entries);
                final AVChannelLayout own = new AVChannelLayout();
                FFTool.layout(own, wanted.channels());
                final StringBuilder offered = new StringBuilder();
                int pick = -1;
                int best = 0;
                for (int i = 0; i < count.get(); i++) {
                    final int channels = layouts.position(i).nb_channels();
                    offered.append(offered.isEmpty() ? "" : ", ").append(channels);
                    // OF SEVERAL WITH THESE CHANNELS, THE ONE THE SOUND COMES IN LOSES NONE: FOUR ARE QUAD HERE, NOT A CENTER AND ONE BACK
                    final boolean same = channels == wanted.channels() && avutil.av_channel_layout_compare(layouts, own) == 0;
                    if (channels > wanted.channels() || channels <= best && !same || !downmix && channels != wanted.channels()) continue;
                    best = channels;
                    pick = i;
                }
                avutil.av_channel_layout_uninit(own);
                if (pick < 0 && !downmix)
                    throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFENC_CHANNELS) + "Failed to open the encoder due to unsupported channels, " + wanted.codec() + " encodes " + offered + " channels, not " + wanted.channels());
                avutil.av_channel_layout_copy(this.context.ch_layout(), layouts.position(Math.max(0, pick)));
            }
        }
        this.context.sample_fmt(format);
        this.context.sample_rate(rate);
        this.context.time_base(avutil.av_make_q(1, rate));
        final int channels = this.context.ch_layout().nb_channels();
        final long bitrate = switch (wanted.codec()) {
            case Codec.PCM, Codec.FLAC -> 0L;
            case Codec.OPUS -> this.encoding.audioBitrate() > 0L ? this.encoding.audioBitrate() : Math.min(510_000L, 48_000L * channels);
            case Codec.MP3 -> this.encoding.audioBitrate() > 0L ? this.encoding.audioBitrate() : Math.min(320_000L, 64_000L * channels);
            default -> this.encoding.audioBitrate() > 0L ? this.encoding.audioBitrate() : 64_000L * channels;
        };
        if (bitrate > 0L) this.context.bit_rate(bitrate);
        if (global) this.context.flags(this.context.flags() | avcodec.AV_CODEC_FLAG_GLOBAL_HEADER);
        final int opened = avcodec.avcodec_open2(this.context, codec, (PointerPointer<?>) null);
        if (opened < 0) throw FFTool.failure("avcodec_open2 (" + this.encoderName() + ")", opened);

        // CODECS WITH A FIXED FRAME SIZE TAKE EXACTLY THAT MANY SAMPLES PER FRAME, SO THE FIFO CUTS THEM
        final int capabilities = codec.capabilities();
        final boolean variable = (capabilities & avcodec.AV_CODEC_CAP_VARIABLE_FRAME_SIZE) != 0 || this.context.frame_size() <= 0;
        this.chunkSamples = variable ? PCM_CHUNK_SAMPLES : this.context.frame_size();
        this.shortLast = variable || (capabilities & avcodec.AV_CODEC_CAP_SMALL_LAST_FRAME) != 0;
        this.fifo = avutil.av_audio_fifo_alloc(format, channels, this.chunkSamples * 2);
        if (FFTool.isNull(this.fifo)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_FIFO) + "Failed to allocate the audio FIFO");
        this.chunk = this.block(this.chunkSamples);
        this.converted = this.block(this.chunkSamples);
        return FFTrack.of(this.context, wanted, null, 0f, null);
    }

    // FROM INTERLEAVED SOUND TO THE FORMAT, RATE AND LAYOUT OF THE CODEC
    private void openConverter(final int format, final int rate, final int channels) throws IOException {
        final AVChannelLayout layout = new AVChannelLayout();
        final SwrContext created = new SwrContext(null); // STARTS NULL: swr_alloc_set_opts2 REUSES WHATEVER IT POINTS TO
        try {
            FFTool.layout(layout, channels);
            int result = swresample.swr_alloc_set_opts2(created, this.context.ch_layout(), this.context.sample_fmt(), this.context.sample_rate(), layout, format, rate, 0, null);
            if (result >= 0) result = swresample.swr_init(created);
            if (result < 0) {
                if (!created.isNull()) swresample.swr_free(created);
                throw FFTool.failure("swr_init", result);
            }
        } finally {
            avutil.av_channel_layout_uninit(layout);
        }
        this.converter = created;
        this.inputFormat = format;
        this.inputRate = rate;
        this.inputChannels = channels;
    }

    private AVFrame block(final int samples) throws IOException {
        final AVFrame frame = avutil.av_frame_alloc();
        if (FFTool.isNull(frame)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_BLOCK) + "Failed to allocate an audio frame");
        frame.format(this.context.sample_fmt()).sample_rate(this.context.sample_rate()).nb_samples(samples);
        final int copied = avutil.av_channel_layout_copy(frame.ch_layout(), this.context.ch_layout());
        final int buffer = copied < 0 ? copied : avutil.av_frame_get_buffer(frame, 0);
        if (buffer >= 0) return frame;
        avutil.av_frame_free(frame);
        throw FFTool.failure("av_frame_get_buffer", buffer);
    }

    // ENCODING
    // CONVERTS count SAMPLES INTO THE FIFO. NULL TAKES WHAT THE CONVERTER STILL HOLDS
    private void convert(final PointerPointer<BytePointer> input, final int count) throws IOException {
        final int capacity = swresample.swr_get_out_samples(this.converter, count);
        if (capacity <= 0) return;
        if (capacity > this.converted.nb_samples()) {
            final AVFrame larger = this.block(capacity);
            avutil.av_frame_free(this.converted);
            this.converted = larger;
        }
        final int converted = swresample.swr_convert(this.converter, this.converted.data(), capacity, input, count);
        if (converted < 0) throw FFTool.failure("swr_convert", converted);
        this.queue(converted);
    }

    private void queue(final int count) throws IOException {
        if (count > 0 && avutil.av_audio_fifo_write(this.fifo, this.converted.data(), count) < count)
            throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_QUEUE) + "Failed to queue the converted sound");
    }

    // SENDS EVERY FULL FRAME THE FIFO HOLDS, AND AT THE END THE LAST ONE, SHORT OR PADDED WITH SILENCE
    private void sendChunks(final boolean last) throws IOException {
        for (int queued; (queued = avutil.av_audio_fifo_size(this.fifo)) >= this.chunkSamples || last && queued > 0;) {
            final int writable = avutil.av_frame_make_writable(this.chunk);
            if (writable < 0) throw FFTool.failure("av_frame_make_writable", writable);
            final int read = avutil.av_audio_fifo_read(this.fifo, this.chunk.data(), Math.min(queued, this.chunkSamples));
            if (read <= 0) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_READ) + "Failed to read the queued sound");
            int count = read;
            if (read < this.chunkSamples && !this.shortLast) {
                avutil.av_samples_set_silence(this.chunk.data(), read, this.chunkSamples - read, this.context.ch_layout().nb_channels(), this.context.sample_fmt());
                count = this.chunkSamples;
            }
            this.chunk.nb_samples(count).pts(this.position);
            this.position += count;
            this.send(this.chunk);
            this.chunk.nb_samples(this.chunkSamples);
        }
    }

    // THE TAIL OF THE CONVERTER AND THE LAST SHORT FRAME, THEN WHAT THE CODEC HOLDS TO LOOK AHEAD
    private void drain() throws IOException {
        if (this.drained) return;
        if (this.converter != null) this.convert(null, 0);
        if (this.sound) this.sendChunks(true);
        this.drained = true;
        if (this.lastTicks >= 0L) this.lengths.put(this.lastTicks, this.lastLength);
        this.send(null);
    }

    // GIVES THE CODEC A FRAME, OR NULL TO DRAIN IT, AND TAKES EVERY PACKET IT HAS READY. ONE THAT REFUSES THE FRAME FOR NOW GETS IT AGAIN
    // ONCE ITS PACKETS ARE OUT
    private void send(final AVFrame frame) throws IOException {
        int sent = avcodec.avcodec_send_frame(this.context, frame);
        while (sent == avutil.AVERROR_EAGAIN() && this.receive() > 0) sent = avcodec.avcodec_send_frame(this.context, frame);
        if (sent < 0 && !(frame == null && sent == avutil.AVERROR_EOF)) throw FFTool.failure("avcodec_send_frame", sent);
        this.receive();
    }

    private int receive() throws IOException {
        for (int count = 0; ; count++) {
            final AVPacket packet = avcodec.av_packet_alloc();
            if (FFTool.isNull(packet)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFENC_PACKET) + "Failed to allocate an encoded packet");
            final int received = avcodec.avcodec_receive_packet(this.context, packet);
            if (received >= 0) {
                this.ready.add(packet);
                continue;
            }
            avcodec.av_packet_free(packet);
            if (received == avutil.AVERROR_EAGAIN() || received == avutil.AVERROR_EOF) return count;
            throw FFTool.failure("avcodec_receive_packet", received);
        }
    }

    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFENC_CLOSED) + "Failed to use the encoder, it is closed");
    }

    private void checkFeed() {
        if (this.drained) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFENC_DRAINED) + "Failed to feed the encoder, it was already drained");
    }

    // UTILITY
    // THE VALUE OF THE EFFORT ON THE SCALE OF AN ENCODER, FROM ULTRAFAST TO PLACEBO
    private int effort(final int... scale) { return scale[this.encoding.effort().ordinal()]; }

    private static void option(final Pointer options, final String name, final Object value) { avutil.av_opt_set(options, name, String.valueOf(value), 0); }

    // LINEAR MAP OF 0..100 ONTO [worst, best], ROUNDED
    private static int scale(final int quality, final int worst, final int best) { return Math.round(worst + (best - worst) * quality / 100f); }

    // READS ONE INTEGER LIST OF avcodec_get_supported_config, EMPTY WHEN THE CODEC TAKES ANY VALUE
    private static int[] supported(final AVCodecContext context, final AVCodec codec, final int config) {
        try (final PointerPointer<Pointer> list = new PointerPointer<>(1); final IntPointer count = new IntPointer(1)) {
            final int found = avcodec.avcodec_get_supported_config(context, codec, config, 0, list, count);
            final Pointer values = list.get(0);
            if (found < 0 || FFTool.isNull(values) || count.get() <= 0) return new int[0];
            final int[] out = new int[count.get()];
            new IntPointer(values).get(out);
            return out;
        }
    }
}
