package org.watermedia.test.support;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.avcodec.AVCodec;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecContext;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIOContext;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

/** Media whose every picture shows its number as bars and whose every sound sample is its own place, so a test knows exactly what plays. */
public final class CountedMedia {
    /** Sound samples per second of a video, mono 16-bit. */
    public static final int RATE_HZ = 48_000;
    private static final int BITS = 12;
    private static final int BLOCK = 1_024;

    private CountedMedia() {}

    /**
     * Writes an MPEG-4 video in the format its extension names, with keyframes every {@code gop} pictures and {@code between} B-frames
     * in a row, and {@link #ramp} as PCM when it has sound; needs the FFmpeg natives.
     */
    public static Path video(final Path file, final int width, final int height, final int fps, final int frames, final int gop, final int between, final boolean sound) throws IOException {
        final AVCodec codec = avcodec.avcodec_find_encoder(avcodec.AV_CODEC_ID_MPEG4);
        final AVCodecContext encoder = avcodec.avcodec_alloc_context3(codec);
        final AVFormatContext muxer = new AVFormatContext(null);
        final AVFrame frame = avutil.av_frame_alloc();
        final AVPacket packet = avcodec.av_packet_alloc();
        try {
            encoder.width(width).height(height).pix_fmt(avutil.AV_PIX_FMT_YUV420P).time_base(avutil.av_make_q(1, fps)).framerate(avutil.av_make_q(fps, 1))
                    .gop_size(gop).max_b_frames(between).flags(encoder.flags() | avcodec.AV_CODEC_FLAG_QSCALE | (file.toString().endsWith(".ts") ? 0 : avcodec.AV_CODEC_FLAG_GLOBAL_HEADER)).global_quality(4 * avutil.FF_QP2LAMBDA);
            // A CUT OF THE SCENE WOULD ADD KEYFRAMES, AND EVERY PICTURE IS ONE
            avutil.av_opt_set(encoder, "sc_threshold", "1000000000", avutil.AV_OPT_SEARCH_CHILDREN);
            check(avcodec.avcodec_open2(encoder, codec, (PointerPointer<?>) null), "open the encoder");
            frame.format(avutil.AV_PIX_FMT_YUV420P).width(width).height(height);
            check(avutil.av_frame_get_buffer(frame, 0), "allocate a picture");
            check(avformat.avformat_alloc_output_context2(muxer, null, null, file.toAbsolutePath().toString()), "open the muxer");
            final AVStream picture = avformat.avformat_new_stream(muxer, null);
            check(avcodec.avcodec_parameters_from_context(picture.codecpar(), encoder), "describe the video");
            picture.time_base(encoder.time_base());
            final AVStream pcm = sound ? avformat.avformat_new_stream(muxer, null) : null;
            if (sound) {
                pcm.codecpar().codec_type(avutil.AVMEDIA_TYPE_AUDIO).codec_id(avcodec.AV_CODEC_ID_PCM_S16LE).format(avutil.AV_SAMPLE_FMT_S16).sample_rate(RATE_HZ).bits_per_coded_sample(16).block_align(2);
                avutil.av_channel_layout_default(pcm.codecpar().ch_layout(), 1);
                pcm.time_base(avutil.av_make_q(1, RATE_HZ));
            }
            final AVIOContext pb = new AVIOContext(null);
            check(avformat.avio_open(pb, file.toAbsolutePath().toString(), avformat.AVIO_FLAG_WRITE), "write " + file);
            muxer.pb(pb);
            check(avformat.avformat_write_header(muxer, (AVDictionary) null), "write the header");

            final long samples = (long) frames * RATE_HZ / fps;
            final byte[] row = new byte[width];
            long sent = 0L;
            for (int f = 0; f <= frames; f++) {
                if (f < frames) {
                    check(avutil.av_frame_make_writable(frame), "write a picture");
                    for (int x = 0; x < width; x++) row[x] = (byte) ((f >> x * BITS / width & 1) == 1 ? 235 : 16);
                    for (int y = 0; y < height; y++) frame.data(0).getPointer((long) y * frame.linesize(0)).put(row, 0, width);
                    for (int p = 1; p < 3; p++) BytePointer.memset(frame.data(p), 128, (long) frame.linesize(p) * ((height + 1) / 2));
                    frame.pts(f).quality(4 * avutil.FF_QP2LAMBDA).pict_type(avutil.AV_PICTURE_TYPE_NONE);
                }
                check(avcodec.avcodec_send_frame(encoder, f < frames ? frame : null), "encode a picture");
                while (avcodec.avcodec_receive_packet(encoder, packet) >= 0) {
                    packet.stream_index(0).duration(1);
                    avcodec.av_packet_rescale_ts(packet, encoder.time_base(), picture.time_base());
                    check(avformat.av_interleaved_write_frame(muxer, packet), "write a video packet");
                }
                for (; sound && sent < samples && (f == frames || sent * fps < (long) (f + 1) * RATE_HZ); sent += BLOCK) {
                    final int count = (int) Math.min(BLOCK, samples - sent);
                    check(avcodec.av_new_packet(packet, count * 2), "allocate a sound packet");
                    packet.data().put(ramp(sent, count), 0, count * 2);
                    packet.stream_index(1).pts(sent).dts(sent).duration(count).flags(avcodec.AV_PKT_FLAG_KEY);
                    avcodec.av_packet_rescale_ts(packet, avutil.av_make_q(1, RATE_HZ), pcm.time_base());
                    check(avformat.av_interleaved_write_frame(muxer, packet), "write a sound packet");
                }
            }
            check(avformat.av_write_trailer(muxer), "write the trailer");
            return file;
        } finally {
            avcodec.av_packet_free(packet);
            avutil.av_frame_free(frame);
            avcodec.avcodec_free_context(encoder);
            if (!muxer.isNull()) {
                final AVIOContext pb = muxer.pb();
                if (pb != null && !pb.isNull()) avformat.avio_close(pb);
                muxer.pb(null);
                avformat.avformat_free_context(muxer);
            }
        }
    }

    /** Writes the same pictures as an H.264 video without sound, which a GPU decodes; needs the FFmpeg natives. */
    public static Path h264(final Path file, final int width, final int height, final int fps, final int frames) throws IOException {
        try (final Muxer writer = CodecsAPI.muxer(Muldex.MP4, file)) {
            writer.video(width, height, fps, Codec.H264);
            final ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
            for (int f = 0; f < frames; f++) {
                for (int i = 0; i < width * height * 4; i++) pixels.put(i, i % 4 == 3 || (f >> i / 4 % width * BITS / width & 1) == 1 ? (byte) 0xFF : 0);
                writer.frame(Frame.of(pixels.clear(), width, height, PixelFormat.BGRA));
            }
        }
        return file;
    }

    /** Returns {@code count} mono 16-bit little-endian samples from the place {@code first}, each of which is its place modulo 65536. */
    public static byte[] ramp(final long first, final int count) {
        final ByteBuffer pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) pcm.putShort((short) (first + i));
        return pcm.array();
    }

    /** Returns the number a picture shows, from its first plane of {@code height} rows, one byte per pixel or BGRA. */
    public static int number(final ByteBuffer plane, final int width, final int height) {
        final int stride = plane.remaining() / height;
        final int texel = stride >= width * 4 ? 4 : 1;
        int number = 0;
        for (int bit = 0; bit < BITS; bit++) {
            final int x = (2 * bit + 1) * width / (2 * BITS);
            if ((plane.get(plane.position() + height / 2 * stride + x * texel) & 0xFF) > 125) number |= 1 << bit;
        }
        return number;
    }

    private static void check(final int result, final String what) throws IOException {
        if (result < 0) throw new IOException("Failed to " + what + ": " + result);
    }
}
