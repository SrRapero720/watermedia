package org.watermedia.api.player;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.codecs.ffmpeg.FFAbort;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.codecs.ffmpeg.FFDemuxer;
import org.watermedia.api.codecs.ffmpeg.FFSource;
import org.watermedia.api.codecs.ffmpeg.FFTrack;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.NetRequest;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Track;
import org.watermedia.api.util.Warning;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionaryEntry;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.ThreadTool;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.concurrent.ThreadFactory;

import static org.watermedia.WaterMedia.LOGGER;

// WHAT ONE RUN OF FFMediaPlayer READS AND DECODES, ON THREADS OF ITS OWN: A READER PER INPUT (THE MAIN ONE AND A SEPARATE AUDIO TRACK) AND A DECODER
// PER TRACK, WITH QUEUES BETWEEN THEM. THE PLAYER CONSUMES THE FRAMES FROM ONE THREAD AND CLOSES IT. NOTHING HERE KNOWS THE CLOCK: THE PLAYER SAYS WHERE
// TO SEEK, WHAT IS TOO OLD TO MATTER (THE FLOOR) AND WHEN TO REST
final class Pipeline {
    private static final Marker IT = MarkerManager.getMarker(Pipeline.class.getSimpleName());
    // OWNED WORKERS NAMED BY THE PLAYER'S GROUP, FFThread-<PLAYER>-<ROLE>
    private static final ThreadFactory THREADS = ThreadTool.workerFactory("FFThread", Thread.NORM_PRIORITY);
    private static final long PARK_MS = 50L; // A PARKED READER RECHECKS: A QUEUE THAT EMPTIED WAKES NOBODY

    // READ AHEAD: A READER STOPS ONCE ITS QUEUE HOLDS THIS MUCH MEDIA IN MORE THAN A FEW PACKETS, OR THIS MANY BYTES
    private static final long READ_AHEAD_MS = 20_000L;
    private static final int READ_AHEAD_PACKETS = 25;
    private static final long VIDEO_PACKET_QUEUE_BYTES = 16L * 1_024 * 1_024;
    private static final long AUDIO_PACKET_QUEUE_BYTES = 8L * 1_024 * 1_024;
    private static final int VIDEO_FRAME_QUEUE_SLOTS = 3;
    private static final int AUDIO_FRAME_QUEUE_SLOTS = 9;

    // NO FLOOR AT ALL, HOW FAR PAST AN INSTANT THE QUEUES MUST REACH FOR A FLOOR THERE TO NEED NO SEEK, HOW LATE A PICTURE IS BEFORE A DECODER IN A
    // RUSH LEAPS TO A KEYFRAME, AND WHAT A PICTURE LASTS WHEN NOBODY SAYS
    static final long NONE = Long.MIN_VALUE;
    private static final long COVER_MARGIN_MS = 500L;
    private static final long RUSH_LATE_MS = 250L;
    private static final long FRAME_MS = 1_000L / 30L;

    private static final int HEAD_BYTES = 64 * 1_024; // ENOUGH TO FIND THE SIGNATURE OF A REGISTERED FORMAT

    // LANGUAGES: THE ISO 639-2/B CODES CONTAINERS MAY CARRY, MAPPED TO THE 639-2/T ONES Locale REPORTS
    private static final Map<String, String> BIBLIOGRAPHIC = Map.ofEntries(
            Map.entry("alb", "sqi"), Map.entry("arm", "hye"), Map.entry("baq", "eus"), Map.entry("bur", "mya"), Map.entry("chi", "zho"), Map.entry("cze", "ces"), Map.entry("dut", "nld"),
            Map.entry("fre", "fra"), Map.entry("geo", "kat"), Map.entry("ger", "deu"), Map.entry("gre", "ell"), Map.entry("ice", "isl"), Map.entry("mac", "mkd"), Map.entry("mao", "mri"),
            Map.entry("may", "msa"), Map.entry("per", "fas"), Map.entry("rum", "ron"), Map.entry("slo", "slk"), Map.entry("tib", "bod"), Map.entry("wel", "cym"));

    // WHAT TO PLAY
    private final String group;
    private final URI uri;
    private final HttpHeaders headers;
    private final boolean videoWanted;
    private final AudioChoice audioChoice; // null: NO AUDIO WANTED
    private final Host host;

    // INPUTS AND TRACKS, SET BY THE MAIN READER BEFORE IT REPORTS THEM OPEN
    private final Input main = new Input("main");
    private final Input track = new Input("track");
    private MediaInfo.Track videoTrack, audioTrack; // null WHEN IT DOES NOT PLAY
    private Input sound = this.main;                // THE INPUT THE SOUND COMES FROM
    private Decoder videoDecoder, audioDecoder;
    private Resampler resampler;                    // TO THE PCM OF THE ENGINE
    private long durationMs;
    private boolean hls;
    private List<AudioStream> audioStreams = List.of();
    private AudioStream audioStream;
    private volatile boolean open;

    // THREADS: STARTED BY THE MAIN READER ONCE THE INPUTS ARE OPEN AND ALIVE UNTIL stop()
    private volatile Thread videoThread;
    private volatile Thread audioThread;

    // QUEUES
    private final PacketQueue videoPackets = new PacketQueue();
    private final PacketQueue audioPackets = new PacketQueue();
    private final FrameQueue<IFrame> videoFrames = new FrameQueue<>(VIDEO_FRAME_QUEUE_SLOTS);
    private final FrameQueue<Samples> audioFrames = new FrameQueue<>(AUDIO_FRAME_QUEUE_SLOTS);

    // SEEK STATE, WRITTEN UNDER control: EVERY SEEK OPENS A GENERATION. PACKETS AND FRAMES CARRY THE ONE THEY WERE READ IN, SO
    // WHAT A NEWER SEEK LEFT BEHIND IS DROPPED WHEREVER IT IS FOUND, AND A FRAME THAT ENDS BEFORE THE FLOOR IS DROPPED AS IT DECODES
    private final Object control = new Object();
    private volatile int generation;
    private volatile long seekMs;
    private volatile long floorMs = NONE;
    private volatile boolean held;
    // A CLOCK TOO FAST TO FOLLOW: WHERE IT IS WHILE THE PICTURE LEAPS BETWEEN KEYFRAMES AND WHILE THE SOUND IS SKIPPED WITHOUT DECODING IT, ELSE NONE
    private volatile long rushMs = NONE;
    private volatile long mutedMs = NONE;
    private volatile boolean leapt; // THE PICTURE SKIPPED PARTS OF THIS GENERATION, SO ONLY A SEEK SHOWS EVERY FRAME AGAIN
    // THE GENERATION WHOSE END OF INPUT EACH DECODER DRAINED, AND THE PICTURES DECODED SO FAR
    private volatile int videoDone = -1;
    private volatile int audioDone = -1;
    private volatile long videoDecoded;

    // STATE
    private volatile boolean aborted;
    private boolean closed;
    private boolean reached; // FFMPEG WAS ASKED TO OPEN THE SOURCE

    // ANOMALY LATCHES: EACH REPEATABLE ANOMALY IS LOGGED ONCE PER RUN
    private boolean videoWarned;
    private boolean audioWarned;

    // NOTHING OPENS UNTIL start(). A null audio PLAYS NONE
    Pipeline(final String group, final URI uri, final HttpHeaders headers, final boolean video, final AudioChoice audio, final Host host) {
        this.group = group;
        this.uri = uri;
        this.headers = headers;
        this.videoWanted = video;
        this.audioChoice = audio;
        this.host = host;
    }

    // CONTROL
    void start() {
        this.main.thread = this.thread("demux", this::run);
        this.main.thread.start();
    }

    // SENDS EVERY TRACK TO targetMs AS A NEW GENERATION AND RETURNS IT. A PRECISE SEEK DROPS WHAT PLAYS BEFORE THE TARGET AS IT DECODES, ANY OTHER STARTS
    // WHERE EACH INPUT LANDS. FROM ANY THREAD, AND BEFORE start() FOR THE POSITION THE RUN OPENS AT
    int seek(final long targetMs, final boolean precise) {
        synchronized (this.control) {
            this.seekMs = targetMs;
            this.floorMs = precise ? targetMs : NONE;
            this.rushMs = NONE;
            this.leapt = false;
            this.generation++;
            // A READER BLOCKED ON THE NETWORK IS CUT SHORT INSTEAD OF WAITED FOR
            if (this.main.live && this.main.abort != null) this.main.abort.interrupt();
            if (this.track.live && this.track.abort != null) this.track.abort.interrupt();
            this.control.notifyAll();
            return this.generation;
        }
    }

    // RAISES THE FLOOR OF A GENERATION: A FRAME THAT ENDS BEFORE ms IS DROPPED AS IT DECODES, BEFORE IT LEAVES THE GPU OR TAKES A SLOT. FROM ANY THREAD
    void floor(final int generation, final long ms) {
        synchronized (this.control) {
            if (generation == this.generation && ms > this.floorMs) this.floorMs = ms;
        }
    }

    // LEAPS BETWEEN THE KEYFRAMES BEHIND A CLOCK AT ms THAT RUNS FASTER THAN THE PICTURE DECODES, OR NOT WITH NONE
    void rush(final long ms) { this.rushMs = ms; }
    boolean leapt() { return this.leapt; }

    // DROPS THE SOUND BEFORE ms WITHOUT DECODING IT AND KEEPS THE REST FOR LATER, OR DECODES AGAIN WITH NONE
    void mute(final long ms) {
        if (this.mutedMs == ms) return;
        final boolean changed = this.mutedMs == NONE || ms == NONE;
        this.mutedMs = ms;
        if (changed) synchronized (this.control) { this.control.notifyAll(); }
    }

    // PARKS THE READERS, AS A PAUSED PLAYER WANTS; A SEEK IS STILL SERVED. FROM THE THREAD THAT CONSUMES THE FRAMES
    void hold(final boolean held) {
        if (this.held == held) return;
        synchronized (this.control) {
            this.held = held;
            this.control.notifyAll();
        }
    }

    // CUTS EVERY OPEN, READ AND SEEK SHORT AND WAKES THE READERS; RETURNS AT ONCE
    void abort() {
        synchronized (this.control) {
            this.aborted = true;
            this.control.notifyAll();
        }
        if (this.main.abort != null) this.main.abort.abort();
        if (this.track.abort != null) this.track.abort.abort();
        // THE OPEN MAY WAIT FOR THE CACHE OF THE HOST, WHICH ONLY AN INTERRUPT CUTS SHORT
        final Thread demux = this.main.thread;
        if (demux != null && !this.open) demux.interrupt();
    }

    // ABORTS THE QUEUES AND JOINS EVERY THREAD, THE MAIN READER FIRST SO NOTHING STARTS BEHIND IT
    void stop() {
        this.abort();
        this.videoPackets.abort();
        this.audioPackets.abort();
        this.videoFrames.abort();
        this.audioFrames.abort();
        final boolean wasInterrupted = Thread.interrupted();
        final Thread demux = this.main.thread;
        if (demux != null) ThreadTool.join(demux);
        // READ ONCE THE MAIN READER IS GONE, WHICH IS THE ONE THAT STARTS THEM
        for (final Thread thread: new Thread[] { this.track.thread, this.videoThread, this.audioThread })
            if (thread != null) ThreadTool.join(thread);
        this.main.thread = null;
        this.track.thread = null;
        this.videoThread = null;
        this.audioThread = null;
        if (wasInterrupted) Thread.currentThread().interrupt();
    }

    // STOPS THE THREADS AND CLOSES WHAT IS LEFT IN THE QUEUES, THE DECODERS AND THE INPUTS; A SECOND CALL DOES NOTHING
    void close() {
        if (this.closed) return;
        this.closed = true;
        this.stop();
        this.videoFrames.free();
        this.audioFrames.free();
        IOTool.closeQuietly(this.videoDecoder);
        IOTool.closeQuietly(this.audioDecoder);
        IOTool.closeQuietly(this.resampler);
        IOTool.closeQuietly(this.main.demuxer);
        IOTool.closeQuietly(this.track.demuxer);
    }

    boolean owns(final Thread thread) {
        return thread == this.main.thread || thread == this.track.thread || thread == this.videoThread || thread == this.audioThread;
    }

    // STATE. WHAT THE OPEN FOUND IS READ ONLY AFTER Host.opened, AND SAYS NOTHING BEFORE
    FrameQueue<IFrame> videoFrames() { return this.videoFrames; }
    FrameQueue<Samples> audioFrames() { return this.audioFrames; }
    boolean video() { return this.open && this.videoTrack != null; }
    boolean audio() { return this.open && this.audioTrack != null; }
    MediaInfo.Track videoTrack() { return this.videoTrack; }
    long durationMs() { return this.durationMs; }
    boolean hls() { return this.open && this.hls; }
    URI uri() { return this.uri; }
    int generation() { return this.generation; }

    // EVERY AUDIO STREAM OF THE INPUTS IT OPENED, THE MAIN ONE'S FIRST, AND THE ONE THAT DECODES, OR null
    List<AudioStream> audioStreams() { return this.audioStreams; }
    AudioStream audioStream() { return this.audioStream; }

    // THE MEDIA QUEUED AHEAD OF EACH DECODER, AT LEAST 1 WHILE A PACKET WAITS
    long videoBuffered() { return this.videoPackets.durationMs(); }
    long audioBuffered() { return this.audioPackets.durationMs(); }

    // WHETHER A DECODER HAS ms OF MEDIA QUEUED, OR ALL IT CAN HAVE: UP TO THE END OF ITS INPUT OR UNTIL A BYTE LIMIT STOPS ITS READER
    boolean videoHolds(final long ms) { return this.videoPackets.durationMs() >= ms || this.videoPackets.closed() || this.capped(this.main); }
    boolean audioHolds(final long ms) { return this.audioPackets.durationMs() >= ms || this.audioPackets.closed() || this.capped(this.sound); }

    // THE MEDIA QUEUED FOR THE TRACK THAT HAS THE LEAST, Long.MAX_VALUE WHEN NONE HAS MORE TO COME
    long buffered() {
        long least = Long.MAX_VALUE;
        if (this.videoComing()) least = Math.min(least, this.videoBuffered());
        if (this.audioComing()) least = Math.min(least, this.audioBuffered());
        return least;
    }

    // WHETHER MORE FRAMES MAY COME IN THIS GENERATION: THE INPUT HAS NOT ENDED AND THE TRACK IS NOT ONE THE OTHER LEFT BEHIND
    boolean videoComing() { return this.video() && this.videoDone != this.generation && !this.sparse(true); }
    boolean audioComing() { return this.audio() && this.audioDone != this.generation && !this.sparse(false); }

    // WHETHER EVERY TRACK REACHED THE END OF ITS INPUT AND DECODED ALL OF IT; THE FRAMES MAY STILL WAIT IN THEIR QUEUES
    boolean ended() {
        final int generation = this.generation;
        return this.open && (this.videoTrack == null || this.videoDone == generation) && (this.audioTrack == null || this.audioDone == generation);
    }

    // THE PICTURES THE DECODER PRODUCED IN THIS RUN, THE ONES A FLOOR DROPPED INCLUDED
    long videoDecoded() { return this.videoDecoded; }

    // WHETHER EVERYTHING UP TO targetMs WAS ALREADY READ, SO A FLOOR THERE LANDS WITHOUT A SEEK
    boolean covers(final long targetMs) {
        if (this.videoPackets.corrected() || this.audioPackets.corrected()) return false;
        // SATURATED: A TARGET NEAR Long.MAX_VALUE WOULD WRAP AND PASS FOR COVERED
        final long reach = targetMs > Long.MAX_VALUE - COVER_MARGIN_MS ? Long.MAX_VALUE : targetMs + COVER_MARGIN_MS;
        return (!this.videoComing() || this.videoPackets.lastMs() >= reach) && (!this.audioComing() || this.audioPackets.lastMs() >= reach);
    }

    // WHETHER THE READER OF THE MAIN INPUT ENDED ON ITS OWN, WITHOUT stop()
    boolean demuxDied() {
        final Thread demux = this.main.thread;
        return demux != null && !demux.isAlive();
    }

    // WHERE THE PICTURES DECODE. WITHOUT FFMPEG NOTHING DOES IT ON A GPU
    boolean hardware() { return this.open && this.videoDecoder instanceof final FFDecoder ffmpeg && ffmpeg.hardware(); }
    boolean vulkan() { return this.open && this.videoDecoder instanceof final FFDecoder ffmpeg && ffmpeg.vulkan(); }
    boolean filters() { return this.open && this.videoDecoder instanceof final FFDecoder ffmpeg && ffmpeg.filters(); }

    // WHAT THE INPUTS AND THEIR DECODERS WARNED ABOUT SO FAR
    List<Warning> warnings() {
        if (!this.open) return List.of();
        final List<Warning> all = new ArrayList<>(this.main.demuxer.warnings());
        if (this.track.demuxer != null) all.addAll(this.track.demuxer.warnings());
        return all;
    }

    // READER THREADS
    // THE MAIN READER: OPENS THE INPUTS AND THE DECODERS, REPORTS THEM AND STARTS EVERY OTHER THREAD BEFORE IT READS
    private void run() {
        try {
            this.open();
            this.open = true;
            this.host.opened(this);
        } catch (final Throwable e) {
            // AN OPEN CUT SHORT BY stop()/RESTART/RELEASE IS NOT A FAILURE: THE INTERRUPTED LIFECYCLE LANDS ON STOPPED BY ITSELF AND NO EXCEPTION
            // LEAKS INTO THE NEXT RUN
            if (this.aborted) {
                LOGGER.debug(IT, this.reached ? "Open aborted by stop/restart: {}" : "Load aborted by stop/restart before its source opened: {}", this.uri);
                return;
            }
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_OPEN_LOG) + "Failed to open {}", this.uri, e);
            this.host.failed(e);
            return;
        }
        LOGGER.debug(IT, "Readers starting: video={}, audio={}, separate audio={}", this.videoTrack, this.audioTrack, this.sound == this.track);

        // A stop() THAT CAME DURING THE OPEN JOINS THIS THREAD FIRST AND THE OTHERS AFTER IT, SO NOTHING IS LEFT RUNNING BEHIND
        if (this.videoTrack != null) {
            this.videoThread = this.thread("video", this::decodeVideo);
            this.videoThread.start();
        }
        if (this.audioTrack != null) {
            this.audioThread = this.thread("audio", this::decodeAudio);
            this.audioThread.start();
        }
        if (this.sound == this.track) {
            this.track.thread = this.thread("track", () -> this.read(this.track));
            this.track.thread.start();
        }
        this.read(this.main);
    }

    // THE LOOP OF A READER: THE SEEK OF A NEW GENERATION FIRST, THEN A PARK WHILE HELD, AT THE END OF ITS INPUT OR WITH ENOUGH QUEUED,
    // ELSE ONE PACKET INTO THE QUEUE OF ITS TRACK. EACH INPUT HAS ITS OWN, SO A SLOW OR FULL ONE NEVER KEEPS THE OTHER FROM READING
    private void read(final Input input) {
        final boolean first = input == this.main;
        int served = 0;
        boolean eof = false;
        long packets = 0;
        try {
            while (true) {
                final boolean fed = eof || this.fed(input);
                final int generation;
                final long targetMs;
                synchronized (this.control) {
                    if (this.aborted) break;
                    input.live = true; // FROM HERE ON A SEEK CUTS ITS I/O SHORT
                    generation = this.generation;
                    targetMs = this.seekMs;
                    if (generation == served && (this.held || fed)) {
                        this.control.wait(PARK_MS);
                        continue;
                    }
                }

                if (generation != served) {
                    // WHAT IS QUEUED BELONGS TO THE OLD POSITION
                    eof = false;
                    served = generation;
                    if (first) this.videoPackets.flush();
                    if (input == this.sound) this.audioPackets.flush();
                    try {
                        if (!input.demuxer.seek(targetMs)) this.restart(input);
                        LOGGER.debug(IT, "Seek to {}ms served by the {} input (generation={})", targetMs, input.name, generation);
                    } catch (final IOException e) {
                        // A SEEK AN ABORT OR A NEWER ONE CUT SHORT IS SERVED BY THE NEXT PASS
                        if (this.aborted) break;
                        if (this.generation != served) continue;
                        if (first) {
                            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_SEEK_LOG) + "Failed to seek to {}ms, stopping the pipeline", targetMs);
                            this.host.failed(new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_SEEK) + "Failed to seek to " + targetMs + "ms, the input is lost", e));
                            return;
                        }
                        LOGGER.warn(IT, "The audio track failed to seek to {}ms, the picture goes on without it", targetMs, e);
                        this.audioPackets.finish(served);
                        eof = true;
                    }
                    continue;
                }

                Packet packet;
                try {
                    packet = input.demuxer.packet();
                } catch (final IOException e) {
                    // A READ AN ABORT OR A NEWER SEEK CUT SHORT IS NOT THE END OF THE INPUT, WHILE ONE THAT BROKE IS
                    if (this.aborted) break;
                    if (this.generation != served) continue;
                    LOGGER.debug(IT, "The {} input broke after {} packets, which ends it", input.name, packets, e);
                    packet = null;
                }
                if (packet == null) {
                    // THE PLAYER HANDLES REPEAT AND ENDED ONCE EVERY DECODED FRAME IS OUT, AND UNTIL A SEEK COMES THE READER STAYS PARKED
                    eof = true;
                    LOGGER.debug(IT, "The {} input reached its end after {} packets", input.name, packets);
                    if (first && this.videoTrack != null) this.videoPackets.finish(served);
                    if (input == this.sound && this.audioTrack != null) this.audioPackets.finish(served);
                    continue;
                }
                packets++;
                // BY KIND AND NOT BY TRACK: A SOURCE THAT STARTED OVER HAS NEW ONES
                final boolean video = packet.track().kind() != MediaType.AUDIO;
                (video ? this.videoPackets : this.audioPackets).put(packet, served);
                // A COVER PICTURE IS ALL ITS TRACK HAS, AND EVERY SEEK SENDS IT AGAIN: NOTHING ELSE WAITS FOR THAT TRACK
                if (video && packet.track().cover()) this.videoPackets.finish(served);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final Throwable e) {
            // WHATEVER AN ABORT LEFT HALF DONE IS NOT A FAILURE
            if (!this.aborted) {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_READ) + "Failed to read the {} input due to an exception", input.name, e);
                this.host.failed(e);
            }
        } finally {
            LOGGER.debug(IT, "The {} reader exits after {} packets", input.name, packets);
        }
    }

    // WHETHER THE QUEUES AN INPUT FEEDS HAVE ENOUGH, AND ONE THAT FEEDS NONE HAS NOTHING TO READ FOR. OF TWO TRACKS OF ONE INPUT, A QUEUE AT
    // ITS BYTE LIMIT STOPS IT, AND SO DOES ONE WITH ENOUGH BESIDE ANOTHER THAT HAS ENOUGH TOO OR STAYS EMPTY (SEE sparse)
    private boolean fed(final Input input) {
        final boolean video = input == this.main && this.videoTrack != null;
        final boolean audio = input == this.sound && this.audioTrack != null;
        final boolean videoEnough = video && enough(this.videoPackets, VIDEO_PACKET_QUEUE_BYTES);
        final boolean audioEnough = audio && enough(this.audioPackets, AUDIO_PACKET_QUEUE_BYTES);
        if (!video || !audio) return video ? videoEnough : !audio || audioEnough;
        return this.capped(input) || videoEnough && (audioEnough || this.audioPackets.empty()) || audioEnough && this.videoPackets.empty();
    }

    // WHETHER A QUEUE THE INPUT FEEDS IS AT ITS BYTE LIMIT, WHICH PARKS ITS READER: NOTHING MORE COMES UNTIL A DECODER TAKES SOME
    private boolean capped(final Input input) {
        return input == this.main && this.videoTrack != null && this.videoPackets.byteSize() >= VIDEO_PACKET_QUEUE_BYTES
                || input == this.sound && this.audioTrack != null && this.audioPackets.byteSize() >= AUDIO_PACKET_QUEUE_BYTES;
    }

    // THE TRACK OF A SHARED INPUT THAT STAYS EMPTY WHILE THE OTHER ONE FILLED UP: NOTHING OF IT IS NEAR (COVER ART, A LATE OR BADLY
    // INTERLEAVED TRACK), SO NOBODY WAITS FOR IT
    private boolean sparse(final boolean video) {
        if (this.sound != this.main || this.videoTrack == null || this.audioTrack == null) return false;
        return video ? this.videoPackets.empty() && enough(this.audioPackets, AUDIO_PACKET_QUEUE_BYTES)
                : this.audioPackets.empty() && enough(this.videoPackets, VIDEO_PACKET_QUEUE_BYTES);
    }

    // DECODER THREADS
    // DECODES ITS QUEUE UNTIL stop(): A SEEK ONLY CHANGES THE GENERATION OF THE PACKETS THAT COME, AND THE END OF THE INPUT DRAINS THE CODEC
    private void decodeVideo() {
        final Decoder decoder = this.videoDecoder;
        final FFDecoder ffmpeg = decoder instanceof final FFDecoder own ? own : null;
        int decoding = -1; // THE GENERATION THE CODEC DECODES
        long nextMs = 0L;  // WHERE A PICTURE WITHOUT A TIME GOES
        boolean keyless = false; // THE CODEC WAS LEFT WITHOUT ITS REFERENCES, SO NOTHING COUNTS UNTIL A KEYFRAME
        long produced = 0;
        for (PacketQueue.Entry entry; (entry = this.videoPackets.take()) != null;) {
            final Packet packet = entry.packet(); // null AT THE END OF THE INPUT, WHICH DRAINS WHAT THE DECODER STILL HOLDS
            final int generation = this.generation;
            if (entry.generation() != generation) { // LEFT BEHIND BY A SEEK
                if (packet != null) packet.close();
                continue;
            }
            // A DECODER THE CLOCK LEFT BEHIND ONLY DECODES THE KEYFRAMES CLOSEST TO IT, EACH ONE ALONE
            final long rush = this.rushMs;
            final boolean leap = rush != NONE && packet != null && packet.timeMs() != Frame.NO_TIME && packet.timeMs() < rush - RUSH_LATE_MS;
            if (packet != null && packet.key()) keyless = false;
            if (leap && this.videoPackets.skip(rush) || packet != null && !packet.key() && (leap || keyless && generation == decoding)) {
                packet.close();
                continue;
            }
            try {
                // A NEW POSITION, OR A KEYFRAME ALONE: NOTHING THE CODEC STILL HOLDS GOES WITH IT. THE FLUSH ALSO REOPENS A CODEC THAT DRAINED
                if (generation != decoding || leap) {
                    if (decoding >= 0) decoder.flush();
                    if (generation != decoding) nextMs = Math.max(0L, this.floorMs);
                    decoding = generation;
                }
                if (ffmpeg != null) ffmpeg.floor(leap ? NONE : this.floorMs);
                decoder.packet(packet);
                boolean drained = !leap; // A KEYFRAME ALONE COMES OUT ONCE THE CODEC KNOWS THAT NOTHING FOLLOWS IT
                while (true) {
                    final IFrame frame = decoder.frame();
                    if (frame == null) {
                        if (drained) break;
                        drained = true;
                        decoder.packet(null);
                        continue;
                    }
                    if (ffmpeg == null) this.videoDecoded++;
                    // A SEEK CAME WHILE THE PACKET DECODED: THE REST OF ITS FRAMES BELONG TO THE OLD POSITION AND THE NEXT ENTRY FLUSHES THEM
                    if (generation != this.generation) {
                        FrameQueue.close(frame);
                        break;
                    }
                    final long lengthMs = frame.durationMs() > 0L ? frame.durationMs() : FRAME_MS;
                    final long timeMs = frame.timeMs() != Frame.NO_TIME ? frame.timeMs() : nextMs;
                    nextMs = timeMs + lengthMs;
                    if (!leap && nextMs <= this.floorMs) {
                        FrameQueue.close(frame);
                        continue;
                    }
                    if (!this.videoFrames.put(frame, timeMs, lengthMs, generation)) return;
                    produced++;
                    if (ffmpeg != null) ffmpeg.floor(leap ? NONE : this.floorMs);
                }
                if (leap) {
                    decoder.flush();
                    keyless = this.leapt = true;
                }
            } catch (final IOException | RuntimeException e) {
                if (this.aborted) break;
                if (!this.videoWarned) LOGGER.warn(IT, "The video decoder failed on a packet, which is skipped", e);
                this.videoWarned = true;
            } finally {
                if (ffmpeg != null) this.videoDecoded = ffmpeg.decoded();
            }
            if (packet == null) this.videoDone = generation; // EVERY FRAME OF THIS GENERATION IS OUT
        }
        LOGGER.debug(IT, "Video decode exiting (decoded: {}, queued: {})", this.videoDecoded, produced);
    }

    private void decodeAudio() {
        final Decoder decoder = this.audioDecoder;
        final FFDecoder ffmpeg = decoder instanceof final FFDecoder own ? own : null;
        int decoding = -1;
        long nextMs = 0L;
        long produced = 0;
        boolean skipped = false; // SOUND WAS DROPPED UNDECODED, SO WHAT COMES DOES NOT FOLLOW WHAT THE CODEC HOLDS
        for (PacketQueue.Entry entry; (entry = this.audioPackets.take()) != null;) {
            final Packet packet = entry.packet();
            final int generation = entry.generation();
            boolean drop = generation != this.generation;
            // SOUND NOBODY CAN HEAR IS NOT DECODED: IT WAITS HERE UNTIL THE CLOCK PASSES IT OR IT IS HEARD AGAIN
            if (packet != null) try {
                for (long muted; !drop && (muted = this.mutedMs) != NONE;) {
                    if (packet.timeMs() == Frame.NO_TIME || packet.timeMs() + packet.durationMs() <= muted) drop = skipped = true;
                    synchronized (this.control) {
                        if (!drop && !this.aborted && generation == this.generation && this.mutedMs != NONE) this.control.wait(PARK_MS / 5L);
                    }
                    drop |= this.aborted || generation != this.generation;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                drop = true;
            }
            if (drop) {
                if (packet != null) packet.close();
                continue;
            }
            try {
                if (generation != decoding || skipped) {
                    if (decoding >= 0) {
                        decoder.flush();
                        this.resampler.flush();
                    }
                    if (generation != decoding) nextMs = 0L;
                    decoding = generation;
                    skipped = false;
                }
                if (ffmpeg != null) ffmpeg.floor(this.floorMs);
                decoder.packet(packet);
                while (generation == this.generation) {
                    Samples block = decoder.samples();
                    final boolean tail = block == null;
                    if (tail && packet != null) break;
                    if (!tail) {
                        final long timeMs = block.timeMs() != Frame.NO_TIME ? block.timeMs() : nextMs;
                        nextMs = timeMs + block.count() * 1_000L / block.sampleRate();
                        // SOUND THAT ENDS BEFORE THE FLOOR IS DROPPED BEFORE THE RESAMPLER SEES IT
                        if (nextMs <= this.floorMs) continue;
                        if (block.timeMs() == Frame.NO_TIME) block = new Samples(block.pcm(), block.type(), block.channels(), block.sampleRate(), timeMs);
                    }
                    // THE RESAMPLER GIVES WHAT IT STILL HOLDS AT THE END
                    final Samples pcm = this.resampler.samples(block);
                    if (pcm.count() > 0) {
                        final long lengthMs = pcm.count() * 1_000L / pcm.sampleRate();
                        final long timeMs = pcm.timeMs() != Frame.NO_TIME ? pcm.timeMs() : nextMs;
                        if (tail) nextMs = timeMs + lengthMs;
                        if (!this.audioFrames.put(direct(pcm), timeMs, lengthMs, generation)) return;
                        produced++;
                    }
                    if (tail) break;
                }
            } catch (final IOException | RuntimeException e) {
                if (this.aborted) break;
                if (!this.audioWarned) LOGGER.warn(IT, "The audio decoder failed on a packet, which is skipped", e);
                this.audioWarned = true;
            }
            if (packet == null) this.audioDone = generation;
        }
        LOGGER.debug(IT, "Audio decode exiting (queued: {})", produced);
    }

    // OPEN
    // OPENS THE INPUTS, PICKS THE TRACKS AND OPENS THEIR DECODERS
    private void open() throws IOException {
        this.main.demuxer = this.demuxer(this.uri, this.main);
        final MediaInfo info = this.main.demuxer.info();
        this.durationMs = info.durationMs();
        this.hls = this.main.demuxer instanceof final FFDemuxer ffmpeg && ffmpeg.hls();

        // THE MAIN PICTURE, OR A COVER WHEN THERE IS NOTHING ELSE
        MediaInfo.Track video = this.videoWanted ? info.video() : null;
        if (this.videoWanted && video == null) for (final MediaInfo.Track candidate: info.tracks()) if (video == null && candidate.cover()) video = candidate;

        // AUDIO: THE PICKED ORIGIN, ELSE THE SEPARATE TRACK OF THE PREFERRED LANGUAGE, ELSE THE FIRST ONE (THE PLATFORM'S
        // ORIGINAL), ELSE THE MAIN INPUT. A TRACK THAT FAILS TO OPEN FALLS BACK TO THE MAIN INPUT'S OWN AUDIO
        final AudioChoice choice = this.audioChoice;
        MediaInfo.Track audio = null;
        int origin = AudioChoice.MAIN;
        if (choice != null) {
            final List<Track> tracks = choice.tracks();
            origin = choice.track();
            if (origin < AudioChoice.MAIN || origin >= tracks.size()) {
                origin = AudioChoice.MAIN;
                int best = -1;
                for (int i = 0; i < tracks.size(); i++) {
                    final int score = match(choice.language(), tracks.get(i).lang());
                    if (score <= best) continue;
                    best = score;
                    origin = i;
                }
            }
            // THE PICKED STREAM BELONGS TO THE PICKED ORIGIN ONLY
            final int wanted = origin == choice.track() ? choice.stream() : -1;
            if (origin >= 0) {
                try {
                    this.track.demuxer = this.demuxer(tracks.get(origin).uri(), this.track);
                    audio = this.pick(this.track, wanted, choice.language(), tracks.get(origin));
                    if (audio != null) this.sound = this.track;
                    else LOGGER.warn(IT, "The audio track {} has no sound, falling back to the main input", tracks.get(origin).uri());
                } catch (final IOException | RuntimeException e) {
                    // A stop()/RESTART CUT THE TRACK OPEN SHORT: THE WHOLE SETUP IS ABANDONED, THERE IS NOTHING TO FALL BACK TO
                    if (this.aborted) throw e;
                    LOGGER.warn(IT, "The audio track {} failed to open, falling back to the main input", tracks.get(origin).uri(), e);
                }
            }
            if (audio == null) audio = this.pick(this.main, origin == AudioChoice.MAIN ? wanted : -1, choice.language(), null);

            // EVERY AUDIO STREAM OF THE OPENED INPUTS, A SEPARATE TRACK FILLING WHAT ITS STREAMS LEAVE UNSAID
            final List<AudioStream> streams = new ArrayList<>(this.streams(this.main, AudioChoice.MAIN, null));
            if (this.sound == this.track) streams.addAll(this.streams(this.track, origin, tracks.get(origin)));
            this.audioStreams = List.copyOf(streams);
        }

        // DECODERS: WHAT FAILS TO OPEN DOES NOT PLAY, AND THE REST GOES ON
        final boolean hadVideo = video != null;
        Throwable failure = null;
        if (video != null) try {
            this.videoDecoder = this.decoder(this.main, video);
        } catch (final IOException | RuntimeException e) {
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_VIDEO_DECODER) + "Failed to open the decoder of {}", video, e);
            failure = e;
            video = null;
        }
        if (audio != null) try {
            this.audioDecoder = this.decoder(this.sound, audio);
            // THE PLAYER FORMATS ITS ENGINE FOR THIS SOURCE AND SAYS WHAT IT TAKES
            final int rate = Math.max(4_000, Math.min(384_000, audio.sampleRate()));
            final Pcm target = this.host.audio(sampleType(audio), Math.min(audio.channels(), 8), rate);
            if (target == null) audio = null;
            else this.resampler = Resampler.samples(target.type(), rate, target.channels());
        } catch (final IOException | RuntimeException e) {
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_AUDIO_DECODER) + "Failed to open the decoder of {}", audio, e);
            if (failure == null) failure = e;
            audio = null;
        }
        if (hadVideo && video == null && audio == null)
            throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_NOTHING) + "Failed to open the media, neither its picture nor its sound can play", failure);

        this.videoTrack = video;
        this.audioTrack = audio;
        if (audio != null) for (final AudioStream stream: this.audioStreams)
            if (stream.track() == (this.sound == this.track ? origin : AudioChoice.MAIN) && stream.stream() == stream(audio)) this.audioStream = stream;

        // ONLY WHAT DECODES IS READ: THE DEMUXER SKIPS THE REST, AND AN HLS MASTER STOPS FETCHING EVERY OTHER RENDITION
        this.select(this.main);
        if (this.sound == this.track) this.select(this.track);
        else if (this.track.demuxer != null) {
            this.track.demuxer.close();
            this.track.demuxer = null;
        }
    }

    private void select(final Input input) {
        final List<MediaInfo.Track> wanted = new ArrayList<>();
        // A SOURCE THAT STARTED OVER HAS NEW TRACKS IN THE SAME PLACES
        final List<MediaInfo.Track> tracks = input.demuxer.info().tracks();
        if (input == this.main && this.videoTrack != null) wanted.add(tracks.get(this.videoTrack.index()));
        if (input == this.sound && this.audioTrack != null) wanted.add(tracks.get(this.audioTrack.index()));
        input.demuxer.select(wanted.toArray(MediaInfo.Track[]::new));
    }

    // WHAT OPENS AN ADDRESS: THE FORMAT A MOD REGISTERED, WHOLE IN MEMORY, OR FFMPEG, FROM THE CACHED COPY WHEN THERE IS ONE
    private Demuxer demuxer(final URI uri, final Input input) throws IOException {
        if (uri == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_NO_URI) + "Failed to open the audio track due to missing address");
        Path cached = null;
        try {
            cached = this.host.cached(uri);
        } catch (final IOException e) {
            if (this.aborted) throw e;
            LOGGER.debug(IT, "Cache bypass for {}", uri, e);
        }
        if (Registry.registered()) {
            input.whole = this.registered(uri, cached);
            if (input.whole != null) return CodecsAPI.demuxer(input.whole);
        }
        if (this.aborted) throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_ABORTED) + "Failed to open the media, it was aborted");
        this.reached = true;
        input.source = cached != null ? FFSource.open(cached, null, input.abort) : FFSource.open(uri, this.headers, input.abort);
        return new FFDemuxer(input.source);
    }

    // THE BYTES OF A SOURCE WHOSE SIGNATURE A MOD REGISTERED, OR null FOR ANY OTHER, WHICH COSTS ONE SHORT REQUEST AND ONLY WHILE A MOD REGISTERED ONE
    private ByteBuffer registered(final URI uri, final Path cached) throws IOException {
        final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        final Path file = cached != null ? cached : scheme.equals("file") ? Path.of(uri) : null;
        if (file == null && !scheme.equals("http") && !scheme.equals("https")) return null;
        final String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return null;
        final ByteBuffer head;
        try {
            if (file != null) {
                try (final InputStream in = Files.newInputStream(file)) { head = ByteBuffer.wrap(in.readNBytes(HEAD_BYTES)); }
            } else {
                try (final NetRequest request = new NetRequest(uri).headers(this.headers).send(); final InputStream in = request.inputStream()) { head = ByteBuffer.wrap(in.readNBytes(HEAD_BYTES)); }
            }
        } catch (final IOException e) {
            if (this.aborted) throw e;
            LOGGER.debug(IT, "No signature read from {}, it goes to FFmpeg", uri, e);
            return null;
        }
        if (Registry.format(head, 0) == null) return null;
        final long limit = DataTool.megabytes(Math.max(1L, WaterMediaConfig.codecs.maxImageSourceSize));
        return ByteBuffer.wrap(NetworkCache.read(file != null ? file.toUri() : uri, this.headers, "*/*", limit, false).bytes());
    }

    // STARTS A SOURCE THAT CANNOT SEEK OVER FROM ITS FIRST PACKET. ONLY A REGISTERED ONE REFUSES, AND IT IS WHOLE IN MEMORY
    private void restart(final Input input) throws IOException {
        if (input.whole == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_NO_SEEK) + "Failed to seek, the source only goes forward");
        input.demuxer.close();
        input.demuxer = CodecsAPI.demuxer(input.whole);
        this.select(input);
    }

    // FFMPEG'S DECODER ON THE DEVICE OF THE ENGINE OR ANY OTHER, WITH THE PICTURES WHERE THEY DECODED, OR THE ONE OF WHAT IT LACKS: A GIF OR WEBP COVER
    // AND THE CODECS MODS REGISTER
    private Decoder decoder(final Input input, final MediaInfo.Track track) throws IOException {
        if (input.demuxer instanceof final FFDemuxer ffmpeg) try {
            return ffmpeg.decoder(track, new FFDecoder.Target(true, true, 0, this.host::vulkan));
        } catch (final UnsupportedFormatException e) {
            LOGGER.debug(IT, "FFmpeg has no decoder for {}", track, e);
        }
        return input.demuxer.decoder(track);
    }

    // THE AUDIO TRACK OF AN INPUT TO DECODE, null WITHOUT ONE: THE STREAM wanted WHEN IT IS OF language (ANY WITHOUT ONE), ELSE THE
    // BEST BY language (THE SAME TAG, THEN THE SAME LANGUAGE), THEN THE DEFAULT ONE OF THE SOURCE, THEN THE ORDER. A STREAM WITHOUT
    // A LANGUAGE TAKES THE ONE OF THE SEPARATE TRACK IT CAME WITH
    private MediaInfo.Track pick(final Input input, final int wanted, final String language, final Track separate) throws IOException {
        MediaInfo.Track best = null;
        int bestScore = -1;
        for (final MediaInfo.Track track: sounds(input.demuxer)) {
            final int match = match(language, track.language() != null ? track.language() : separate == null ? null : separate.lang());
            if (stream(track) == wanted && (language == null || match > 0)) return track;
            // A LANGUAGE MATCH OUTRANKS THE DEFAULT FLAG, WHICH ONLY BREAKS TIES
            final AVStream stream = input.stream(track);
            final int score = match * 2 + (stream != null && (stream.disposition() & avformat.AV_DISPOSITION_DEFAULT) != 0 ? 1 : 0);
            if (score <= bestScore) continue;
            best = track;
            bestScore = score;
        }
        return best;
    }

    // THE AUDIO STREAMS OF AN INPUT AS THE HOST LISTS THEM, NAMED BY THEIR TITLE. THE HLS DEMUXER KEEPS THE NAME OF A RENDITION AS ITS comment
    private List<AudioStream> streams(final Input input, final int origin, final Track separate) throws IOException {
        final List<AudioStream> streams = new ArrayList<>();
        for (final MediaInfo.Track track: sounds(input.demuxer)) {
            final AVStream stream = input.stream(track);
            String name = stream == null ? null : tag(stream, "title");
            if (name == null && stream != null) name = tag(stream, "comment");
            streams.add(new AudioStream(origin, stream(track), name != null ? name : separate == null ? null : separate.name(),
                    track.language() != null ? track.language() : separate == null ? null : separate.lang()));
        }
        return streams;
    }

    private Thread thread(final String role, final Runnable task) {
        final Thread thread = THREADS.newThread(task);
        thread.setName(this.group + "-" + role);
        return thread;
    }

    // UTILITY
    private static boolean enough(final PacketQueue queue, final long bytes) { return queue.holds(bytes, READ_AHEAD_PACKETS, READ_AHEAD_MS); }

    // THE AUDIO TRACKS IN THE ORDER OF THEIR SOURCE, WHICH LISTS ITS MAIN ONE FIRST
    private static List<MediaInfo.Track> sounds(final Demuxer demuxer) {
        return demuxer.info().tracks().stream().filter(track -> track.kind() == MediaType.AUDIO).sorted(Comparator.comparingInt(Pipeline::stream)).toList();
    }

    // THE NUMBER FFMPEG GIVES THE STREAM OF A TRACK, OR ITS PLACE IN ANY OTHER SOURCE
    private static int stream(final MediaInfo.Track track) { return track instanceof final FFTrack ffmpeg ? ffmpeg.stream() : track.index(); }

    // THE TYPE THE SAMPLES OF A TRACK DECODE TO, WHICH ONLY FFMPEG'S SAY BEFORE THEY DO
    private static SampleType sampleType(final MediaInfo.Track track) {
        final SampleType type = track instanceof final FFTrack ffmpeg ? FFTool.sampleType(ffmpeg.parameters().format()) : null;
        return type != null ? type : SampleType.S16;
    }

    // THE ENGINES TAKE DIRECT MEMORY, WHICH A REGISTERED DECODER MAY NOT DELIVER
    private static Samples direct(final Samples samples) {
        if (samples.pcm().isDirect()) return samples;
        final ByteBuffer pcm = ByteBuffer.allocateDirect(samples.pcm().remaining()).order(samples.pcm().order()).put(samples.pcm().duplicate()).flip();
        return new Samples(pcm, samples.type(), samples.channels(), samples.sampleRate(), samples.timeMs());
    }

    // THE NON-BLANK VALUE OF A TAG, OR null
    private static String tag(final AVStream stream, final String key) {
        final AVDictionaryEntry entry = avutil.av_dict_get(stream.metadata(), key, null, 0);
        final String value = entry == null || FFTool.isNull(entry.value()) ? null : entry.value().getString(StandardCharsets.UTF_8).strip();
        return value == null || value.isEmpty() || value.equalsIgnoreCase("und") ? null : value;
    }

    // HOW WELL tag MATCHES preference: 2 THE SAME TAG, 1 THE SAME LANGUAGE, 0 NEITHER OR ONE IS MISSING. BCP 47 TAGS ("es-419")
    // AND THE ISO 639-2 CODES CONTAINERS CARRY ("spa", "fre") MEET AS ISO 639-2/T; AN HLS "en,fr" PAIR COUNTS BY ITS FIRST
    static int match(final String preference, final String tag) {
        final String wanted = iso(preference);
        final String found = iso(tag);
        if (wanted == null || found == null) return 0;
        if (wanted.equals(found)) return 2;
        return wanted.split("-", 2)[0].equals(found.split("-", 2)[0]) ? 1 : 0;
    }

    // tag LOWERCASED WITH ITS PRIMARY LANGUAGE AS ISO 639-2/T ("es-MX" → "spa-mx", "fre" → "fra"), OR NULL WHEN IT NAMES NONE
    private static String iso(final String tag) {
        if (tag == null) return null;
        final String first = tag.split(",", 2)[0].strip().replace('_', '-').toLowerCase(Locale.ROOT);
        final int dash = first.indexOf('-');
        final String primary = dash < 0 ? first : first.substring(0, dash);
        if (primary.length() < 2 || primary.length() > 3 || primary.equals("und")) return null;
        String code = BIBLIOGRAPHIC.getOrDefault(primary, primary);
        if (primary.length() == 2) {
            try { code = Locale.forLanguageTag(primary).getISO3Language(); }
            catch (final MissingResourceException unknown) { code = primary; }
        }
        return dash < 0 ? code : code + first.substring(dash);
    }

    // NESTED TYPES
    // THE PLAYER BEHIND IT. EVERY CALL COMES FROM THE MAIN READER, EXCEPT failed, WHICH ANY READER MAKES
    interface Host {
        // THE CACHED COPY OF AN ADDRESS, OR null TO READ IT FROM ITS ORIGIN; IT MAY BLOCK
        Path cached(final URI uri) throws IOException;
        // THE VULKAN DEVICE OF THE ENGINE FOR AN FFMPEG CODEC, WHOSE REFERENCE THE DECODER THEN OWNS, OR null
        FFDecoder.Device vulkan(final int codecId);
        // FORMATS THE AUDIO ENGINE FOR A SOURCE AND RETURNS THE PCM IT TAKES, OR null TO PLAY NO SOUND
        Pcm audio(final SampleType type, final int channels, final int rate);
        // THE INPUT IS OPEN AND NOTHING OF IT WAS READ YET
        void opened(final Pipeline pipeline);
        // WHY THE INPUT COULD NOT OPEN OR KEEP PLAYING; NEVER FOR AN ABORT
        void failed(final Throwable cause);
    }

    // AN INPUT, THE THREAD THAT READS IT AND WHAT CUTS ITS I/O SHORT
    private static final class Input {
        private final String name;
        private final FFAbort abort = CodecsAPI.ffmpegLoaded() ? new FFAbort() : null; // ONLY FFMPEG BLOCKS
        private Demuxer demuxer;
        private FFSource source;  // null FOR A REGISTERED FORMAT
        private ByteBuffer whole; // THE BYTES OF A REGISTERED FORMAT
        private volatile Thread thread;
        private volatile boolean live; // PAST ITS OPEN: FROM THERE ON A SEEK MAY CUT ITS I/O SHORT

        private Input(final String name) { this.name = name; }

        // THE NATIVE STREAM OF A TRACK, READ ONLY WHILE THE INPUT OPENS, OR null
        private AVStream stream(final MediaInfo.Track track) throws IOException {
            return this.source != null && track instanceof final FFTrack ffmpeg ? this.source.context().streams(ffmpeg.stream()) : null;
        }
    }

    // INTERLEAVED PCM AN AUDIO ENGINE TAKES
    record Pcm(SampleType type, int channels) {}

    // THE AUDIO A PLAYER WANTS FROM A RUN: THE SEPARATE TRACKS OF THE SOURCE, THE ORIGIN TO PLAY (MAIN, THE INDEX OF A TRACK OR AUTO), THE STREAM INSIDE
    // IT (-1 FOR THE BEST ONE) AND THE LANGUAGE THE PICK MATCHES
    record AudioChoice(List<Track> tracks, int track, int stream, String language) {
        static final int MAIN = -1; // THE MAIN INPUT'S OWN AUDIO
        static final int AUTO = -2; // THE SEPARATE TRACK OF THE LANGUAGE, ELSE THE FIRST ONE, ELSE THE MAIN INPUT
    }

    // AN AUDIO STREAM OF AN OPEN INPUT: ITS ORIGIN (MAIN OR THE INDEX OF A TRACK), ITS PLACE THERE, ITS NAME AND ITS LANGUAGE, OR null
    record AudioStream(int track, int stream, String name, String lang) {}
}
