package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Reads what a source holds without decoding it. */
public final class FFProbe {
    // BITRATE MEASURE OF AN INPUT THAT STATES NONE (HLS): A FEW WINDOWS SPREAD OVER THE MEDIA
    private static final int WINDOWS = 3;
    private static final long WINDOW_US = 4_000_000L;
    private static final long WINDOW_BYTES = 12L * 1_024 * 1_024;
    private static final long MIN_SPAN_US = 500_000L; // A SHORTER SPAN SAYS NOTHING ABOUT THE AVERAGE

    private FFProbe() {}

    // INTERNAL API
    /** Returns what an open source holds and closes it. */
    public static MediaInfo probe(final FFSource source) throws IOException {
        try (final FFDemuxer demuxer = new FFDemuxer(source)) { return demuxer.info(); }
    }

    /** Returns what an address holds, with the bitrate of its main tracks measured from the media when nothing states it; {@code abort} may be null. */
    public static MediaInfo probe(final URI uri, final HttpHeaders headers, final FFAbort abort) throws IOException {
        final FFSource source = FFSource.open(uri, headers, abort);
        try (final FFDemuxer demuxer = new FFDemuxer(source)) {
            final MediaInfo info = demuxer.info();
            final FFTrack video = (FFTrack) info.video();
            final FFTrack audio = (FFTrack) info.audio();
            final AVFormatContext context = source.context();

            // THE STREAM'S OWN, ELSE WHAT THE FILE SIZE LEAVES (A PLAYLIST HAS NO SIZE OF ITS OWN), ELSE MEASURED
            long videoRate = video == null ? 0L : video.bitrate();
            long audioRate = audio == null ? 0L : audio.bitrate();
            final String format = source.format();
            final long total = format.contains("hls") || format.contains("dash") ? 0L : context.bit_rate();
            if (video != null && videoRate <= 0 && (audio == null || audioRate > 0)) videoRate = Math.max(0L, total - audioRate);
            if (audio != null && audioRate <= 0 && (video == null || videoRate > 0)) audioRate = Math.max(0L, total - videoRate);
            if (video != null && videoRate <= 0 || audio != null && audioRate <= 0) {
                for (int i = 0; i < context.nb_streams(); i++)
                    if ((video == null || i != video.stream()) && (audio == null || i != audio.stream())) context.streams(i).discard(avcodec.AVDISCARD_ALL);
                final long[] measured = measure(context, info.durationMs() * 1_000L);
                // A MEASURE CUT SHORT IS NO MEASURE
                if (source.abort().aborted()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFPROBE_ABORTED) + "Failed to probe the source, it was aborted");
                if (video != null && videoRate <= 0) videoRate = measured[video.stream()];
                if (audio != null && audioRate <= 0) audioRate = measured[audio.stream()];
            }

            final List<MediaInfo.Track> tracks = new ArrayList<>();
            for (final MediaInfo.Track track: info.tracks()) {
                final long rate = track == video ? videoRate : track == audio ? audioRate : track.bitrate();
                tracks.add(rate == track.bitrate() ? track : ((FFTrack) track).rated(rate));
            }
            return new MediaInfo(info.muldex(), info.durationMs(), tracks, info.metadata());
        }
    }

    // PRIVATE HELPERS
    // AVERAGE BITS PER SECOND OF EVERY STREAM, READ FROM WINDOWS AT EVEN STEPS OF THE MEDIA. 0 FOR A STREAM IT SAW TOO LITTLE OF
    private static long[] measure(final AVFormatContext context, final long durationUs) throws IOException {
        final int streams = context.nb_streams();
        final long[] bytes = new long[streams];
        final long[] spans = new long[streams];
        final long[] rates = new long[streams];
        final AVRational micros = avutil.av_make_q(1, 1_000_000);
        final long start = context.start_time() == avutil.AV_NOPTS_VALUE ? 0L : context.start_time();
        final AVPacket packet = avcodec.av_packet_alloc();
        if (FFTool.isNull(packet)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFPROBE_ALLOC) + "Failed to allocate the packet of the probe");
        try {
            // A SHORT MEDIA IS READ ONCE FROM ITS START, AND SO IS ONE THAT REFUSES TO SEEK
            final int windows = durationUs >= WINDOW_US * WINDOWS * 2 ? WINDOWS : 1;
            for (int w = 0; w < windows; w++) {
                if (w > 0 && avformat.av_seek_frame(context, -1, start + durationUs * w / windows, avformat.AVSEEK_FLAG_BACKWARD) < 0) break;
                final long[] first = new long[streams];
                final long[] last = new long[streams];
                final long[] counted = new long[streams];
                Arrays.fill(first, avutil.AV_NOPTS_VALUE);
                long read = 0L;
                boolean full = false;
                while (!full && read < WINDOW_BYTES && avformat.av_read_frame(context, packet) >= 0) {
                    final int i = packet.stream_index();
                    final long stamp = packet.dts() != avutil.AV_NOPTS_VALUE ? packet.dts() : packet.pts();
                    if (i < streams && stamp != avutil.AV_NOPTS_VALUE) {
                        final AVRational base = context.streams(i).time_base();
                        final long us = avutil.av_rescale_q(stamp, base, micros);
                        if (first[i] == avutil.AV_NOPTS_VALUE) {
                            first[i] = us;
                            last[i] = us;
                        }
                        last[i] = Math.max(last[i], us + avutil.av_rescale_q(Math.max(0L, packet.duration()), base, micros));
                        counted[i] += packet.size();
                        full = last[i] - first[i] >= WINDOW_US;
                    }
                    read += packet.size();
                    avcodec.av_packet_unref(packet);
                }
                for (int i = 0; i < streams; i++) {
                    if (first[i] == avutil.AV_NOPTS_VALUE || last[i] <= first[i]) continue;
                    bytes[i] += counted[i];
                    spans[i] += last[i] - first[i];
                }
            }
        } finally {
            avcodec.av_packet_free(packet);
        }
        for (int i = 0; i < streams; i++) if (spans[i] >= MIN_SPAN_US) rates[i] = bytes[i] * 8_000_000L / spans[i];
        return rates;
    }
}
