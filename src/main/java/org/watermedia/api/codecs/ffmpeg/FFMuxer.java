package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.SizeTPointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.MediaType;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecParameters;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIOContext;
import org.watermedia.natives.ffmpeg.avformat.AVOutputFormat;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVSphericalMapping;
import org.watermedia.natives.ffmpeg.avutil.AVStereo3D;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.IOTool;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.MissingResourceException;
import java.util.PriorityQueue;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.natives.ffmpeg.global.avutil.AV_NOPTS_VALUE;

/**
 * Writes the formats of FFmpeg. The file is written next to its target as {@code <file>.part}, or in a private one for a
 * stream, and only takes its place once finished.
 */
public final class FFMuxer extends Muxer {
    private static final Marker IT = MarkerManager.getMarker(FFMuxer.class.getSimpleName());
    private static final int REORDER = 16; // THE MOST PICTURES H.264 AND HEVC SHOW OUT OF ORDER

    private final Path file;               // TARGET THE FINISHED part REPLACES, OR null WHEN out GETS A COPY OF IT
    private final OutputStream out;
    private final FFAbort abort;           // A TRANSMUX THAT WAS STOPPED WHILE THE FILE CLOSED LEAVES NONE. null FOR ANY OTHER USE
    private Path part;
    private AVFormatContext context;
    private Line[] lines = new Line[0];

    /** Creates a muxer into a file, which only appears once finished. */
    public FFMuxer(final Muldex muldex, final Path file, final Encoding encoding) throws IOException { this(muldex, file, null, encoding, null); }

    /** Creates a muxer into a stream, which gets the whole file at the end and is closed, also when this fails. */
    public FFMuxer(final Muldex muldex, final OutputStream out, final Encoding encoding) throws IOException { this(muldex, null, out, encoding, null); }

    FFMuxer(final Muldex muldex, final Path file, final OutputStream out, final Encoding encoding, final FFAbort abort) throws IOException {
        super(muldex, encoding);
        this.file = file == null ? null : file.toAbsolutePath();
        this.out = out;
        this.abort = abort;
        try {
            if ((file == null) == (out == null)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFMUX_TARGET) + "Failed to create the muxer due to null target");
            if (this.file != null && this.file.getFileName() == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFMUX_ROOT) + "Failed to create the muxer, the target is no file: " + this.file);
            if (format(muldex) == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFMUX_FORMAT) + "Failed to create the muxer, FFmpeg does not write " + muldex);
            if (!CodecsAPI.ffmpegLoaded()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFMUX_NO_FFMPEG) + "Failed to create the muxer due to unavailable FFmpeg");
        } catch (final IOException | RuntimeException e) {
            IOTool.closeQuietly(out);
            throw e;
        }
    }

    // PROTECTED HOOKS
    // PACKETS OF A HOUSE-MADE FORMAT ONLY MEAN SOMETHING TO THEIR OWN DECODER, AND A COVER IS NO TRACK. MATROSKA TAKES ANYTHING ITS MUXER NAMES
    @Override
    protected boolean carries(final MediaInfo.Track source) {
        if (source.cover() || !(source instanceof FFTrack) && source.kind() == MediaType.IMAGE) return false;
        try {
            final int codec = FFTrack.of(source).parameters().codec_id();
            if (!this.muldex.equals(Muldex.MKV)) return super.carries(source);
            final AVOutputFormat format = avformat.av_guess_format(format(this.muldex), (String) null, (String) null);
            return avformat.avformat_query_codec(format, codec, avcodec.FF_COMPLIANCE_NORMAL) == 1;
        } catch (final IOException | IllegalArgumentException e) {
            LOGGER.debug(IT, "{} cannot be copied", source, e);
            return false;
        }
    }

    // OPENS THE FILE AND WRITES ITS HEADER, ONCE EVERY ENCODER OPENED: ONE THAT REFUSES ITS TRACK CREATES NOTHING
    @Override
    protected void begin(final List<MediaInfo.Track> tracks) throws IOException {
        final String format = format(this.muldex);
        // A SEEKABLE FILE, SINCE MP4 AND MATROSKA PATCH THEIR HEADER. ABSOLUTE, SO FFMPEG NEVER READS A "scheme:" PREFIX AS A PROTOCOL
        this.part = this.file != null ? this.file.resolveSibling(this.file.getFileName() + ".part") : Files.createTempFile("wm-mux-", "." + format).toAbsolutePath();
        final AVDictionary options = new AVDictionary(null);
        // THE CONTEXT KEEPS ITS PATH: THE FAST START OF MP4 OPENS THE FILE AGAIN BY IT TO MOVE THE INDEX FORWARD
        try (final BytePointer name = new BytePointer(format, StandardCharsets.US_ASCII); final BytePointer path = new BytePointer(this.part.toString(), StandardCharsets.UTF_8)) {
            this.context = new AVFormatContext(null);
            final int allocated = avformat.avformat_alloc_output_context2(this.context, null, name, path);
            if (allocated < 0) throw FFTool.failure("avformat_alloc_output_context2", allocated);
            this.lines = new Line[tracks.size()];
            for (int i = 0; i < this.lines.length; i++) this.lines[i] = this.line(tracks.get(i));

            // TAGS OF THE FILE, WHICH OWNS THEM
            final MediaMetadata metadata = this.encoding.metadata();
            final AVDictionary tags = new AVDictionary(null);
            final String[][] pairs = { { "title", metadata.title() }, { "artist", metadata.authors().isEmpty() ? null : String.join(", ", metadata.authors()) }, { "album", metadata.album() },
                    { "genre", metadata.genre() }, { "language", metadata.language() }, { "description", metadata.description() }, { "copyright", metadata.copyright() },
                    { "comment", metadata.comments().isEmpty() ? null : String.join("\n", metadata.comments()) }, { "date", metadata.creationTime() } };
            for (final String[] pair: pairs) if (pair[1] != null) avutil.av_dict_set(tags, pair[0], pair[1], 0);
            this.context.metadata(tags);

            final AVIOContext pb = new AVIOContext(null);
            final int opened = avformat.avio_open(pb, path, avformat.AVIO_FLAG_WRITE);
            if (opened < 0) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFMUX_OPEN) + "Failed to open the target (" + FFTool.error(opened) + "): " + this.part);
            this.context.pb(pb);
            // THE MP4 FAMILY MOVES ITS INDEX TO THE FRONT, SO PLAYERS START BEFORE THE WHOLE FILE ARRIVES
            if (this.isobmff()) avutil.av_dict_set(options, "movflags", "+faststart", 0);
            final int header = avformat.avformat_write_header(this.context, options);
            if (header < 0) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFMUX_HEADER) + "Failed to start the " + this.muldex + " file with " + tracks + ": " + FFTool.error(header) + " (" + header + ")");
        } finally {
            avutil.av_dict_free(options);
        }
    }

    @Override
    protected void write(final int index, final Packet packet) throws IOException {
        final Line line = this.lines[index];
        final boolean guessed = !(packet instanceof FFPacket) && packet.track().kind() != MediaType.AUDIO && packet.decodeMs() == packet.timeMs();
        final AVPacket own = FFPacket.take(packet, line.track);
        // A PACKET MADE BY HAND THAT ONLY STATES WHEN IT SHOWS WAITS UNTIL THE ONES AROUND IT TELL WHEN IT IS DECODED
        if (!guessed && line.held.isEmpty() || own.pts() == AV_NOPTS_VALUE) {
            while (!line.held.isEmpty()) this.order(line);
            this.send(line, own);
            return;
        }
        line.held.add(own);
        line.times.add(own.pts());
        if (line.held.size() > REORDER) this.order(line);
    }

    @Override
    protected void finish() throws IOException {
        for (final Line line: this.lines) while (!line.held.isEmpty()) this.order(line);
        final int trailer = avformat.av_write_trailer(this.context);
        if (trailer < 0) throw FFTool.failure("av_write_trailer", trailer);
        // CLOSED FIRST, SO EVERY PATCHED BYTE IS ON DISK BEFORE THE FILE TAKES ITS PLACE
        final AVIOContext pb = this.context.pb();
        this.context.pb(null);
        final int closed = avformat.avio_close(pb);
        if (closed < 0) throw FFTool.failure("avio_close", closed);
        if (this.abort != null && this.abort.aborted()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFMUX_ABORTED) + "Failed to finish the file, it was aborted");
        if (this.file != null) {
            IOTool.move(this.part, this.file);
            this.part = null;
        } else {
            Files.copy(this.part, this.out);
            this.out.close();
        }
        this.release();
    }

    @Override
    protected void discard() throws IOException {
        try { this.release(); }
        finally { if (this.out != null) this.out.close(); }
    }

    // INTERNAL API
    // FFMPEG'S NAME OF A FORMAT IT WRITES, OR NULL
    static String format(final Muldex muldex) {
        return switch (muldex.name()) {
            case "MP4" -> "mp4";
            case "MOV" -> "mov";
            case "MKV" -> "matroska";
            case "WEBM" -> "webm";
            case "OGG" -> "ogg";
            case "MP3" -> "mp3";
            case "M4A" -> "ipod";
            default -> null;
        };
    }

    // PRIVATE HELPERS
    private boolean isobmff() { return this.muldex.equals(Muldex.MP4) || this.muldex.equals(Muldex.MOV) || this.muldex.equals(Muldex.M4A); }

    // A STREAM OF THE FILE WITH ALL ITS TRACK STATES. THE BITSTREAM FILTERS A FORMAT NEEDS (ADTS TO MP4, SUPERFRAMES) ARE ADDED BY FFMPEG ITSELF
    private Line line(final MediaInfo.Track declared) throws IOException {
        final FFTrack track = FFTrack.of(declared);
        final AVStream stream = avformat.avformat_new_stream(this.context, null);
        if (FFTool.isNull(stream)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFMUX_STREAM) + "Failed to create a stream");
        final AVCodecParameters parameters = stream.codecpar();
        final int copied = avcodec.avcodec_parameters_copy(parameters, track.parameters());
        if (copied < 0) throw FFTool.failure("avcodec_parameters_copy", copied);
        // THE TAG OF ANOTHER FORMAT SAYS NOTHING HERE. APPLE PLAYERS ONLY OPEN HEVC TAGGED hvc1, WHILE FFMPEG TAGS IT hev1
        final boolean hevc = parameters.codec_id() == avcodec.AV_CODEC_ID_HEVC && this.isobmff();
        parameters.codec_tag(hevc ? 'h' | 'v' << 8 | 'c' << 16 | '1' << 24 : 0);
        stream.time_base(track.timeBase());
        if (declared.kind() != MediaType.AUDIO) {
            // PACKETS WITHOUT A LENGTH TAKE IT FROM THE RATE
            if (parameters.framerate().num() > 0) stream.avg_frame_rate(parameters.framerate());
            else if (declared.fps() > 0f) stream.avg_frame_rate(avutil.av_d2q(declared.fps(), 100_000));
            stream.sample_aspect_ratio(parameters.sample_aspect_ratio());
            this.project(parameters);
        }
        final AVDictionary tags = new AVDictionary(null);
        if (declared.language() != null) {
            // THE FORMATS NAME LANGUAGES BY THREE LETTERS
            String language = declared.language().split("[-_,]", 2)[0];
            try { if (language.length() == 2) language = Locale.forLanguageTag(language).getISO3Language(); }
            catch (final MissingResourceException unknown) { LOGGER.debug(IT, "No three-letter code for {}", language, unknown); }
            avutil.av_dict_set(tags, "language", language, 0);
        }
        // THE TRANSPARENCY OF VP8 AND VP9 TRAVELS NEXT TO THEIR PACKETS, AND ONLY THIS TAG TELLS A PLAYER
        if (declared.alpha() && (parameters.codec_id() == avcodec.AV_CODEC_ID_VP8 || parameters.codec_id() == avcodec.AV_CODEC_ID_VP9)) avutil.av_dict_set(tags, "alpha_mode", "1", 0);
        stream.metadata(tags);
        return new Line(track, stream);
    }

    // THE TURN, THE SPHERE AND THE EYES THE METADATA ASKS FOR, OVER THE ONES THE TRACK BROUGHT
    private void project(final AVCodecParameters parameters) throws IOException {
        final MediaMetadata metadata = this.encoding.metadata();
        if (metadata.rotation() != 0) {
            final IntPointer matrix = new IntPointer(avutil.av_malloc(9L * Integer.BYTES));
            if (!matrix.isNull()) avutil.av_display_rotation_set(matrix, metadata.rotation());
            FFTrack.attach(parameters, avcodec.AV_PKT_DATA_DISPLAYMATRIX, matrix, 9L * Integer.BYTES);
        }
        try (final SizeTPointer size = new SizeTPointer(1)) {
            if (Boolean.TRUE.equals(metadata.value(MediaMetadata.METAKEY_SPHERICAL))) {
                final AVSphericalMapping sphere = avutil.av_spherical_alloc(size);
                if (!FFTool.isNull(sphere)) sphere.projection(avutil.AV_SPHERICAL_EQUIRECTANGULAR);
                FFTrack.attach(parameters, avcodec.AV_PKT_DATA_SPHERICAL, sphere, size.get());
            }
            final Object eyes = metadata.value(MediaMetadata.METAKEY_STEREO);
            if (eyes != null) {
                final AVStereo3D stereo = avutil.av_stereo3d_alloc_size(size);
                if (!FFTool.isNull(stereo)) stereo.type(eyes.equals("left_right") ? avutil.AV_STEREO3D_SIDEBYSIDE : eyes.equals("top_bottom") ? avutil.AV_STEREO3D_TOPBOTTOM : avutil.AV_STEREO3D_2D);
                if (!FFTool.isNull(stereo)) stereo.view(avutil.AV_STEREO3D_VIEW_UNSPEC); // STATED, IT MAKES FFMPEG ADD A BOX THAT HIDES THIS ONE FROM ITS OWN DEMUXER
                FFTrack.attach(parameters, avcodec.AV_PKT_DATA_STEREO3D, stereo, size.get());
            }
        }
        // THE BOXES OF BOTH ARE NO PART OF THE MP4 STANDARD, SO FFMPEG ONLY WRITES THEM WHEN ALLOWED TO LEAVE IT
        for (int i = 0; i < parameters.nb_coded_side_data(); i++) {
            final int type = parameters.coded_side_data().getPointer(i).type();
            if (type == avcodec.AV_PKT_DATA_SPHERICAL || type == avcodec.AV_PKT_DATA_STEREO3D) this.context.strict_std_compliance(avcodec.FF_COMPLIANCE_UNOFFICIAL);
        }
    }

    // SENDS THE OLDEST HELD PACKET. PICTURES ARE DECODED AS EARLY AS THE MOST DELAYED ONE NEEDS, SO THE n-TH PACKET TAKES THE n-TH TIME, MOVED BACK
    // BY THE FURTHEST ANY OF THEM SHOWS BEFORE ITS TURN
    private void order(final Line line) throws IOException {
        // IT GROWS WHEN THE PICTURES START TO COME OUT OF ORDER LATER ON
        final PriorityQueue<Long> sorted = new PriorityQueue<>(line.times);
        for (final AVPacket held: line.held) line.delay = Math.max(line.delay, sorted.poll() - held.pts());
        final AVPacket next = line.held.poll();
        next.dts(line.times.poll() - line.delay);
        this.send(line, next);
    }

    // MUXES A PACKET UNDER A DECODE ORDER THAT ALWAYS GROWS, AND FREES IT ALSO WHEN IT FAILS
    private void send(final Line line, final AVPacket packet) throws IOException {
        try {
            avcodec.av_packet_rescale_ts(packet, line.track.timeBase(), line.stream.time_base());
            if (packet.dts() == AV_NOPTS_VALUE) packet.dts(packet.pts());
            // A PACKET WITHOUT ANY TIME FOLLOWS THE ONE BEFORE. WHERE PICTURES COME OUT OF ORDER IT IS DECODED RIGHT AWAY, AS THE NEXT ONE MAY SHOW FIRST
            long order = packet.dts() != AV_NOPTS_VALUE ? packet.dts() : line.delay > 0L ? Long.MIN_VALUE : line.next;
            if (order <= line.last) order = line.last + 1L;
            packet.dts(order);
            if (packet.pts() == AV_NOPTS_VALUE) packet.pts(line.next);
            if (packet.pts() < order) packet.pts(order);
            line.last = order;
            line.next = order + Math.max(1L, packet.duration());
            packet.stream_index(line.stream.index()).pos(-1L);
            final int wrote = avformat.av_interleaved_write_frame(this.context, packet);
            if (wrote < 0) throw FFTool.failure("av_interleaved_write_frame", wrote);
        } finally {
            avcodec.av_packet_free(packet);
        }
    }

    // FREES THE CONTEXT AND DELETES WHAT IS LEFT OF THE UNFINISHED OR COPIED FILE
    private void release() throws IOException {
        // A HEADER THAT FAILED HALFWAY LEFT NO LINE FOR THE LAST TRACKS
        for (final Line line: this.lines) if (line != null) for (AVPacket packet; (packet = line.held.poll()) != null;) avcodec.av_packet_free(packet);
        // A REFUSED avformat_alloc_output_context2 LEAVES A NULL CONTEXT BEHIND, WHOSE FIELDS CANNOT BE READ
        if (!FFTool.isNull(this.context)) {
            final AVIOContext pb = this.context.pb();
            this.context.pb(null);
            if (!FFTool.isNull(pb)) avformat.avio_close(pb);
            avformat.avformat_free_context(this.context);
        }
        this.context = null;
        if (this.part != null) Files.deleteIfExists(this.part);
        this.part = null;
    }

    // NESTED TYPES
    // ONE STREAM OF THE FILE: THE UNIT ITS PACKETS COME IN, ITS CLOCK AND THE PACKETS WHOSE DECODE TIME IS NOT KNOWN YET
    private static final class Line {
        private final FFTrack track;
        private final AVStream stream;
        private final ArrayDeque<AVPacket> held = new ArrayDeque<>();
        private final PriorityQueue<Long> times = new PriorityQueue<>();
        private long delay; // HOW FAR THE MOST DELAYED PICTURE SO FAR SHOWS BEFORE ITS TURN
        private long last = Long.MIN_VALUE;
        private long next;

        private Line(final FFTrack track, final AVStream stream) {
            this.track = track;
            this.stream = stream;
        }
    }
}
