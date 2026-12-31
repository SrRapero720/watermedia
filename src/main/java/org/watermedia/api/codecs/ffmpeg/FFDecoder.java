package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avcodec.AVCodec;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecContext;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecHWConfig;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVChannelLayout;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.AVHWFramesContext;
import org.watermedia.natives.ffmpeg.avutil.AVPixFmtDescriptor;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.ThreadTool;
import org.watermedia.tools.Warnings;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.function.IntFunction;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.natives.ffmpeg.global.avcodec.*;
import static org.watermedia.natives.ffmpeg.global.avutil.*;

/**
 * FFmpeg's decoder of one track, picture or sound. {@link #open(MediaInfo.Track)} decodes in software into RAM; a {@link Target}
 * adds the GPU, down to RAM or on the device of an engine, and keeps every picture where it was decoded. Times come out in
 * milliseconds of the track. {@link #floor(long)} works from any thread.
 */
public final class FFDecoder extends Decoder {
    private static final Marker IT = MarkerManager.getMarker(FFDecoder.class.getSimpleName());
    private static final int MAX_THREADS = ThreadTool.processors() / 2;

    // FLOOR: NONE AT ALL, AND HOW FAR BEFORE IT A PACKET DECODES WITHOUT ITS NON-REFERENCE FRAMES
    private static final long NO_FLOOR = Long.MIN_VALUE;
    private static final long SKIP_MARGIN_MS = 1_000L;

    private static final int MAX_ERRORS = 100; // ERRORS IN A ROW A CODEC MAY GIVE WITHOUT A FRAME BEFORE IT IS ASKED FOR NO MORE
    private static final int MAX_SENT = 128;   // PACKETS KEPT FOR THE SOFTWARE DECODER THAT MAY REPLACE A DEVICE

    // HW DECODE HEALTH: FALL BACK TO SOFTWARE WHEN THE GPU PATH MISBEHAVES. SOME DRIVERS (NOTABLY AMD D3D11VA) DECODE FINE
    // BUT STALL ON THE GPU→CPU FRAME TRANSFER, MAKING HW DECODE SLOWER THAN SOFTWARE
    private static final int DEVICE_FAIL_LIMIT = 30;         // DEVICE ERRORS IN A ROW ONCE IT DECODED, BEFORE THAT THE FIRST ONE IS ENOUGH
    private static final int TRANSFER_FAIL_LIMIT = 30;       // TRANSFER FAILURES IN A ROW
    private static final int TRANSFER_WINDOW = 120;          // FRAMES PER PERFORMANCE EVALUATION
    private static final double TRANSFER_BUDGET_RATIO = 0.75; // MAX AVG TRANSFER TIME VS FRAME DURATION

    // HARDWARE DEVICE TYPES, TRIED IN THIS ORDER WHEN THE ENGINE'S VULKAN DEVICE DOES NOT TAKE THE STREAM. NVIDIA, INTEL, AMD, THE ONES
    // OF EACH SYSTEM, AND THE GENERIC GPU PATH LAST ON PURPOSE
    private static final int[] DEVICES = {
            AV_HWDEVICE_TYPE_CUDA, AV_HWDEVICE_TYPE_QSV, AV_HWDEVICE_TYPE_AMF, AV_HWDEVICE_TYPE_OHCODEC,
            AV_HWDEVICE_TYPE_D3D11VA, AV_HWDEVICE_TYPE_D3D12VA, AV_HWDEVICE_TYPE_VIDEOTOOLBOX, AV_HWDEVICE_TYPE_VAAPI,
            AV_HWDEVICE_TYPE_VDPAU, AV_HWDEVICE_TYPE_DRM, AV_HWDEVICE_TYPE_MEDIACODEC, AV_HWDEVICE_TYPE_VULKAN
    };

    private final FFTrack source;
    private final Target target;
    private final Warnings warnings;
    private final boolean sound;
    private final long frameUs; // ONE FRAME AT THE RATE OF THE TRACK, A THIRTIETH OF A SECOND WITHOUT A PLAUSIBLE ONE
    private final AVFrame temp;
    private final FFResampler resampler;
    private AVCodecContext context;

    // GPU
    private volatile AVBufferRef device;
    private int deviceFormat = AV_PIX_FMT_NONE;
    private final VkPool pool = new VkPool(); // OF THE FRAMES THAT STAY THERE
    private volatile boolean vulkan;    // FRAMES STAY ON THE DEVICE OF THE ENGINE
    private volatile boolean filtering; // LIBPLACEBO TURNS THEM INTO RGBA THERE
    private Placebo placebo;            // ONE GRAPH PER DECODER POOL, REBUILT AFTER A SEEK SO NO FRAME OF THE POSITION BEFORE LEAVES IT
    private boolean placeboDrained;
    // WHAT THE GRAPH TOOK AND DID NOT GIVE YET, AS IT WAS DECODED: ONE THAT FAILS KEEPS ITS FRAMES, WHICH GO OUT LIKE THIS
    private final ArrayDeque<VkFrame> inside = new ArrayDeque<>();
    private int deviceFails, transferFails, transfers;
    private long transferNs;

    // INPUT: WHAT THE CODEC REFUSED FOR NOW, AND WHAT A DEVICE TOOK SINCE ITS LAST FRAME
    private final ArrayDeque<Input> waiting = new ArrayDeque<>();
    private final ArrayDeque<Input> sent = new ArrayDeque<>();
    private boolean fed;                      // THE CODEC TOOK SOMETHING SINCE THE LAST FLUSH
    private boolean draining, drained, ended; // null CAME, THE CODEC TOOK IT, AND IT GAVE ITS LAST FRAME
    private boolean kept;                     // temp HOLDS SOUND THAT IS NOT CONVERTED YET

    // OUTPUT
    private volatile long floorMs = NO_FLOOR;
    private volatile long decoded;
    private long nextUs = Long.MIN_VALUE; // WHERE A FRAME WITHOUT A TIMESTAMP GOES
    private boolean closed;

    // ANOMALY LATCHES
    private boolean damageWarned, placeboWarned, transferWarned, unusableWarned;

    private FFDecoder(final MediaInfo.Track track, final Target target, final Warnings warnings) throws IOException {
        super(track);
        if (!CodecsAPI.ffmpegLoaded()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFDEC_NO_FFMPEG) + "Failed to open the decoder due to unavailable FFmpeg");
        this.source = FFTrack.of(track);
        this.temp = av_frame_alloc();
        this.resampler = new FFResampler();
        this.target = target;
        this.warnings = warnings;
        this.sound = track.kind() == MediaType.AUDIO;
        this.frameUs = track.fps() > 0f ? Math.round(1_000_000.0 / track.fps()) : 1_000_000L / 30L;
        try {
            this.start();
        } catch (final IOException | RuntimeException | Error e) {
            this.close();
            throw e;
        }
    }

    // PUBLIC API
    /** Opens a software decoder that delivers pictures in RAM, or sound. */
    public static FFDecoder open(final MediaInfo.Track track) throws IOException { return new FFDecoder(track, Target.RAM, new Warnings()); }

    /** Opens a decoder on a target, adding what goes wrong to {@code warnings}. */
    public static FFDecoder open(final MediaInfo.Track track, final Target target, final Warnings warnings) throws IOException { return new FFDecoder(track, target, warnings); }

    @Override
    public synchronized void packet(final Packet packet) throws IOException {
        if (packet == null) {
            this.checkOpen();
            this.draining = true;
        } else {
            try {
                this.checkOpen();
                if (this.draining) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_DRAINED) + "Failed to feed the packet, the decoder was drained, call flush() first");
            } catch (final IllegalStateException e) {
                packet.close();
                throw e;
            }
            final long timeMs = packet.decodeMs();
            final boolean corrected = packet instanceof final FFPacket own && own.corrected();
            this.waiting.add(new Input(FFPacket.take(packet, this.source), timeMs, corrected));
        }
        this.feed();
    }

    /** Returns the next picture, a {@link Frame} for the public decoder and a {@link FFFrame} or {@link VkFrame} for one with a target. */
    @Override
    public synchronized IFrame frame() throws IOException {
        if (this.sound) return super.frame();
        this.checkOpen();
        final VirtualFrame next = this.next();
        if (next == null || this.target.virtual()) return next;
        try (next) { return next.download(); }
    }

    @Override
    public synchronized Samples samples() throws IOException {
        if (!this.sound) return super.samples();
        this.checkOpen();
        while (this.kept || this.receive()) try {
            this.kept = false;
            final int rate = this.temp.sample_rate();
            final int channels = this.temp.ch_layout().nb_channels();
            final int count = this.temp.nb_samples();
            if (rate <= 0 || channels <= 0 || this.temp.format() == AV_SAMPLE_FMT_NONE) {
                if (!this.unusableWarned) LOGGER.warn(IT, "Sound with unusable parameters is skipped: {}ch {}Hz fmt={}", channels, rate, this.temp.format());
                this.unusableWarned = true;
                continue;
            }
            if (count <= 0) continue;

            // SOUND THAT CHANGES ITS RATE MIDWAY WAITS HERE UNTIL WHAT IS LEFT OF THE ONE BEFORE IS OUT
            final Samples rest = this.rest(this.temp);
            if (rest != null) {
                this.kept = true;
                return rest;
            }

            final long stamp = this.stamp();
            final long us = stamp != AV_NOPTS_VALUE ? this.source.us(stamp) : this.nextUs == Long.MIN_VALUE ? 0L : this.nextUs;
            this.nextUs = us + count * 1_000_000L / rate;
            // SOUND THAT ENDS BEFORE THE FLOOR IS DROPPED BEFORE ANYTHING CONVERTS IT
            if (Math.floorDiv(this.nextUs, 1_000L) <= this.floorMs) continue;

            // THE SOURCE'S OWN TYPE, RATE AND CHANNELS WITHIN WHAT Samples TAKES. INTERLEAVED SOUND ALREADY IN THE ENGINE'S ORDER IS ONLY COPIED
            final SampleType own = FFTool.sampleType(this.temp.format());
            final SampleType type = own == null ? SampleType.S32 : own; // 64-BIT INTEGERS
            final int out = Math.min(channels, 8);
            final int outRate = Math.max(4_000, Math.min(384_000, rate));
            boolean ordered = this.temp.ch_layout().order() == AV_CHANNEL_ORDER_UNSPEC;
            if (!ordered) {
                final AVChannelLayout engine = new AVChannelLayout();
                FFTool.layout(engine, channels);
                ordered = av_channel_layout_compare(this.temp.ch_layout(), engine) == 0;
                av_channel_layout_uninit(engine);
            }
            final long heldUs = this.resampler.heldUs(); // COMES OUT FIRST, SO THE BLOCK STARTS THAT MUCH EARLIER
            final ByteBuffer pcm;
            if (own != null && ordered && out == channels && outRate == rate && av_sample_fmt_is_planar(this.temp.format()) == 0) {
                final int bytes = Math.multiplyExact(count, channels * type.bytes());
                pcm = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
                pcm.put(0, this.temp.data(0).limit(bytes).asBuffer(), 0, bytes);
            } else {
                pcm = this.resampler.pcm(this.temp, type, outRate, out);
            }
            if (pcm.hasRemaining()) return new Samples(pcm, type, outRate, out, Math.floorDiv(us - heldUs, 1_000L));
        } finally {
            if (!this.kept) av_frame_unref(this.temp);
        }
        return this.ended ? this.rest(null) : null;
    }

    /** Drops what the codec holds, after a seek, and the floor with it. A drained decoder takes packets again. */
    @Override
    public synchronized void flush() {
        this.checkOpen();
        if (this.fed || this.drained) avcodec.avcodec_flush_buffers(this.context);
        this.drop(this.waiting);
        this.drop(this.sent);
        this.unfilter();
        this.placeboDrained = false;
        this.resampler.flush();
        av_frame_unref(this.temp);
        this.kept = false;
        this.fed = this.draining = this.drained = this.ended = false;
        this.floorMs = NO_FLOOR;
        this.nextUs = Long.MIN_VALUE;
    }

    @Override
    public synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        this.drop(this.waiting);
        this.drop(this.sent);
        this.unfilter();
        this.pool.close();
        // FLUSH BEFORE FREE: A FRAME-THREADED DECODER INTERRUPTED MID-DECODE CAN LEAVE ITS ASYNC PIPELINE UNBALANCED, TRIPPING
        // av_assert0(fctx->async_lock) IN pthread_frame.c. FLUSHING DRAINS THE WORKER THREADS AND RESETS THAT STATE FIRST
        if (this.context != null) {
            if (this.fed || this.drained) avcodec.avcodec_flush_buffers(this.context);
            avcodec.avcodec_free_context(this.context);
        }
        this.context = null;
        if (this.device != null) av_buffer_unref(this.device);
        this.device = null;
        this.vulkan = false;
        this.resampler.close();
        av_frame_free(this.temp);
    }

    // INTERNAL API
    /** Drops what ends before {@code ms} as it decodes, before it leaves the GPU, until the next {@link #flush()}. */
    public void floor(final long ms) { this.floorMs = ms; }

    /** Returns whether everything fed was decoded and delivered after a drain. */
    public synchronized boolean ended() { return this.ended && !this.kept && (this.placebo == null || this.placeboDrained) && this.inside.isEmpty(); }

    /** Returns how many pictures or blocks came out of the codec, the ones a floor dropped included. */
    public long decoded() { return this.decoded; }

    /** Returns whether a GPU decodes. */
    public boolean hardware() { return this.device != null; }
    /** Returns whether the pictures stay on the device of the engine. */
    public boolean vulkan() { return this.vulkan; }
    /** Returns whether libplacebo converts them there. */
    public boolean filters() { return this.vulkan && this.filtering; }

    /** Returns a video decoder that emits frames without an accelerator, or {@code fallback} when the default one of the codec already does. */
    public static AVCodec software(final int codecId, final AVCodec fallback) {
        // THE NATIVE av1 DECODER IS A HWACCEL HOST THAT EMITS NO FRAMES WITHOUT AN ACCELERATOR: libdav1d, THEN libaom-av1.
        // EVERY OTHER CODEC OF THE BUNDLED FFMPEG DEFAULTS TO A NATIVE SOFTWARE DECODER
        if (codecId != AV_CODEC_ID_AV1) return fallback;
        final AVCodec dav1d = avcodec_find_decoder_by_name("libdav1d");
        if (!FFTool.isNull(dav1d)) return dav1d;
        final AVCodec aom = avcodec_find_decoder_by_name("libaom-av1");
        return FFTool.isNull(aom) ? fallback : aom;
    }

    // SETUP
    private void start() throws IOException {
        final int id = this.source.parameters().codec_id();
        final AVCodec codec = avcodec_find_decoder(id);
        if (FFTool.isNull(this.temp)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEC_FRAME_ALLOC) + "Failed to allocate the frame of the decoder");

        // A COVER IS ONE STILL PICTURE, NOT WORTH A DEVICE. THE JPEG ACCELERATORS (NVDEC, VA-API) TAKE BASELINE FRAMES ONLY
        // AND FAIL A PROGRESSIVE ONE, WHICH FFMPEG STILL HANDS THEM
        final boolean fit = !this.sound && !this.track.cover() && (id != AV_CODEC_ID_MJPEG || this.source.parameters().profile() == AV_PROFILE_MJPEG_HUFFMAN_BASELINE_DCT);
        if (this.target.hardware() && WaterMediaConfig.codecs.ffmpeg.hardwareAccel && fit && !FFTool.isNull(codec) && this.accelerate(codec)) return;

        final AVCodec chosen = this.sound ? codec : software(id, codec);
        if (FFTool.isNull(chosen)) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFDEC_MISSING) + "Failed to open the decoder, FFmpeg has none for " + this.track.codec());
        this.context = this.create(chosen, null);
        LOGGER.debug(IT, "Decoding {} in software with {}", this.track, FFTool.string(chosen.name(), "?"));
    }

    // THE ENGINE'S VULKAN DEVICE (OR ITS TWIN) FIRST: ITS FRAMES STAY ON THE GPU, EVERY OTHER ACCELERATOR DOWNLOADS THEM TO RAM. LIBPLACEBO
    // TURNS ANY POOL INTO RGBA THERE. WITHOUT IT ONLY 4:2:0 STREAMS QUALIFY, WHOSE POOLS (NV12, P010) THE ENGINE SAMPLES ITSELF
    private boolean accelerate(final AVCodec codec) {
        final AVCodecHWConfig shared = this.target.vulkan() == null ? null : config(codec, AV_HWDEVICE_TYPE_VULKAN);
        final Device engine = shared == null ? null : this.target.vulkan().apply(this.source.parameters().codec_id());
        if (engine != null) {
            final int layout = this.source.parameters().format();
            final boolean sampled = engine.filters() || layout == AV_PIX_FMT_YUV420P || layout == AV_PIX_FMT_YUVJ420P || layout == AV_PIX_FMT_YUV420P10LE;
            if (!sampled) av_buffer_unref(engine.ref());
            else if (this.accelerate(codec, shared, engine.ref())) {
                this.filtering = engine.filters();
                this.vulkan = true;
                return true;
            }
        }
        for (final int type: DEVICES) {
            final AVCodecHWConfig config = config(codec, type);
            if (config == null) continue;
            final AVBufferRef ref = new AVBufferRef();
            if (av_hwdevice_ctx_create(ref, type, (String) null, null, 0) < 0) {
                ref.releaseReference();
                continue;
            }
            if (this.accelerate(codec, config, ref)) return true;
        }
        return false;
    }

    // OPENS THE DECODER ON A DEVICE REFERENCE IT OWNS FROM HERE ON. FALSE LEAVES NOTHING OPEN
    private boolean accelerate(final AVCodec codec, final AVCodecHWConfig config, final AVBufferRef ref) {
        final String type = FFTool.string(av_hwdevice_get_type_name(config.device_type()), config.device_type());
        try {
            this.context = this.create(codec, ref);
            this.device = ref;
            this.deviceFormat = config.pix_fmt();
            LOGGER.debug(IT, "Decoding {} on {}", this.track, type);
            return true;
        } catch (final IOException e) {
            LOGGER.debug(IT, "{} does not decode {}", type, this.track, e);
            av_buffer_unref(ref);
            return false;
        }
    }

    // AN OPEN CONTEXT, ON A DEVICE OR IN SOFTWARE WITH A THREAD POOL SIZED TO THE FRAME AREA
    private AVCodecContext create(final AVCodec codec, final AVBufferRef ref) throws IOException {
        final AVCodecContext created = avcodec.avcodec_alloc_context3(codec);
        if (FFTool.isNull(created)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEC_ALLOC) + "Failed to allocate the decoder of " + this.track.codec());
        int result = avcodec_parameters_to_context(created, this.source.parameters());
        if (result >= 0) {
            // WITH IT THE CODEC MOVES THE TIME OF WHAT IT TRIMS FROM THE START OF A SONG
            created.pkt_timebase(this.source.timeBase());
            if (ref != null) {
                created.hw_device_ctx(av_buffer_ref(ref));
            } else if (!this.sound) {
                final long pixels = (long) created.width() * created.height();
                created.thread_count(Math.max(1, this.target.threads() > 0 ? this.target.threads()
                        : pixels <= 921_600L ? Math.min(2, MAX_THREADS) : pixels <= 2_073_600L ? Math.min(4, MAX_THREADS) : pixels <= 3_686_400L ? Math.min(6, MAX_THREADS) : MAX_THREADS));
                created.thread_type(AVCodecContext.FF_THREAD_FRAME | AVCodecContext.FF_THREAD_SLICE);
            }
            result = avcodec.avcodec_open2(created, codec, (PointerPointer<?>) null);
        }
        if (result >= 0) return created;
        avcodec.avcodec_free_context(created);
        throw FFTool.failure("avcodec_open2 (" + FFTool.string(codec.name(), "decoder") + ")", result);
    }

    // DECODING
    // GIVES THE CODEC WHAT WAITS UNTIL IT REFUSES MORE, THE DRAIN BEHIND EVERYTHING ELSE. FALSE WHEN IT TOOK NOTHING
    private boolean feed() {
        boolean took = false;
        while (!this.waiting.isEmpty()) {
            final Input input = this.waiting.peek();
            // FAR BEFORE THE FLOOR ONLY THE FRAMES OTHER FRAMES NEED ARE DECODED: H.264, HEVC AND VP8 SKIP THE REST, VP9 AND AV1 DECODE
            // EVERY ONE REGARDLESS. A CLOCK THAT JUMPED MAY NAME OTHER FRAMES, SO IT TURNS THIS OFF
            final long floor = this.floorMs;
            if (!this.sound) this.context.skip_frame(floor != NO_FLOOR && !input.corrected() && input.timeMs() != Frame.NO_TIME && input.timeMs() < floor - SKIP_MARGIN_MS
                    ? AVDISCARD_NONREF : AVDISCARD_DEFAULT);
            final int result = avcodec.avcodec_send_packet(this.context, input.packet());
            if (result == AVERROR_EAGAIN()) return took;
            if (this.leaves(result)) continue;
            this.waiting.poll();
            this.fed = took = true;
            if (result < 0) this.damaged(result);
            // THE SOFTWARE DECODER THAT MAY REPLACE A DEVICE GETS WHAT GAVE NO FRAME YET
            if (result >= 0 && this.device != null) {
                this.sent.add(input);
                if (this.sent.size() > MAX_SENT) avcodec.av_packet_free(this.sent.poll().packet());
            } else avcodec.av_packet_free(input.packet());
        }
        if (!this.draining || this.drained) return took;
        // DELAYED DECODERS (libdav1d, THE NATIVE av1) RELEASE THEIR REORDER WINDOW ONLY ONCE DRAINED
        if (avcodec.avcodec_send_packet(this.context, null) == AVERROR_EAGAIN()) return took;
        return this.drained = true;
    }

    // THE NEXT FRAME OF THE CODEC INTO temp, OR FALSE WHEN IT NEEDS MORE OR GAVE ITS LAST ONE. A DAMAGED PACKET COSTS ONLY ITS FRAMES
    private boolean receive() {
        for (int errors = 0; errors < MAX_ERRORS;) {
            this.feed();
            final int result = avcodec.avcodec_receive_frame(this.context, this.temp);
            if (result >= 0) {
                this.decoded++;
                this.deviceFails = 0;
                this.drop(this.sent);
                return true;
            }
            if (result == AVERROR_EOF) {
                this.ended = this.draining;
                return false;
            }
            if (result == AVERROR_EAGAIN()) {
                // WHAT WAITED FITS NOW THAT IT GAVE EVERYTHING
                if (!this.feed()) return false;
                continue;
            }
            if (this.leaves(result)) continue;
            this.damaged(result);
            errors++;
        }
        return false;
    }

    // THE NEXT PICTURE THAT ENDS AFTER THE FLOOR, WHEREVER IT LIVES, OR NULL
    private VirtualFrame next() throws IOException {
        while (true) {
            // WHAT LIBPLACEBO HAS READY GOES FIRST
            final VkFrame filtered = this.filtered();
            if (filtered != null) return filtered;
            if (!this.receive()) {
                // THE DRAINED CODEC LEAVES THE FRAMES LIBPLACEBO STILL HOLDS TO TIME THEM
                if (!this.ended || this.placebo == null || this.placeboDrained) return null;
                this.placeboDrained = true;
                final int pushed = this.placebo.push(null);
                if (pushed < 0) this.unfilter(pushed);
                continue;
            }
            try {
                final VirtualFrame picture = this.picture();
                if (picture != null) return picture;
            } finally {
                av_frame_unref(this.temp);
            }
        }
    }

    // WHAT A CONVERTER BETWEEN TWO RATES HELD BACK, BEFORE A FRAME THAT NEEDS ANOTHER ONE OR AT THE END, OR NULL
    private Samples rest(final AVFrame frame) throws IOException {
        final long heldUs = this.resampler.heldUs();
        final Samples rest = this.resampler.rest(frame);
        return rest == null ? null : new Samples(rest.pcm(), rest.type(), rest.sampleRate(), rest.channels(), Math.floorDiv(this.nextUs - heldUs, 1_000L));
    }

    // THE NEXT FRAME LIBPLACEBO HAS READY, OR NULL. A GRAPH THAT FAILS MID-STREAM WOULD SWALLOW EVERY LATER FRAME, SO IT GOES
    private VkFrame filtered() throws IOException {
        final int pulled = this.placebo == null ? AVERROR_EOF : this.placebo.pull(this.temp);
        if (pulled >= 0) {
            // THE GRAPH RETIMES pts IN ITS OWN TIME BASE
            final long timeMs = (long) Math.floor(this.temp.pts() * this.placebo.timeBase * 1_000.0 + 1e-6);
            final FFTool.Pixels pixels = FFTool.pixels(new AVHWFramesContext(this.temp.hw_frames_ctx().data()).sw_format());
            while (!this.inside.isEmpty() && this.inside.peek().timeMs() <= timeMs) this.inside.poll().close();
            try {
                final long pool = this.placebo.output.of(this.temp);
                return new VkFrame(this.moved(this.temp), pool, pixels.format(), pixels.bits(), Colorimetry.SRGB, timeMs, this.track.fps() > 0f ? this.frameUs / 1_000L : 0L);
            } finally {
                av_frame_unref(this.temp);
            }
        }
        if (pulled != AVERROR_EAGAIN() && pulled != AVERROR_EOF) this.unfilter(pulled);
        return this.placebo == null ? this.inside.poll() : null;
    }

    // temp AS THE ENGINE SAMPLES IT, WITH A REFERENCE OF ITS OWN, OR NULL WHEN NO PixelFormat NAMES ITS POOL
    private VkFrame sampled(final long pool, final long timeMs, final long durationMs) throws IOException {
        final int layout = new AVHWFramesContext(this.temp.hw_frames_ctx().data()).sw_format();
        final FFTool.Pixels pixels = FFTool.pixels(layout);
        if (pixels == null) return null;
        final AVFrame own = av_frame_clone(this.temp);
        if (FFTool.isNull(own)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEC_CLONE) + "Failed to reference the decoded picture due to no memory");
        return new VkFrame(own, pool, pixels.format(), pixels.bits(), this.color(this.temp, layout), timeMs, durationMs);
    }

    // WHAT temp HOLDS AS A PICTURE, OR NULL WHEN IT WAS DROPPED OR WENT INTO THE GRAPH
    private VirtualFrame picture() throws IOException {
        // EVERY FRAME COUNTS, DROPPED OR NOT, SO A POOL THE CODEC LEFT IS LET GO WITH THE FIRST ONE OF THE NEXT
        final long pool = this.vulkan && this.temp.format() == AV_PIX_FMT_VULKAN ? this.pool.of(this.temp) : 0L;
        // A MISSING TIMESTAMP FOLLOWS THE FRAME BEFORE. A COVER HAS NONE, SO NO SEEK EVER LEAVES IT BEHIND
        final long stamp = this.stamp();
        final boolean timed = stamp != AV_NOPTS_VALUE;
        final long us = timed ? this.source.us(stamp) : this.nextUs == Long.MIN_VALUE ? 0L : this.nextUs;
        final long lengthUs = this.temp.duration() > 0 ? this.source.us(this.temp.duration()) : this.frameUs;
        this.nextUs = us + lengthUs;
        // A FRAME THAT ENDS BEFORE THE FLOOR GOES NO FURTHER: IT NEVER LEAVES THE GPU
        if (!this.track.cover() && Math.floorDiv(this.nextUs, 1_000L) <= this.floorMs) return null;
        final long timeMs = this.track.cover() ? Frame.NO_TIME : Math.floorDiv(us, 1_000L);
        final long durationMs = this.temp.duration() > 0 || this.track.fps() > 0f ? lengthUs / 1_000L : 0L;

        final int layout = this.temp.format();
        if (this.vulkan && layout == AV_PIX_FMT_VULKAN) {
            // A FRAME WITHOUT ANY TIMESTAMP STAYS OUT OF THE GRAPH, WHICH ORDERS FRAMES BY pts. THE ENGINE CONVERTS IT ITSELF
            if (this.filtering && timed) {
                // ANOTHER POOL (THE STREAM CHANGED ITS SIZE) NEEDS ANOTHER GRAPH. WHAT THE OLD ONE HELD, AND THIS FRAME BEHIND IT, GO OUT AS DECODED
                if (this.placebo != null && this.placebo.pool != this.temp.hw_frames_ctx().data().address()) {
                    this.placebo.close();
                    this.placebo = null;
                    final VkFrame plain = this.sampled(pool, timeMs, durationMs);
                    if (plain != null) this.inside.add(plain);
                    if (plain != null) return null;
                }
                try {
                    if (this.placebo == null) this.placebo = Placebo.open(this.temp, this.device, this.source.timeBase());
                } catch (final IllegalStateException e) {
                    if (!this.placeboWarned) LOGGER.warn(IT, "Decoded frames keep the engine's own conversion: libplacebo is unavailable on this device", e);
                    this.placeboWarned = true;
                    this.filtering = false;
                }
                if (this.placebo != null) {
                    this.temp.pts(stamp);
                    final VkFrame plain = this.sampled(pool, timeMs, durationMs);
                    final int pushed = this.placebo.push(this.temp);
                    if (plain != null) this.inside.add(plain);
                    if (pushed < 0) this.unfilter(pushed);
                    return null; // next() GOES ON WITH WHAT THE GRAPH GIVES, OR WITH THE FRAME AS IT IS
                }
            }
            final VkFrame plain = this.sampled(pool, timeMs, durationMs);
            if (plain != null && (this.placebo != null || this.inside.isEmpty())) return plain;
            if (plain != null) {
                this.inside.add(plain); // BEHIND WHAT A GRAPH THAT FAILED LEFT
                return null;
            }
        }
        if (this.device == null || layout != this.deviceFormat) return this.ram(this.temp, timeMs, durationMs, us);

        // DOWN TO RAM
        final long started = System.nanoTime();
        final AVFrame transfer = av_frame_alloc();
        if (FFTool.isNull(transfer)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEC_TRANSFER_ALLOC) + "Failed to allocate the frame a GPU picture comes down to");
        try {
            final int result = FFFrame.transfer(this.temp, transfer);
            if (result < 0) {
                if (!this.transferWarned) LOGGER.warn(IT, "Failed to transfer a frame from the GPU: {}", FFTool.error(result));
                this.transferWarned = true;
                if (++this.transferFails < TRANSFER_FAIL_LIMIT) return null;
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFDEC_TRANSFER) + "Failed to transfer GPU frames {} times in a row, falling back to software decoding", this.transferFails);
                this.transferFails = 0;
                this.fallback();
                return null;
            }
            this.transferFails = 0;
            this.transferNs += System.nanoTime() - started;
            final VirtualFrame picture = this.ram(transfer, timeMs, durationMs, us);
            // WHEN THE TRANSFER ALONE EATS THE FRAME BUDGET, SOFTWARE DECODING IS FASTER, SO EVERY WINDOW OF FRAMES IS EVALUATED
            if (++this.transfers >= TRANSFER_WINDOW) {
                final double averageUs = this.transferNs / 1_000.0 / this.transfers;
                this.transferNs = 0L;
                this.transfers = 0;
                if (averageUs > this.frameUs * TRANSFER_BUDGET_RATIO) {
                    LOGGER.warn(IT, "GPU frame transfer too slow (avg {} us of a {} us frame), falling back to software decoding", (long) averageUs, this.frameUs);
                    this.fallback();
                }
            }
            return picture;
        } finally {
            av_frame_free(transfer);
        }
    }

    // A FRAME IN SYSTEM MEMORY AS A PICTURE THAT TAKES ITS REFERENCE, CONVERTED WHEN NO PixelFormat NAMES ITS LAYOUT
    private FFFrame ram(final AVFrame frame, final long timeMs, final long durationMs, final long timeUs) throws IOException {
        final int layout = frame.format();
        final FFTool.Pixels pixels = FFTool.pixels(layout);
        final Colorimetry color = this.color(frame, layout);
        if (pixels != null) return new FFFrame(this.moved(frame), pixels.format(), pixels.bits(), color, timeMs, durationMs, timeUs);
        final AVPixFmtDescriptor descriptor = av_pix_fmt_desc_get(layout);
        return this.resampler.plain(frame, color, !FFTool.isNull(descriptor) && descriptor.comp(0).depth() > 8, timeMs, durationMs, timeUs);
    }

    private AVFrame moved(final AVFrame frame) throws IOException {
        final AVFrame kept = av_frame_alloc();
        if (FFTool.isNull(kept)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEC_OUTPUT_ALLOC) + "Failed to allocate the decoded picture");
        av_frame_move_ref(kept, frame);
        return kept;
    }

    private Colorimetry color(final AVFrame frame, final int layout) {
        return FFTool.color(layout, frame.width(), frame.height(), frame.colorspace(), frame.color_range(), frame.chroma_location(), frame.color_trc(), frame.color_primaries());
    }

    // THE BEST-EFFORT TIMESTAMP OF temp OR ITS pts, ONE OF WHICH THE OGG DEMUXER AND RAW STREAMS OFTEN LACK
    private long stamp() {
        final long best = this.temp.best_effort_timestamp();
        return best != AV_NOPTS_VALUE ? best : this.temp.pts();
    }

    private void damaged(final int code) {
        if (this.damageWarned) return;
        this.damageWarned = true;
        this.warnings.add(IT, WaterMedia.WARN_DECODER_DAMAGED, "Damaged parts of " + this.track + " were skipped (" + FFTool.error(code) + ")");
    }

    private void unfilter(final int code) {
        if (!this.placeboWarned) LOGGER.warn(IT, "libplacebo failed on a decoded frame ({}), frames keep the engine's own conversion", FFTool.error(code));
        this.placeboWarned = true;
        this.placebo.close();
        this.placebo = null;
        this.filtering = false;
    }

    // FALLS BACK TO SOFTWARE WHEN THE DEVICE FAILED FOR A REASON OF ITS OWN (NO MEMORY, A DRIVER ERROR), AT ONCE WHEN IT NEVER DECODED. INVALID
    // DATA IS THE STREAM'S FAULT: A LIVE ONE JOINED BETWEEN KEYFRAMES GIVES IT UNTIL THE NEXT, AND THE DEVICE DECODES IT FROM THERE
    private boolean leaves(final int code) {
        if (code >= 0 || this.device == null || code == AVERROR_EOF || code == AVERROR_INVALIDDATA) return false;
        if (++this.deviceFails != (this.decoded == 0 ? 1 : DEVICE_FAIL_LIMIT)) return false;
        LOGGER.warn(IT, "The GPU failed to decode ({}) after {} frames, falling back to software decoding", FFTool.error(code), this.decoded);
        return this.fallback();
    }

    // REPLACES THE DEVICE WITH A SOFTWARE DECODER, WHICH GETS WHAT THE DEVICE TOOK AND GAVE NO FRAME FOR. A FAILURE KEEPS THE DEVICE. PAST THE
    // FIRST FRAMES THE CURRENT GROUP IS LOST UNTIL THE NEXT KEYFRAME, ACCEPTABLE ON AN ALREADY FAILING PIPELINE
    private boolean fallback() {
        final int id = this.source.parameters().codec_id();
        final AVCodec codec = software(id, avcodec_find_decoder(id));
        if (FFTool.isNull(codec)) return false;
        final AVCodecContext fresh;
        try {
            fresh = this.create(codec, null);
        } catch (final IOException e) {
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFDEC_FALLBACK) + "Failed to open the software decoder that replaces the GPU", e);
            return false;
        }
        if (this.placebo != null) this.placebo.close();
        this.placebo = null;
        this.pool.close();
        avcodec.avcodec_free_context(this.context);
        this.context = fresh;
        av_buffer_unref(this.device);
        this.device = null;
        this.deviceFormat = AV_PIX_FMT_NONE;
        this.vulkan = false;
        while (!this.sent.isEmpty()) this.waiting.addFirst(this.sent.pollLast());
        this.fed = this.drained = false;
        LOGGER.info(IT, "Software decoding fallback active");
        return true;
    }

    // LETS THE GRAPH GO WITH WHAT IT HOLDS
    private void unfilter() {
        if (this.placebo != null) this.placebo.close();
        this.placebo = null;
        for (VkFrame frame; (frame = this.inside.poll()) != null;) frame.close();
    }

    private void drop(final ArrayDeque<Input> inputs) {
        for (Input input; (input = inputs.poll()) != null;) avcodec.av_packet_free(input.packet());
    }

    private void checkOpen() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_CLOSED) + "Failed to use the decoder, it is closed");
    }

    // UTILITY
    // THE CODEC'S CONFIGURATION THAT TAKES A DEVICE OF A TYPE, OR NULL
    private static AVCodecHWConfig config(final AVCodec codec, final int type) {
        for (int i = 0; ; i++) {
            final AVCodecHWConfig config = avcodec.avcodec_get_hw_config(codec, i);
            if (FFTool.isNull(config)) return null;
            if (config.device_type() == type && (config.methods() & avcodec.AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX) != 0) return config;
        }
    }

    // NESTED TYPES
    // A PACKET THIS DECODER OWNS, WHEN IT IS DECODED AND WHETHER ITS CLOCK WAS MOVED
    private record Input(AVPacket packet, long timeMs, boolean corrected) {}

    /** A Vulkan device reference, owned by the decoder that takes it, and whether libplacebo runs on it. */
    public record Device(AVBufferRef ref, boolean filters) {}

    /**
     * Where a decoder works and what it delivers.
     *
     * @param virtual  whether pictures come as {@link FFFrame} and {@link VkFrame} instead of packed {@link Frame}
     * @param hardware whether a GPU may decode, if the config allows it
     * @param threads  threads of a software decoder, 0 for as many as its size asks for
     * @param vulkan   gives the engine's Vulkan device for an FFmpeg codec id, or null, once the codec turns out to decode on one
     */
    public record Target(boolean virtual, boolean hardware, int threads, IntFunction<Device> vulkan) {
        /** Software decoding into packed frames. */
        public static final Target RAM = new Target(false, false, 0, null);
    }
}
