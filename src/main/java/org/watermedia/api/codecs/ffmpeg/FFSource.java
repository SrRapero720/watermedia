package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.network.NetworkAPI;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIOContext;
import org.watermedia.natives.ffmpeg.avformat.AVInputFormat;
import org.watermedia.natives.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int;
import org.watermedia.natives.ffmpeg.avformat.Seek_Pointer_long_int;
import org.watermedia.natives.ffmpeg.avformat.Write_packet_Pointer_BytePointer_int;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.IOTool;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_set;

/**
 * An input FFmpeg opened: an address, a file, a buffer or a stream. It owns every native part and the stream, and frees them
 * when it closes or fails to open. One thread uses it at a time; its {@link FFAbort} works from any.
 */
public final class FFSource implements Closeable {
    private static final Marker IT = MarkerManager.getMarker(FFSource.class.getSimpleName());
    private static final int IO_BUFFER_SIZE = 64 * 1_024;
    private static final int HEAD_SIZE = 64; // ENOUGH FOR THE EBML HEADER, WHICH TELLS WEBM FROM MATROSKA

    // YOUTUBE CDN: A REQUEST OVER 10 MiB IS SERVED AT ABOUT TWICE THE BITRATE
    private static final String YOUTUBE_CDN = "googlevideo.com";
    private static final long YOUTUBE_REQUEST_BYTES = 10L * 1_024 * 1_024;

    // THE HEADERS THE NATIVE HEADER PATCH KEEPS ON THE ORIGIN OF THE INPUT (binaries/tools/ffmpeg-headers.patch)
    private static final String[] CREDENTIAL_HEADERS = { "Authorization", "Proxy-Authorization", "Cookie", "Cookie2", NetworkAPI.X_WATERMEDIA_TOKEN, "Host" };

    // SOURCES READ THROUGH JAVA, BY THE NUMBER FFMPEG HANDS BACK AS opaque. MODS OPEN THEIRS FROM MANY THREADS
    private static final Map<Long, Input> INPUTS = new ConcurrentHashMap<>();
    private static final AtomicLong SERIAL = new AtomicLong();

    private final String url;          // null FOR A BUFFER OR A STREAM
    private final URI uri;
    private final HttpHeaders headers;
    private final Map<String, String> extra;
    private final Muldex forced;
    private final FFAbort abort;
    private final Input input;         // null WHEN FFMPEG OPENS url ITSELF
    private AVFormatContext context;   // null AFTER A REOPEN FAILED OR ONCE CLOSED
    private AVIOContext io;
    private long serial;
    private boolean closed;

    private FFSource(final String url, final URI uri, final HttpHeaders headers, final Map<String, String> extra, final ByteBuffer data, final InputStream stream,
                     final Muldex forced, final FFAbort abort) throws IOException {
        if (!CodecsAPI.ffmpegLoaded()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_NO_FFMPEG) + "Failed to open the source due to unavailable FFmpeg");
        this.url = url;
        this.uri = uri;
        this.headers = headers;
        this.extra = extra;
        this.forced = forced;
        this.abort = abort == null ? new FFAbort() : abort;
        this.input = data == null && stream == null ? null : new Input(data, stream, this.abort);
        if (stream != null) this.abort.stream(stream);
        this.connect();
    }

    // PUBLIC API
    /** Opens an address with its request headers. */
    public static FFSource open(final URI uri, final HttpHeaders headers, final FFAbort abort) throws IOException {
        return open(uri, headers, Map.of(), null, abort);
    }

    /** Opens an address with its request headers, more FFmpeg options over the usual ones and a format, detected when null. */
    public static FFSource open(final URI uri, final HttpHeaders headers, final Map<String, String> options, final Muldex muldex, final FFAbort abort) throws IOException {
        // FILE URIS GO THROUGH Path: THE RAW PATH OF ONE (/C:/x) IS NO WINDOWS PATH
        String url = uri.toString();
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            try { url = Path.of(uri).toString(); }
            catch (final RuntimeException e) { url = uri.getPath(); }
        }
        return new FFSource(url, uri, headers, options, null, null, muldex, abort);
    }

    /** Opens a file as a format, detected when null. */
    public static FFSource open(final Path path, final Muldex muldex) throws IOException { return open(path, muldex, null); }

    /** Opens a file as a format, detected when null, with the abort of the caller. */
    public static FFSource open(final Path path, final Muldex muldex, final FFAbort abort) throws IOException {
        // ABSOLUTE, SO FFMPEG NEVER READS A "scheme:" PREFIX AS A PROTOCOL
        final Path file = path.toAbsolutePath();
        return new FFSource(file.toString(), file.toUri(), new HttpHeaders(), Map.of(), null, null, muldex, abort);
    }

    /** Opens a buffer from its position as a format, detected when null; it is shared, not copied, and its position stays. */
    public static FFSource open(final ByteBuffer data, final Muldex muldex) throws IOException { return open(data, muldex, null); }

    /** Opens a buffer as a format, detected when null, with the abort of the caller. */
    public static FFSource open(final ByteBuffer data, final Muldex muldex, final FFAbort abort) throws IOException {
        return new FFSource(null, null, null, Map.of(), data.slice(), null, muldex, abort);
    }

    /** Opens a stream, which cannot seek, as a format, detected when null, and owns it, also when it fails to open. */
    public static FFSource open(final InputStream stream, final Muldex muldex) throws IOException { return open(stream, muldex, null); }

    /** Opens a stream as a format, detected when null, with the abort of the caller, and owns it. */
    public static FFSource open(final InputStream stream, final Muldex muldex, final FFAbort abort) throws IOException {
        try {
            return new FFSource(null, null, null, Map.of(), null, stream, muldex, abort);
        } catch (final IOException | RuntimeException | Error e) {
            IOTool.closeQuietly(stream);
            throw e;
        }
    }

    /** Returns the open input; it changes with every {@link #reopen()} and is missing after one that failed. */
    public AVFormatContext context() throws IOException {
        if (this.context == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_LOST) + "Failed to use the source, it is closed or could not open again");
        return this.context;
    }

    /** Returns the switch that cuts its I/O. */
    public FFAbort abort() { return this.abort; }

    /** Returns its address, or null for a buffer or a stream. */
    public URI uri() { return this.uri; }

    /** Returns FFmpeg's name of its format, such as {@code mov,mp4,m4a,3gp,3g2,mj2}. */
    public String format() throws IOException {
        final AVInputFormat format = this.context().iformat();
        return FFTool.isNull(format) ? "" : FFTool.string(format.name(), "");
    }

    /** Returns whether it is an HLS playlist. */
    public boolean hls() throws IOException { return this.url != null && this.url.contains(".m3u8") || this.format().contains("hls"); }

    /** Returns whether it is read through a stream, which only goes forward. */
    public boolean streamed() { return this.input != null && this.input.stream != null; }

    /** Returns why a read through Java failed, or null. */
    public Throwable failure() { return this.input == null ? null : this.input.failure; }

    /** Closes the input and opens it again from its start; a source that fails here is lost. */
    public void reopen() throws IOException {
        if (this.streamed()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_REOPEN_STREAM) + "Failed to open the source again, it is a stream, use a ByteBuffer or a Path");
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_CLOSED) + "Failed to open the source again, it is closed");
        this.disconnect();
        this.connect();
    }

    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        this.disconnect();
        if (this.streamed()) IOTool.closeQuietly(this.input.stream);
    }

    /** Sets the transport and probing policy an address opens with: the player's inputs and the ones of a transmux. */
    public static void options(final AVDictionary options, final URI input, final HttpHeaders headers) {
        // FFMPEG EXPECTS MICROSECONDS/BYTES WHERE THE CONFIG USES MILLISECONDS/MEBIBYTES
        final String scheme = input.getScheme() == null ? "" : input.getScheme().toLowerCase(Locale.ROOT);
        final String host = input.getHost() == null ? "" : input.getHost().toLowerCase(Locale.ROOT);
        // UNPATCHED NATIVES SEND EVERY HEADER TO ANY SERVER A REDIRECT OR AN HLS OR DASH SEGMENT POINTS AT, SO NO CREDENTIAL REACHES THEM
        if (!FFTool.patched()) for (final String name: CREDENTIAL_HEADERS)
            if (headers.has(name)) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_CREDENTIALS) + "Failed to open the source due to its "
                    + name + " header, which this FFmpeg could send to other servers: " + input + ", open it with the bundled FFmpeg");
        FFTool.configureTLS(options);
        // HLS AND DASH SEGMENTS ONLY TAKE protocol_opts. reconnect_discard (ffmpeg-http-resume.patch) RESUMES THE ONES SERVED WITHOUT RANGES
        av_dict_set(options, "protocol_opts", ":reconnect=1:reconnect_discard=1:reconnect_delay_max=5", avutil.AV_DICT_APPEND);
        // AN EMPTY headers ENDS THE REQUEST HEAD EARLY
        if (!headers.empty()) av_dict_set(options, "headers", headers.toRawString(), 0);
        probing(options);
        // THE SOCKET BUFFER OF A UDP OR RTP INPUT, LEFT UNREAD BY EVERY OTHER PROTOCOL
        av_dict_set(options, "buffer_size", "33554432", 0);
        // ONLY YOUTUBE'S CDN: ANYWHERE ELSE EACH RANGE WOULD BE ONE MORE REQUEST. ITS RANGES FOLLOW EACH OTHER ON ONE CONNECTION
        if (host.equals(YOUTUBE_CDN) || host.endsWith("." + YOUTUBE_CDN)) {
            av_dict_set(options, "request_size", String.valueOf(YOUTUBE_REQUEST_BYTES), 0);
            av_dict_set(options, "multiple_requests", "1", 0);
        }
        av_dict_set(options, "reconnect", "1", 0);
        av_dict_set(options, "reconnect_streamed", "1", 0);
        av_dict_set(options, "reconnect_delay_max", "5", 0);
        // RTMP TAKES timeout AS THE WAIT FOR AN INCOMING CONNECTION AND TURNS INTO A SERVER
        if (!scheme.startsWith("rtmp")) av_dict_set(options, "timeout", "10000000", 0);
        // THE ONLY TIMEOUT HLS AND DASH COPY TO THEIR SEGMENTS
        av_dict_set(options, "rw_timeout", "10000000", 0);
        // AN HLS SEGMENT THAT FAILS TO OPEN IS ASKED FOR AGAIN BEFORE IT IS SKIPPED
        av_dict_set(options, "seg_max_retry", "2", 0);
        // hls.c WAITS FOR THE REPLY OF THE NEXT SEGMENT BEFORE IT READS THE CURRENT ONE, SO ASKING AHEAD ONLY STARVES THE PLAYBACK
        av_dict_set(options, "http_multiple", "0", 0);
        av_dict_set(options, "rtsp_transport", "tcp", 0);
    }

    // INTERNAL API
    // THE FIRST BYTES OF WHAT WATERMEDIA CAN READ BY ITSELF, EMPTY FOR A REMOTE ADDRESS
    byte[] head() throws IOException {
        if (this.input != null) return this.input.head();
        if (!"file".equalsIgnoreCase(this.uri.getScheme())) return new byte[0];
        try (final InputStream file = Files.newInputStream(Path.of(this.url))) { return file.readNBytes(HEAD_SIZE); }
    }

    // DROPS THE END AND THE ERROR A READ LEFT IN THE BUFFER: A SHORT SEEK FORWARD WOULD FAIL AS THE END OF THE INPUT. HLS HAS NO BUFFER
    // HERE AND RESETS ITS SEGMENTS ITSELF
    void rearm() throws IOException {
        final AVIOContext pb = this.context().pb();
        if (!FFTool.isNull(pb)) pb.eof_reached(0).error(0);
    }

    // WHETHER ITS CONNECTION ONLY GOES FORWARD. PLAYLISTS AND PROTOCOLS THAT SEEK BY TIME HAVE NO BUFFER HERE, OR SAY SO
    boolean fixed() throws IOException {
        final AVIOContext pb = this.context().pb();
        return !FFTool.isNull(pb) && pb.seekable() == 0;
    }

    // WHAT TO TRY WHEN A STREAM FAILS: MANY FORMATS KEEP THEIR INDEX AT THE END
    String hint() { return this.streamed() && this.failure() == null ? ", a format that needs to go back opens from a ByteBuffer or a Path" : ""; }

    // PRIVATE HELPERS
    // OPENS THE CONTEXT AND READS ITS STREAMS. WHATEVER FAILS, NOTHING NATIVE NOR REGISTERED STAYS BEHIND
    private void connect() throws IOException {
        if (this.abort.aborted()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_ABORTED_EARLY) + "Failed to open the source, it was aborted");
        final String name = this.url != null ? this.url : this.streamed() ? "the stream" : "the buffer";
        AVInputFormat format = null;
        if (this.forced != null) {
            format = avformat.av_find_input_format(switch (this.forced.name()) {
                case "MP4", "MOV", "M4A" -> "mov";
                case "MKV", "WEBM" -> "matroska";
                default -> this.forced.name().toLowerCase(Locale.ROOT);
            });
            if (FFTool.isNull(format)) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_FORMAT) + "Failed to open the source, FFmpeg does not read " + this.forced);
        }

        final AVDictionary options = new AVDictionary();
        AVFormatContext opening = null;
        try {
            // THE POLICY MAY REFUSE THE INPUT, SO IT COMES BEFORE ANYTHING ELSE
            if (this.input == null) {
                options(options, this.uri, this.headers);
            } else {
                probing(options);
                // A PLAYLIST IN MEMORY NEVER REACHES THE DISK NOR THE NETWORK OF WHO READS IT
                av_dict_set(options, "protocol_whitelist", "crypto,data", 0);
            }
            for (final Map.Entry<String, String> option: this.extra.entrySet()) av_dict_set(options, option.getKey(), option.getValue(), 0);

            opening = avformat.avformat_alloc_context();
            if (FFTool.isNull(opening)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_ALLOC) + "Failed to allocate the input");
            opening.interrupt_callback().callback(FFAbort.INTERRUPT).opaque(this.abort.flag);
            if (this.input != null) {
                this.input.position = 0;
                this.serial = SERIAL.incrementAndGet();
                INPUTS.put(this.serial, this.input);
                final BytePointer buffer = new BytePointer(avutil.av_malloc(IO_BUFFER_SIZE));
                if (!buffer.isNull()) this.io = avformat.avio_alloc_context(buffer, IO_BUFFER_SIZE, 0, new Handle(this.serial), Input.READ, (Write_packet_Pointer_BytePointer_int) null,
                        this.streamed() ? null : Input.SEEK);
                if (FFTool.isNull(this.io)) {
                    this.io = null;
                    avutil.av_free(buffer);
                    throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_IO_ALLOC) + "Failed to allocate the reader of the source");
                }
                opening.pb(this.io);
            }

            final int opened;
            try (final BytePointer address = this.url == null ? null : new BytePointer(this.url, StandardCharsets.UTF_8)) {
                opened = avformat.avformat_open_input(opening, address, format, options);
            }
            if (opened < 0) {
                opening = null; // FFMPEG FREED IT
                if (this.abort.aborted()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_ABORTED_OPEN) + "Failed to open the source, it was aborted: " + name);
                throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_OPEN) + "Failed to open the source (" + FFTool.error(opened) + "): " + name + this.hint(), this.failure());
            }
            FFTool.keepPosition(opening);
            final int probed = avformat.avformat_find_stream_info(opening, (PointerPointer<?>) null);
            if (this.abort.aborted()) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_ABORTED_PROBE) + "Failed to open the source, its probe was aborted: " + name);
            if (probed < 0) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFSOURCE_PROBE) + "Failed to read the streams of the source (" + FFTool.error(probed) + "): " + name + this.hint(), this.failure());
            this.context = opening;
            // WHAT THE PROBE RAN INTO COMES BACK WHEN THE READ GETS THERE
            this.rearm();
            LOGGER.debug(IT, "Opened {} as {}", name, this.format());
        } finally {
            avutil.av_dict_free(options);
            if (this.context == null) {
                if (!FFTool.isNull(opening)) avformat.avformat_close_input(opening);
                this.release();
            }
        }
    }

    private void disconnect() {
        if (this.context != null) avformat.avformat_close_input(this.context);
        this.context = null;
        this.release();
    }

    // FREES THE JAVA READER ONCE NO CONTEXT USES IT: FFMPEG NEVER FREES ONE IT DID NOT OPEN
    private void release() {
        if (this.io != null) {
            avutil.av_free(this.io.buffer());
            avformat.avio_context_free(this.io);
        }
        this.io = null;
        INPUTS.remove(this.serial);
    }

    // UTILITY
    private static void probing(final AVDictionary options) {
        final long analyzeMs = WaterMediaConfig.codecs.ffmpeg.analyzeDuration;
        if (analyzeMs > 0) av_dict_set(options, "analyzeduration", String.valueOf(analyzeMs * 1_000L), 0);
        av_dict_set(options, "probesize", String.valueOf(DataTool.megabytes(WaterMediaConfig.codecs.ffmpeg.probeSize)), 0);
    }

    // NESTED TYPES
    // A POINTER THAT CARRIES THE NUMBER OF A SOURCE INSTEAD OF AN ADDRESS
    private static final class Handle extends Pointer {
        private Handle(final long serial) { this.address = serial; }
    }

    // WHAT THE NATIVE READER ASKS JAVA FOR. ONE INSTANCE OF EACH CALLBACK SERVES EVERY SOURCE (SEE FFAbort.INTERRUPT), AND NOTHING THROWN EVER
    // CROSSES THE C OF FFMPEG, WHICH COULD CRASH THE JVM: IT IS KEPT FOR THE JAVA CALL THAT STARTED THE READ
    private static final class Input {
        private static final int ENOSYS = 40;
        private static final Read_packet_Pointer_BytePointer_int READ = new Read_packet_Pointer_BytePointer_int() {
            @Override
            public int call(final Pointer opaque, final BytePointer into, final int size) {
                Input input = null;
                try {
                    input = opaque == null ? null : INPUTS.get(opaque.address());
                    return input == null ? avutil.AVERROR_EXIT : input.read(into, size);
                } catch (final Throwable e) {
                    if (input != null) input.failure = e;
                    return avutil.AVERROR_EXTERNAL;
                }
            }
        };
        private static final Seek_Pointer_long_int SEEK = new Seek_Pointer_long_int() {
            @Override
            public long call(final Pointer opaque, final long offset, final int whence) {
                Input input = null;
                try {
                    input = opaque == null ? null : INPUTS.get(opaque.address());
                    if (input == null) return avutil.AVERROR_EXIT;
                    final int size = input.data.limit();
                    final int from = whence & ~avformat.AVSEEK_FORCE;
                    if (from == avformat.AVSEEK_SIZE) return size;
                    // SEEK_SET, SEEK_CUR AND SEEK_END OF C. A CRAFTED OFFSET THAT WRAPS TURNS NEGATIVE
                    final long target = from == 0 ? offset : from == 1 ? input.position + offset : from == 2 ? size + offset : -1L;
                    if (target < 0) return -ENOSYS;
                    input.position = target;
                    return target;
                } catch (final Throwable e) {
                    if (input != null) input.failure = e;
                    return avutil.AVERROR_EXTERNAL;
                }
            }
        };

        private final ByteBuffer data;
        private final InputStream stream;
        private final FFAbort abort;
        private final byte[] chunk;
        private final byte[] head = new byte[HEAD_SIZE];
        private int headLength;
        private long position;
        private volatile Throwable failure;

        private Input(final ByteBuffer data, final InputStream stream, final FFAbort abort) {
            this.data = data;
            this.stream = stream;
            this.abort = abort;
            this.chunk = stream == null ? null : new byte[IO_BUFFER_SIZE];
        }

        // AT LEAST ONE BYTE, OR AN ERROR: A ZERO WOULD MAKE FFMPEG ASK FOREVER
        private int read(final BytePointer into, final int size) throws IOException {
            if (this.abort.raised()) return avutil.AVERROR_EXIT;
            if (this.data != null) {
                if (this.position >= this.data.limit()) return avutil.AVERROR_EOF;
                final int length = (int) Math.min(size, this.data.limit() - this.position);
                into.limit(length).asBuffer().put(this.data.slice((int) this.position, length));
                this.position += length;
                return length;
            }
            // A BROKEN STREAM IS NOT ASKED AGAIN
            if (this.failure != null) return avutil.AVERROR_EXTERNAL;
            final int length = this.abort.read(this.stream, this.chunk, Math.min(size, this.chunk.length));
            if (length < 0) return avutil.AVERROR_EOF;
            into.put(this.chunk, 0, length);
            final int kept = Math.min(length, HEAD_SIZE - this.headLength);
            System.arraycopy(this.chunk, 0, this.head, this.headLength, kept);
            this.headLength += kept;
            return length;
        }

        private byte[] head() {
            if (this.data == null) return this.head.clone();
            final byte[] first = new byte[Math.min(HEAD_SIZE, this.data.limit())];
            this.data.get(0, first);
            return first;
        }
    }
}
