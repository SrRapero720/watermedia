package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.MediaType;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avcodec.AVPacketSideData;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIndexEntry;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.avutil.AVSphericalMapping;
import org.watermedia.natives.ffmpeg.avutil.AVStereo3D;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.natives.ffmpeg.global.avutil.AV_NOPTS_VALUE;

/**
 * Reads the tracks of anything FFmpeg opens. Its tracks stay the ones of {@link #info()} even when the source opens again or
 * shows more streams later, and its times count from the start of the source, over the clock jumps of HLS and MPEG-TS.
 */
public final class FFDemuxer extends Demuxer {
    private static final Marker IT = MarkerManager.getMarker(FFDemuxer.class.getSimpleName());

    // CLOCK JUMPS: BEYOND THESE A PACKET CONTINUES ITS TRACK INSTEAD OF MOVING IN TIME. ONLY A FORMAT THAT MAY RESTART ITS CLOCK (HLS AFTER A
    // DISCONTINUITY, MPEG-TS) IS HELD TO THE SHORT ONE
    private static final long JUMP_BACK_US = 1_000_000L;
    private static final long JUMP_AHEAD_US = 10_000_000L;

    // HOW FAR BEFORE THE TARGET A SEEK THAT LANDED LATE TRIES AGAIN, UP TO THE START, AND HOW MUCH IT READS TO KNOW
    private static final long[] LAND_BACK_MS = { 0L, 2_000L, 10_000L, Long.MAX_VALUE };
    private static final long LAND_BYTES = 16L << 20;
    private static final long LAND_LEAD_MS = 100L; // MPEG-TS LANDS A PICTURE LATE

    private static final long UNKNOWN = Long.MIN_VALUE;
    private static final long MAX_SEEK_MS = Long.MAX_VALUE / 4_000L; // IN MICROSECONDS AND WITH THE START ADDED IT STILL FITS A long

    private final FFSource source;
    private final MediaInfo info;
    private final boolean hls;
    private FFTrack[] streams;                  // THE TRACK EACH NATIVE STREAM FEEDS, null FOR THE ONES NOBODY READS
    private List<FFTrack> selected;
    private FFTrack lost;                       // CHOSEN AFTER THE SOURCE OPENED AGAIN WITHOUT IT
    private boolean soundOnly;
    // THE SELECTED COVERS NOT GIVEN SINCE THE LAST SEEK, WHICH COME FROM THEIR STREAMS: A SEEK FFMPEG REFUSES DROPS THE COPIES IT QUEUED
    private final ArrayDeque<FFTrack> covers = new ArrayDeque<>();
    private final ArrayDeque<Packet> ahead = new ArrayDeque<>(); // READ TO CHECK WHERE A SEEK LANDED
    private boolean restarts;                   // THE FORMAT MAY RESTART ITS CLOCK
    private boolean reopened;
    private long startUs;
    private final AVRational micros = avutil.av_make_q(1, 1_000_000);

    // CLOCK BY TRACK: WHAT ITS TIMESTAMPS LOSE TO COUNT FROM ZERO AND WHERE ITS NEXT PACKET SHOULD START
    private final long[] shiftsUs, expectedUs;
    private long jumpedUs;                      // THE LAST SHIFT A JUMP LEFT, WHICH THE OTHER TRACKS TAKE TOO SO THEY STAY IN SYNC

    /** Reads the tracks of an open source, which it owns from here on, also when it fails. */
    public FFDemuxer(final FFSource source) throws IOException {
        this.source = source;
        try {
            final AVFormatContext context = source.context();
            this.hls = source.hls();
            this.restarts = (context.iformat().flags() & avformat.AVFMT_TS_DISCONT) != 0;
            this.startUs = context.start_time() == AV_NOPTS_VALUE ? 0L : context.start_time();
            this.jumpedUs = this.startUs;
            this.info = this.describe(context);
            this.shiftsUs = new long[this.info.tracks().size()];
            this.expectedUs = new long[this.shiftsUs.length];
            this.settle();
        } catch (final IOException | RuntimeException | Error e) {
            source.close();
            throw e;
        }
    }

    // PUBLIC API
    @Override
    public MediaInfo info() { return this.info; }

    // INTERNAL API
    /** Returns a new decoder of FFmpeg for one track on a target, such as the device of an engine. */
    public FFDecoder decoder(final MediaInfo.Track track, final FFDecoder.Target target) throws IOException { return FFDecoder.open(track, target, this.warnings); }

    /** Cuts the read or seek in progress short, from any thread: it throws, and the next seek reads on. */
    public void cut() { this.source.abort().interrupt(); }

    /** Returns whether the source states no length, as a live one. */
    public boolean live() { return this.info.durationMs() == 0L; }

    /** Returns whether the source is an HLS playlist. */
    public boolean hls() { return this.hls; }

    /** Opens the source again from its start, where a live one is at its edge, keeping the tracks. */
    public synchronized void reopen() throws IOException {
        final FFAbort abort = this.source.abort();
        abort.shield(true);
        try {
            this.source.reopen();
        } finally {
            abort.shield(false);
        }
        final AVFormatContext context = this.source.context();
        this.reopened = true;
        // A LIVE SOURCE GOES ON COUNTING FROM WHERE IT FIRST OPENED, UNLESS ITS CLOCK STARTED OVER
        final long start = context.start_time() == AV_NOPTS_VALUE ? 0L : context.start_time();
        if (!this.live() || start < this.startUs) this.startUs = start;
        this.match(context);
        this.settle();
    }

    // PROTECTED HOOKS
    // A GIF OR A WEBP COVER GOES TO THE HOUSE-MADE DECODERS, AS FFMPEG IS BUILT WITHOUT THEM, AND A CODEC IT LACKS TO A REGISTERED ONE
    @Override
    protected Decoder open(final MediaInfo.Track track) throws IOException {
        final boolean house = track.codec().equals(Codec.GIF) || track.codec().equals("WEBP");
        return house || FFTool.isNull(avcodec.avcodec_find_decoder(((FFTrack) track).parameters().codec_id())) ? super.open(track) : FFDecoder.open(track, FFDecoder.Target.RAM, this.warnings);
    }

    @Override
    protected void selected(final List<MediaInfo.Track> tracks) {
        final List<FFTrack> wanted = new ArrayList<>();
        this.soundOnly = !tracks.isEmpty();
        for (final MediaInfo.Track track: tracks) {
            if (!wanted.contains(track)) wanted.add((FFTrack) track);
            this.soundOnly &= track.kind() == MediaType.AUDIO;
            if (!Arrays.asList(this.streams).contains(track)) this.lost = (FFTrack) track;
        }
        this.selected = wanted;
        for (int i = 0; i < this.streams.length; i++) if (!wanted.contains(this.streams[i])) this.streams[i] = null;
        try { this.discard(this.source.context()); }
        catch (final IOException e) { LOGGER.debug(IT, "Nothing to discard, the source is gone", e); }
        this.settle();
    }

    @Override
    protected Packet read() throws IOException {
        if (this.lost != null) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_LOST) + "Failed to read the source, it opened again without the track " + this.lost);
        if (!this.ahead.isEmpty()) return this.ahead.poll();
        final AVFormatContext context = this.source.context();
        final AVPacket packet = avcodec.av_packet_alloc();
        if (FFTool.isNull(packet)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_ALLOC) + "Failed to allocate the packet");
        boolean handed = false;
        try {
            final FFTrack cover = this.covers.poll();
            if (cover != null) {
                final int index = Arrays.asList(this.streams).indexOf(cover);
                final int result = avcodec.av_packet_ref(packet, context.streams(index).attached_pic());
                if (result < 0) throw FFTool.failure("av_packet_ref", result);
                packet.pts(AV_NOPTS_VALUE).dts(AV_NOPTS_VALUE);
                handed = true;
                return new FFPacket(cover, packet, false);
            }
            // NOTHING BUT COVERS TO READ: THE REST OF THE FILE IS LEFT ALONE
            if (this.coversOnly()) return null;
            while (true) {
                final int result = avformat.av_read_frame(context, packet);
                if (result < 0) {
                    if (this.source.abort().raised()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_CUT) + "Failed to read the source, the read was cut short");
                    if (result == avutil.AVERROR_EAGAIN()) continue;
                    final Throwable cause = this.source.failure();
                    if (cause == null && result == avutil.AVERROR_EOF) return null; // FFMPEG TELLS A CUT CONNECTION APART, BUT NOT A BROKEN STREAM
                    throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_READ) + "Failed to read the source: "
                            + (cause != null ? "its stream failed" : FFTool.error(result) + " (" + result + ")" + this.source.hint()), cause);
                }
                final int index = packet.stream_index();
                // A STREAM THAT SHOWED UP LATER (MPEG-TS) IS NOT ONE OF info(), SO NOTHING READS IT
                if (index >= this.streams.length) this.discard(context);
                final FFTrack track = index < this.streams.length ? this.streams[index] : null;
                if (track == null || track.cover()) {
                    avcodec.av_packet_unref(packet);
                    continue;
                }
                if (this.reopened) avcodec.av_packet_rescale_ts(packet, context.streams(index).time_base(), track.timeBase());
                final FFPacket next = new FFPacket(track, packet, this.time(packet, track));
                handed = true;
                return next;
            }
        } finally {
            if (!handed) avcodec.av_packet_free(packet);
        }
    }

    @Override
    protected boolean move(final long timeMs) throws IOException {
        final FFAbort abort = this.source.abort();
        abort.clear();
        if (this.coversOnly()) {
            this.settle();
            return true;
        }
        if (this.source.streamed()) return false;
        this.source.rearm();
        // A CONNECTION THAT CANNOT GO BACK STAYS WHERE IT IS, AND ONLY ITS START IS WORTH OPENING IT AGAIN
        if (timeMs > 0L && this.source.fixed()) return false;
        final AVFormatContext context = this.source.context();
        // THE START IS LOOKED FOR EARLIER, ON THE TRACK THAT COMES FIRST, SO THE SOUND THAT PRIMES AAC AND OPUS COMES AGAIN
        final boolean start = timeMs == 0L && !this.restarts;
        final long target = start || this.restarts && !this.hls ? this.early(timeMs, LAND_LEAD_MS) : Math.min(timeMs, MAX_SEEK_MS) * 1_000L + this.startUs;
        final int stream = start ? this.first(context) : -1;
        final long stamp = stream < 0 ? target : avutil.av_rescale_q(target, this.micros, context.streams(stream).time_base());
        // EVERY PACKET OF SOUND IS AN ENTRY POINT, SO ALONE IT LANDS ON THE TARGET: OTHERWISE A WEBM LANDS ON THE CUE BEFORE IT (UP TO 10 s)
        // A CONNECTION THAT CANNOT GO BACK OFTEN TAKES THE SEEK AND THEN GIVES NOTHING, SO IT IS NOT EVEN TRIED
        int result = this.source.fixed() ? avutil.AVERROR_EXIT : avformat.av_seek_frame(context, stream, stamp, avformat.AVSEEK_FLAG_BACKWARD | (this.soundOnly ? avformat.AVSEEK_FLAG_ANY : 0));
        if (result < 0 && !abort.raised() && !this.source.fixed()) result = avformat.av_seek_frame(context, -1, target, 0);
        if (abort.raised()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_SEEK_CUT) + "Failed to seek to " + timeMs + " ms, the seek was cut short");
        if (result < 0) {
            LOGGER.debug(IT, "The source does not seek to {} ms ({}), opening it again", timeMs, FFTool.error(result));
            this.reopen();
            final long again = this.restarts && !this.hls ? this.early(timeMs, LAND_LEAD_MS) : Math.min(timeMs, MAX_SEEK_MS) * 1_000L + this.startUs;
            // THE KEYFRAME BEFORE THE TARGET, AS ON THE FIRST TRY, OR ANY OTHER
            if (timeMs > 0 && (this.source.fixed() || avformat.av_seek_frame(this.source.context(), -1, again, avformat.AVSEEK_FLAG_BACKWARD | (this.soundOnly ? avformat.AVSEEK_FLAG_ANY : 0)) < 0
                    && avformat.av_seek_frame(this.source.context(), -1, again, 0) < 0)) {
                this.source.rearm();
                this.warnings.add(IT, WaterMedia.WARN_DEMUXER_REWOUND, "The source does not seek, it goes on from its start");
                this.settle();
                return true;
            }
        }
        this.settle();
        if (this.restarts && this.selected.stream().anyMatch(track -> track.kind() == MediaType.VIDEO)) this.land(timeMs);
        return true;
    }

    @Override
    protected void interrupt() { this.source.abort().abort(); }

    @Override
    protected void free() {
        for (Packet packet; (packet = this.ahead.poll()) != null;) packet.close();
        this.source.close();
    }

    // PRIVATE HELPERS
    // THE TRACKS, THE MAIN PICTURE AND SOUND FIRST, AND EVERYTHING THE SOURCE SAYS ABOUT ITSELF
    private MediaInfo describe(final AVFormatContext context) throws IOException {
        final int count = context.nb_streams();
        final int video = this.video(context);
        final int audio = avformat.av_find_best_stream(context, avutil.AVMEDIA_TYPE_AUDIO, -1, -1, (PointerPointer<?>) null, 0);
        final List<MediaInfo.Track> tracks = new ArrayList<>();
        this.streams = new FFTrack[count];
        // THE CHOSEN ONES, THEN THE REST IN THE ORDER OF THE SOURCE
        for (int i = -2; i < count; i++) {
            final int index = i == -2 ? video : i == -1 ? audio : i;
            if (index < 0 || this.streams[index] != null) continue;
            final FFTrack track = FFTrack.of(context.streams(index), tracks.size(), this.startUs);
            if (track == null) continue;
            this.streams[index] = track;
            tracks.add(track);
        }
        if (tracks.isEmpty()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_EMPTY) + "Failed to read the source, it has no picture or sound");

        // METADATA: OF THE FILE, OR OF ITS MAIN SOUND IN A FORMAT THAT TAGS THE TRACK (OGG)
        final AVDictionary tags = avutil.av_dict_count(context.metadata()) == 0 && audio >= 0 ? context.streams(audio).metadata() : context.metadata();
        final MediaMetadata metadata = new MediaMetadata().title(FFTrack.tag(tags, "title")).description(FFTrack.tag(tags, "description")).author(first(tags, "artist", "author", "album_artist"))
                .copyright(FFTrack.tag(tags, "copyright")).comment(FFTrack.tag(tags, "comment")).creationTime(first(tags, "creation_time", "date", "year"))
                .software(first(tags, "encoder", "encoded_by")).album(FFTrack.tag(tags, "album")).genre(FFTrack.tag(tags, "genre")).language(FFTrack.tag(tags, "language"));
        final FFTrack picture = video < 0 ? null : this.streams[video];
        if (metadata.language() == null && audio >= 0 && this.streams[audio] != null) metadata.language(this.streams[audio].language());
        final AVPacketSideData matrix = side(picture, avcodec.AV_PKT_DATA_DISPLAYMATRIX);
        if (matrix != null) {
            // FFMPEG GIVES THE COUNTERCLOCKWISE TURN THE MATRIX MAKES
            final double degrees = -avutil.av_display_rotation_get(new IntPointer(matrix.data()));
            if (!Double.isNaN(degrees)) metadata.rotation((int) Math.round(degrees));
        }
        final AVPacketSideData sphere = side(picture, avcodec.AV_PKT_DATA_SPHERICAL);
        if (sphere != null && new AVSphericalMapping(sphere.data()).projection() == avutil.AV_SPHERICAL_EQUIRECTANGULAR) metadata.put(MediaMetadata.METAKEY_SPHERICAL, true);
        final AVPacketSideData stereo = side(picture, avcodec.AV_PKT_DATA_STEREO3D);
        if (stereo != null) metadata.put(MediaMetadata.METAKEY_STEREO, switch (new AVStereo3D(stereo.data()).type()) {
            case avutil.AV_STEREO3D_TOPBOTTOM -> "top_bottom";
            case avutil.AV_STEREO3D_SIDEBYSIDE -> "left_right";
            default -> null;
        });

        // FORMAT: THE BRAND TELLS MP4 FROM ITS RELATIVES (AN OLD QUICKTIME HAS NONE) AND THE DOCTYPE WEBM FROM MATROSKA
        final String name = this.source.format();
        final String brand = FFTrack.tag(context.metadata(), "major_brand");
        final String path = this.source.uri() == null || this.source.uri().getPath() == null ? "" : this.source.uri().getPath().toLowerCase(Locale.ROOT);
        final Muldex muldex = switch (name.split(",", 2)[0]) {
            case "mov" -> brand == null || brand.startsWith("qt") ? Muldex.MOV : brand.toUpperCase(Locale.ROOT).startsWith("M4A") || brand.toUpperCase(Locale.ROOT).startsWith("M4B") ? Muldex.M4A : Muldex.MP4;
            case "matroska" -> new String(this.source.head(), StandardCharsets.ISO_8859_1).contains("webm") || path.endsWith(".webm") ? Muldex.WEBM : Muldex.MKV;
            case "ogg" -> Muldex.OGG;
            case "mp3" -> Muldex.MP3;
            case "" -> new Muldex("UNKNOWN");
            default -> new Muldex(name.split(",", 2)[0], tracks.stream().map(MediaInfo.Track::codec).toArray(String[]::new));
        };
        // FFMPEG MARKS AN UNKNOWN DURATION (LIVE) AS AV_NOPTS_VALUE
        final long duration = context.duration();
        return new MediaInfo(muldex, duration == AV_NOPTS_VALUE || duration < 0 ? 0L : duration / 1_000L, tracks, metadata);
    }

    // THE MAIN PICTURE, -1 WITHOUT ONE THAT IS NO COVER: FFMPEG'S CHOICE, OR THE LARGEST VARIANT OF AN HLS MASTER, WHOSE BITRATES IT DOES NOT KNOW
    private int video(final AVFormatContext context) {
        final int best = this.hls ? -1 : avformat.av_find_best_stream(context, avutil.AVMEDIA_TYPE_VIDEO, -1, -1, (PointerPointer<?>) null, 0);
        if (best >= 0 && (context.streams(best).disposition() & avformat.AV_DISPOSITION_ATTACHED_PIC) == 0) return best;
        int pick = -1;
        long most = -1L;
        for (int i = 0; i < context.nb_streams(); i++) {
            final AVStream stream = context.streams(i);
            if (stream.codecpar().codec_type() != avutil.AVMEDIA_TYPE_VIDEO || (stream.disposition() & avformat.AV_DISPOSITION_ATTACHED_PIC) != 0) continue;
            final long pixels = (long) stream.codecpar().width() * stream.codecpar().height();
            if (pixels <= most) continue;
            most = pixels;
            pick = i;
        }
        return pick;
    }

    // WHERE TO SEEK TO LAND backMs BEFORE A TIME, IN THE CLOCK OF THE SOURCE. ITS START IS LOOKED FOR A SECOND EARLIER, OR ITS FIRST PICTURE IS LOST
    private long early(final long timeMs, final long backMs) {
        final long fromMs = Math.min(timeMs, MAX_SEEK_MS) - Math.min(backMs, MAX_SEEK_MS);
        return this.startUs + (fromMs <= 0L ? -1_000_000L : fromMs * 1_000L);
    }

    // THE STREAM WHOSE FIRST ENTRY POINT COMES EARLIEST, -1 WITHOUT AN INDEX. MP4 AND MATROSKA LEAVE OUT WHAT THE OTHER TRACKS HAVE BEFORE THE
    // PACKET A SEEK LANDS ON, SUCH AS THE SOUND THAT PRIMES AAC AND OPUS WHEN IT LANDS ON THE FIRST PICTURE
    private int first(final AVFormatContext context) {
        int pick = -1;
        long earliest = Long.MAX_VALUE;
        for (int i = 0; i < this.streams.length; i++) {
            if (this.streams[i] == null || this.streams[i].cover()) continue;
            final AVStream stream = context.streams(i);
            final AVIndexEntry entry = avformat.avformat_index_get_entry(stream, 0);
            if (FFTool.isNull(entry)) continue;
            final long us = avutil.av_rescale_q(entry.timestamp(), stream.time_base(), this.micros);
            if (us >= earliest) continue;
            earliest = us;
            pick = i;
        }
        return pick;
    }

    // WHETHER NOBODY READS ANYTHING THAT PLAYS. FFMPEG WOULD LOOK THROUGH THE WHOLE FILE FOR IT
    private boolean coversOnly() { return this.selected != null && this.selected.stream().allMatch(MediaInfo.Track::cover); }

    // MPEG-TS SEEKS BY POSITION, WITHOUT KNOWING ITS KEYFRAMES, SO IT MAY LAND PAST THE TARGET OR IN THE MIDDLE OF A GROUP. READS UP TO THE FIRST
    // KEYFRAME AND TRIES FROM FURTHER BACK UNTIL IT IS NOT LATE. WHAT WAS READ IS GIVEN LATER, LESS THE PICTURES NOBODY CAN DECODE
    private void land(final long timeMs) throws IOException {
        for (final long backMs: LAND_BACK_MS) {
            final long fromMs = Math.max(0L, timeMs - backMs);
            if (backMs > 0L) {
                this.source.rearm();
                if (avformat.av_seek_frame(this.source.context(), -1, this.early(timeMs, backMs), avformat.AVSEEK_FLAG_BACKWARD) < 0) return;
                this.settle();
            }
            final List<Packet> read = new ArrayList<>();
            Packet key = null;
            try {
                long bytes = 0L;
                for (Packet packet; key == null && bytes < LAND_BYTES && (packet = this.read()) != null;) {
                    read.add(packet);
                    bytes += packet.data().remaining();
                    if (packet.track().kind() == MediaType.VIDEO && packet.key()) key = packet;
                }
            } catch (final IOException | RuntimeException | Error e) {
                read.forEach(Packet::close);
                throw e;
            }
            final boolean late = key != null && key.timeMs() != Frame.NO_TIME && key.timeMs() > timeMs && fromMs > 0L;
            for (final Packet packet: read) {
                if (late || key != null && packet != key && packet.track() == key.track()) packet.close();
                else this.ahead.add(packet);
            }
            if (!late) return;
        }
    }

    // STARTS THE CLOCK OF EVERY TRACK OVER, AFTER A SEEK, AND EVERY COVER COMES AGAIN
    private void settle() {
        for (Packet packet; (packet = this.ahead.poll()) != null;) packet.close();
        this.covers.clear();
        if (this.selected != null) for (final FFTrack track: this.selected) if (track.cover()) this.covers.add(track);
        Arrays.fill(this.shiftsUs, this.startUs);
        Arrays.fill(this.expectedUs, UNKNOWN);
        this.jumpedUs = this.startUs;
    }

    // DISCARDS WHAT NOBODY READS: THE FORMAT SKIPS IT, AND AN HLS MASTER STOPS FETCHING EVERY OTHER RENDITION
    private void discard(final AVFormatContext context) {
        for (int i = 0; i < context.nb_streams(); i++)
            context.streams(i).discard(i < this.streams.length && this.streams[i] != null ? avcodec.AVDISCARD_DEFAULT : avcodec.AVDISCARD_ALL);
    }

    // FINDS THE SELECTED TRACKS IN A SOURCE THAT OPENED AGAIN, WHICH MAY LIST ITS STREAMS IN ANOTHER ORDER (COMMON WITH HLS). THE DECODERS GO ON,
    // SO THE CODEC MUST BE THE SAME, AND THE LANGUAGE, THE SIZE AND THE PLACE DECIDE BETWEEN SEVERAL
    private void match(final AVFormatContext context) throws IOException {
        this.streams = new FFTrack[context.nb_streams()];
        // BEFORE THE FIRST READ NOBODY CHOSE YET, SO EVERY TRACK IS LOOKED FOR AND ONE THAT IS GONE ONLY FAILS WHEN IT IS CHOSEN
        final List<MediaInfo.Track> wanted = this.selected == null ? this.info.tracks() : List.copyOf(this.selected);
        for (final MediaInfo.Track asked: wanted) {
            final FFTrack track = (FFTrack) asked;
            int pick = -1;
            int best = -1;
            for (int i = 0; i < this.streams.length; i++) {
                final AVStream stream = context.streams(i);
                // A COVER AND A VIDEO MAY SHARE THEIR CODEC
                if (this.streams[i] != null || stream.codecpar().codec_id() != track.parameters().codec_id()
                        || (stream.disposition() & avformat.AV_DISPOSITION_ATTACHED_PIC) != 0 != track.cover()) continue;
                final String language = FFTrack.tag(stream.metadata(), "language");
                final int score = (language == null ? track.language() == null : language.equals(track.language())) ? 4 : 0;
                final int sized = stream.codecpar().width() == track.parameters().width() && stream.codecpar().height() == track.parameters().height() ? 2 : 0;
                final int total = score + sized + (i == track.stream() ? 1 : 0);
                if (total <= best) continue;
                best = total;
                pick = i;
            }
            if (pick < 0 && this.selected == null) continue;
            if (pick < 0) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFDEMUXER_MATCH) + "Failed to open the source again, it no longer has the track " + track);
            this.streams[pick] = track;
        }
        if (this.selected != null) this.discard(context);
    }

    // MOVES THE TIMESTAMPS OF A PACKET, IN THE UNIT OF ITS TRACK, TO COUNT FROM THE START, AND RETURNS WHETHER A CLOCK JUMP MOVED THEM TOO
    private boolean time(final AVPacket packet, final FFTrack track) {
        final int i = track.index();
        final long stamp = packet.dts() != AV_NOPTS_VALUE ? packet.dts() : packet.pts();
        if (stamp != AV_NOPTS_VALUE) {
            final long raw = track.us(stamp);
            final long expected = this.expectedUs[i];
            long us = raw - this.shiftsUs[i];
            // WITHOUT A CLOCK THAT RESTARTS, A HOLE OF A FILE IS TIME THAT PASSED, WHILE A LIVE ONE IS A NEW CLOCK
            final long back = this.restarts ? JUMP_BACK_US : JUMP_AHEAD_US;
            if (expected != UNKNOWN && (us < expected - back || us > expected + JUMP_AHEAD_US && (this.restarts || this.live()))) {
                final long shared = raw - this.jumpedUs;
                final boolean follows = shared >= expected - back && shared <= expected + JUMP_AHEAD_US;
                if (!follows) this.jumpedUs = raw - expected;
                LOGGER.debug(IT, "The clock of {} jumped {} ms, it goes on at {} ms", track, (us - expected) / 1_000L, expected / 1_000L);
                this.shiftsUs[i] = this.jumpedUs;
                us = raw - this.jumpedUs;
            }
            this.expectedUs[i] = us + track.us(Math.max(0L, packet.duration()));
        }
        if (this.shiftsUs[i] != 0L) {
            final long shift = avutil.av_rescale_q(this.shiftsUs[i], this.micros, track.timeBase());
            if (packet.pts() != AV_NOPTS_VALUE) packet.pts(packet.pts() - shift);
            if (packet.dts() != AV_NOPTS_VALUE) packet.dts(packet.dts() - shift);
        }
        return this.shiftsUs[i] != this.startUs;
    }

    // UTILITY
    private static String first(final AVDictionary tags, final String... keys) {
        for (final String key: keys) {
            final String value = FFTrack.tag(tags, key);
            if (value != null) return value;
        }
        return null;
    }

    private static AVPacketSideData side(final FFTrack track, final int type) {
        if (track == null || track.parameters().nb_coded_side_data() <= 0) return null;
        final AVPacketSideData found = avcodec.av_packet_side_data_get(track.parameters().coded_side_data(), track.parameters().nb_coded_side_data(), type);
        return FFTool.isNull(found) ? null : found;
    }
}
