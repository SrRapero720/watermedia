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
import org.watermedia.api.codecs.ffmpeg.FFPacket;
import org.watermedia.api.codecs.ffmpeg.FFSource;
import org.watermedia.api.codecs.ffmpeg.FFTrack;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.concurrent.ThreadFactory;
import java.util.stream.LongStream;

import static org.watermedia.WaterMedia.LOGGER;

// WHAT ONE RUN OF FFMediaPlayer READS AND DECODES, ON THREADS OF ITS OWN: A READER PER INPUT (THE MAIN ONE AND A SEPARATE AUDIO TRACK) AND A DECODER
// PER TRACK, WITH QUEUES BETWEEN THEM. THE PLAYER CONSUMES THE FRAMES FROM ONE THREAD AND CLOSES IT. NOTHING HERE KNOWS THE CLOCK: THE PLAYER SAYS WHERE
// TO SEEK, WHAT IS TOO OLD TO MATTER (THE FLOOR) AND WHEN TO REST
// BACKWARDS THE FRAMES COME OUT WITH THEIR TIME NEGATED, SO THEY GROW THE WAY THEY PLAY: ONE THAT LASTS FROM a TO b IN THE MEDIA PLAYS FROM 1 - b TO
// 1 - a. A CODEC ONLY GOES FORWARD, SO A READER TAKES THE SPAN OF PACKETS BEFORE THE LAST ONE, FROM A KEYFRAME, AND ITS DECODER THREAD GIVES ITS FRAMES
// FROM THE LAST TO THE FIRST WHILE THE PLAYER SHOWS THE ONES AFTER THEM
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

    // BACKWARDS: WHERE A RUN THAT STARTS FROM THE END IS SENT, THE LEAST MEDIA A SPAN TAKES (WHOLE SECONDS, WHERE RAW SOUND LANDS ON AN EXACT SAMPLE), HOW FAR
    // BEHIND ITS SIBLING A TRACK IS STILL WAITED FOR AND THE MOST PACKETS OF ONE. THE PICTURES DECODED AND QUEUED TAKE THESE BYTES EACH, AND A DECODER THAT
    // CANNOT KEEP UP GIVES ONE OF EVERY FEW. SOUND DECODES IN PARTS, FROM A LITTLE BEFORE EACH SO THE CODEC SETTLES AND THEY JOIN WITHOUT A CLICK
    static final long END = Long.MAX_VALUE;
    private static final long SPAN_MS = 2_000L;
    private static final long SPAN_LAG_MS = 3_000L;
    private static final long SPAN_BYTES = 64L * 1_024 * 1_024;
    private static final long KEPT_BYTES = 128L * 1_024 * 1_024;
    private static final int MAX_STEP = 8;
    private static final int MAX_PATIENCE = 32;
    private static final long SOUND_PART_MS = 2_000L;
    private static final long SOUND_MARGIN_MS = 250L;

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
    private volatile int opened;      // THE GENERATION THAT PLAYS FROM WHERE THE INPUTS OPENED, WHICH NO READER SEEKS FOR
    private volatile boolean backward; // THIS GENERATION PLAYS BACKWARDS, SO ITS FLOOR IS A NEGATED TIME
    private volatile boolean held;
    private volatile boolean resting; // NOBODY SHOWS WHAT COMES BACKWARDS BEHIND THE FIRST PICTURE (SEE rest)
    // A CLOCK TOO FAST TO FOLLOW: WHERE IT IS WHILE THE PICTURE LEAPS BETWEEN KEYFRAMES AND WHILE THE SOUND IS SKIPPED WITHOUT DECODING IT, ELSE NONE
    private volatile long rushMs = NONE;
    private volatile long mutedMs = NONE;
    private volatile boolean leapt; // THE PICTURE SKIPPED PARTS OF THIS GENERATION, SO ONLY A SEEK SHOWS EVERY FRAME AGAIN
    // THE GENERATION WHOSE END OF INPUT EACH DECODER DRAINED, AND THE PICTURES DECODED SO FAR
    private volatile int videoDone = -1;
    private volatile int audioDone = -1;
    private volatile long videoDecoded;

    // BACKWARDS: WHAT KEEPS THE PICTURES, HOW FAR THEY WERE READ AND THE STATE OF THE DECODERS, WHICH ONLY ITS OWN THREAD USES
    private final FramePool pool = new FramePool();
    private volatile long videoReadMs, audioReadMs; // WHERE WHAT WAS READ OF EACH TRACK STARTS, WHATEVER IT HAD
    private int keptBytes;               // OF ONE PICTURE
    private int step = 1;                // ONE OF HOW MANY PICTURES IS KEPT
    private int punctual;                // PARTS IN A ROW THAT CAME ON TIME, -1 AFTER A LATE ONE
    private int patience = 1;            // HOW MANY OF THEM BRING TWICE THE PICTURES BACK
    private boolean hurried;             // PARTS COME LATE UNLESS THEY START AHEAD OF THE CLOCK
    private double packetMs;             // HOW FAR THE CLOCK GOES WHILE A PACKET DECODES
    private long shownMs = NONE;         // WHERE THE PICTURE GIVEN LAST STARTS
    private long cutMs = NONE;           // WHERE THE SOUND GIVEN LAST STARTS, AND ITS EXACT SAMPLE
    private long cutSample;

    // STATE
    private volatile boolean aborted;
    private boolean closed;
    private boolean reached; // FFMPEG WAS ASKED TO OPEN THE SOURCE

    // ANOMALY LATCHES: EACH REPEATABLE ANOMALY IS LOGGED ONCE PER RUN
    private boolean videoWarned;
    private boolean audioWarned;
    private boolean spanWarned;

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
    // WHERE EACH INPUT LANDS. ONE THAT PLAYS BACKWARDS FROM THERE IS ALWAYS PRECISE. FROM ANY THREAD, AND BEFORE start() FOR THE POSITION THE RUN OPENS AT
    int seek(final long targetMs, final boolean precise, final boolean backward) {
        synchronized (this.control) {
            this.seekMs = targetMs;
            this.backward = backward;
            this.videoReadMs = this.audioReadMs = END; // NOTHING OF THIS GENERATION WAS READ
            this.floorMs = backward ? targetMs == END ? NONE : -targetMs : precise ? targetMs : NONE;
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

    // KEEPS AS FEW PICTURES AS IT CAN BACKWARDS, FOR A PLAYER THAT ONLY WANTS THE FIRST ONE. CALL IT BEFORE THE SEEK
    void rest(final boolean resting) { this.resting = resting; }

    // TURNS A RUN THAT WAS TO PLAY BACKWARDS FORWARD, FROM Host.opened, WHEN THE SOURCE CANNOT
    void forward() {
        synchronized (this.control) {
            this.backward = false;
            if (this.seekMs == END) {
                // THE SOURCE JUST OPENED AT ITS START, OR AT ITS EDGE WHEN IT IS LIVE, WHERE A SEEK WOULD OPEN IT AGAIN OR FAIL
                this.seekMs = 0L;
                this.opened = this.generation;
            }
            this.floorMs = this.seekMs > 0L ? this.seekMs : NONE;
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
        this.pool.close();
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
    boolean backward() { return this.backward; }

    // EVERY AUDIO STREAM OF THE INPUTS IT OPENED, THE MAIN ONE'S FIRST, AND THE ONE THAT DECODES, OR null
    List<AudioStream> audioStreams() { return this.audioStreams; }
    AudioStream audioStream() { return this.audioStream; }

    // THE MEDIA QUEUED AHEAD OF EACH DECODER, AT LEAST 1 WHILE ANYTHING WAITS
    long videoBuffered() { return Math.max(this.videoPackets.working() ? 1L : 0L, this.videoPackets.durationMs()); }
    long audioBuffered() { return Math.max(this.audioPackets.working() ? 1L : 0L, this.audioPackets.durationMs()); }

    // WHETHER A DECODER HAS ms OF MEDIA QUEUED, OR ALL IT CAN HAVE: UP TO THE END OF ITS INPUT OR UNTIL A BYTE LIMIT STOPS ITS READER.
    // BACKWARDS A SPAN IS ALWAYS ENOUGH
    boolean videoHolds(final long ms) { return this.backward || this.videoPackets.durationMs() >= ms || this.videoPackets.closed() || this.capped(this.main); }
    boolean audioHolds(final long ms) { return this.backward || this.audioPackets.durationMs() >= ms || this.audioPackets.closed() || this.capped(this.sound); }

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
        if (this.backward) return true; // THE READER AND THE DECODERS LEAP TO A FLOOR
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
        int served = this.opened;
        boolean eof = false;
        long packets = 0;
        try {
            while (true) {
                final boolean fed = eof || this.fed(input);
                final int generation;
                final long targetMs;
                final boolean backward;
                synchronized (this.control) {
                    if (this.aborted) break;
                    input.live = true; // FROM HERE ON A SEEK CUTS ITS I/O SHORT
                    generation = this.generation;
                    targetMs = this.seekMs;
                    backward = this.backward;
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
                    if (backward) {
                        // THE FIRST SPAN SEEKS BY ITSELF. WHAT STARTS AT THE TARGET STILL PLAYS
                        input.videoUntilMs = input.audioUntilMs = targetMs == END ? END : targetMs + 1L;
                        input.covered = false;
                        continue;
                    }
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

                if (backward) {
                    try {
                        eof = this.readBack(input, served);
                    } catch (final IOException e) {
                        if (this.aborted) break;
                        if (this.generation != served) continue;
                        if (first) {
                            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_PIPELINE_BACK_LOG) + "Failed to read backwards, stopping the pipeline");
                            this.host.failed(new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_BACK) + "Failed to read backwards, the input is lost", e));
                            return;
                        }
                        LOGGER.warn(IT, "The audio track failed to read backwards, the picture goes on without it", e);
                        this.audioPackets.finish(served);
                        eof = true;
                    }
                    if (eof) LOGGER.debug(IT, "The {} input reached its start backwards", input.name);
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

    // READS THE SPAN BEFORE THE ONE READ LAST, FROM A KEYFRAME UP TO WHERE EACH TRACK OF THAT ONE STARTS, INTO THE QUEUES. RETURNS WHETHER IT STARTS WHERE THE
    // MEDIA DOES, SO NOTHING IS LEFT. A TRACK THAT GOT NOTHING BEFORE ITS LAST SPAN WAITS FOR THE NEXT ONE, AND WHEN NONE DID IT GOES FURTHER BACK
    private boolean readBack(final Input input, final int generation) throws IOException {
        final boolean cover = input == this.main && this.videoTrack != null && this.videoTrack.cover();
        final boolean video = input == this.main && this.videoTrack != null && !cover;
        final boolean audio = input == this.sound && this.audioTrack != null;
        // WHAT THE CLOCK ALREADY PASSED IS NOT READ
        final long floor = this.floorMs;
        final long rush = this.rushMs;
        final long limitMs = Math.min(floor == NONE ? END : 1L - floor, rush == NONE ? END : rush + 1L);
        input.videoUntilMs = Math.min(input.videoUntilMs, limitMs);
        input.audioUntilMs = Math.min(input.audioUntilMs, limitMs);
        long untilMs = Math.min(video ? input.videoUntilMs : END, audio ? input.audioUntilMs : END);
        if (this.durationMs > 0L) untilMs = Math.min(untilMs, this.durationMs);

        for (long back = SPAN_MS; ; back *= 2L) {
            long from = untilMs == END ? 0L : Math.max(0L, untilMs - back) / 1_000L * 1_000L;
            if (!input.demuxer.seek(from)) {
                this.restart(input);
                from = 0L;
            }
            final List<Packet> pictures = new ArrayList<>();
            final List<Packet> sounds = new ArrayList<>();
            boolean given = false;
            try {
                long videoBytes = 0L, audioBytes = 0L;
                boolean videoPast = !video, audioPast = !audio;
                while (!videoPast || !audioPast || cover && !audio && !input.covered) {
                    final Packet packet;
                    try {
                        packet = input.demuxer.packet();
                    } catch (final IOException e) {
                        if (this.aborted || this.generation != generation) return false;
                        LOGGER.debug(IT, "The {} input broke while it was read backwards, which ends the span", input.name, e);
                        break;
                    }
                    if (packet == null) break;
                    if (this.aborted || this.generation != generation) {
                        packet.close();
                        return false;
                    }
                    if (packet.track().cover()) {
                        // THE ONLY PICTURE THERE IS, WHICH EVERY SEEK SENDS AGAIN
                        if (input.covered) packet.close();
                        else {
                            this.videoPackets.put(packet, generation);
                            this.videoPackets.finish(generation);
                            input.covered = true;
                        }
                        continue;
                    }
                    final boolean picture = packet.track().kind() != MediaType.AUDIO;
                    final long atMs = packet.decodeMs() != Frame.NO_TIME ? packet.decodeMs() : packet.timeMs();
                    // NOTHING BEHIND A PACKET SHOWS BEFORE IT DECODES
                    if (atMs != Frame.NO_TIME) {
                        if (picture) videoPast |= atMs >= input.videoUntilMs;
                        else audioPast |= atMs - SOUND_MARGIN_MS >= input.audioUntilMs; // ITS BLOCKS MAY START ELSEWHERE THAN THE ONES THEY MEET
                        videoPast |= atMs - SPAN_LAG_MS >= input.videoUntilMs;
                        audioPast |= atMs - SPAN_LAG_MS >= input.audioUntilMs;
                    }
                    if (picture ? videoPast || pictures.isEmpty() && !packet.key() : audioPast) {
                        packet.close();
                        continue;
                    }
                    (picture ? pictures : sounds).add(packet);
                    final int bytes = packet.data().remaining() + PacketQueue.ENTRY_BYTES;
                    if (picture) videoBytes += bytes;
                    else audioBytes += bytes;
                    if (videoBytes < SPAN_BYTES && audioBytes < SPAN_BYTES) continue;
                    // A GROUP THIS LARGE SHOWS ONLY ITS FIRST PICTURES
                    if (!this.spanWarned) LOGGER.warn(IT, "A group of pictures passes {} MB, only its start plays backwards", SPAN_BYTES >> 20);
                    this.spanWarned = true;
                    break;
                }

                // WHERE EACH TRACK OF THE SPAN BEFORE THIS ONE ENDS. THE FIRST SOUND ONLY SETTLES THE CODEC
                final boolean start = from == 0L;
                final long videoFrom = pictures.isEmpty() ? END : time(pictures.get(0));
                final long audioFrom = sounds.isEmpty() ? END : time(sounds.get(0)) + SOUND_MARGIN_MS;
                final boolean moreVideo = !pictures.isEmpty() && (start || videoFrom < input.videoUntilMs);
                final boolean moreAudio = !sounds.isEmpty() && (start || audioFrom < input.audioUntilMs);
                final boolean silence = audio && sounds.isEmpty() && from < input.audioUntilMs;
                if (!start && !moreVideo && !moreAudio && !silence) continue;
                given = true;
                if (moreVideo) this.videoPackets.put(new PacketQueue.Span(pictures, start ? NONE : videoFrom, input.videoUntilMs, (int) Math.min(videoBytes, Integer.MAX_VALUE)), generation);
                else pictures.forEach(Packet::close);
                if (moreAudio) this.audioPackets.put(new PacketQueue.Span(sounds, start ? NONE : audioFrom, input.audioUntilMs, (int) Math.min(audioBytes, Integer.MAX_VALUE)), generation);
                else sounds.forEach(Packet::close);
                if (moreVideo) input.videoUntilMs = videoFrom;
                if (moreAudio) input.audioUntilMs = audioFrom;
                else if (silence) input.audioUntilMs = from;
                synchronized (this.control) {
                    if (video && generation == this.generation) this.videoReadMs = input.videoUntilMs;
                    if (audio && generation == this.generation) this.audioReadMs = input.audioUntilMs;
                }
                if (!start) return false;
                if (video || cover && !input.covered) this.videoPackets.finish(generation);
                if (audio) this.audioPackets.finish(generation);
                return true;
            } finally {
                if (!given) {
                    pictures.forEach(Packet::close);
                    sounds.forEach(Packet::close);
                }
            }
        }
    }

    // WHETHER THE QUEUES AN INPUT FEEDS HAVE ENOUGH, AND ONE THAT FEEDS NONE HAS NOTHING TO READ FOR. OF TWO TRACKS OF ONE INPUT, A QUEUE AT
    // ITS BYTE LIMIT STOPS IT, AND SO DOES ONE WITH ENOUGH BESIDE ANOTHER THAT HAS ENOUGH TOO OR STAYS EMPTY (SEE sparse)
    private boolean fed(final Input input) {
        final boolean video = input == this.main && this.videoTrack != null;
        final boolean audio = input == this.sound && this.audioTrack != null;
        // BACKWARDS A SPAN WAITS BEHIND THE ONE THAT DECODES
        if (this.backward) return this.capped(input) || (video || audio) && (!video || this.videoTrack.cover() && input.covered || !this.videoPackets.empty()) && (!audio || !this.audioPackets.empty());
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
        // BACKWARDS A TRACK THAT ENDS BEFORE WHERE THE PLAYBACK IS HAS NOTHING UNTIL IT GETS THERE, WHICH ITS READER KNOWS ONCE IT READ PAST IT
        if (this.backward) {
            if (this.videoTrack == null || this.audioTrack == null) return false;
            final long floor = this.floorMs;
            final long atMs = (floor != NONE ? -floor : this.durationMs) - COVER_MARGIN_MS;
            // IN THIS ORDER: WHAT A READER PASSED IS QUEUED, AND WHAT A DECODER FINISHED IS A FRAME
            return video ? this.videoReadMs < atMs && !this.videoPackets.working() && this.videoFrames.empty()
                    : this.audioReadMs < atMs && !this.audioPackets.working() && this.audioFrames.empty();
        }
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
                if (entry.span() != null) entry.span().close();
                continue;
            }
            if (entry.span() != null) {
                try {
                    if (!this.showBack(entry.span(), generation, generation != decoding)) return;
                } finally {
                    entry.span().close();
                }
                decoding = generation;
                continue;
            }
            final boolean backward = this.backward; // ONLY A COVER COMES ALONE THEN
            if (backward && packet == null) {
                this.videoDone = generation;
                continue;
            }
            // A DECODER THE CLOCK LEFT BEHIND ONLY DECODES THE KEYFRAMES CLOSEST TO IT, EACH ONE ALONE
            final long rush = this.rushMs;
            final boolean leap = !backward && rush != NONE && packet != null && packet.timeMs() != Frame.NO_TIME && packet.timeMs() < rush - RUSH_LATE_MS;
            if (packet != null && packet.key()) keyless = false;
            if (leap && this.videoPackets.skip(rush) || packet != null && !packet.key() && (leap || keyless && generation == decoding)) {
                packet.close();
                continue;
            }
            try {
                // A NEW POSITION, OR A KEYFRAME ALONE: NOTHING THE CODEC STILL HOLDS GOES WITH IT. THE FLUSH ALSO REOPENS A CODEC THAT DRAINED
                if (generation != decoding || leap) {
                    if (decoding >= 0) decoder.flush();
                    if (!backward) this.pool.trim();
                    if (generation != decoding) nextMs = Math.max(0L, this.floorMs);
                    decoding = generation;
                }
                if (ffmpeg != null) ffmpeg.floor(leap || backward ? NONE : this.floorMs);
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
                    final long timeMs = backward ? Math.max(this.floorMs, -this.durationMs) : frame.timeMs() != Frame.NO_TIME ? frame.timeMs() : nextMs;
                    nextMs = timeMs + lengthMs;
                    if (!leap && nextMs <= this.floorMs) {
                        FrameQueue.close(frame);
                        continue;
                    }
                    if (!this.videoFrames.put(frame, timeMs, lengthMs, generation)) return;
                    produced++;
                    if (ffmpeg != null) ffmpeg.floor(leap || backward ? NONE : this.floorMs);
                }
            } catch (final IOException | RuntimeException e) {
                if (this.aborted) break;
                if (!this.videoWarned) LOGGER.warn(IT, "The video decoder failed on a packet, which is skipped", e);
                this.videoWarned = true;
            } finally {
                if (ffmpeg != null) this.videoDecoded = ffmpeg.decoded();
            }
            // WHATEVER BECAME OF THE KEYFRAME, A CODEC THAT DRAINED TAKES NOTHING ELSE UNTIL A FLUSH
            if (leap) {
                decoder.flush();
                keyless = true;
                if (generation == this.generation) this.leapt = true;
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
            if (entry.span() != null) {
                try {
                    if (!drop && !this.soundBack(entry.span(), generation, generation != decoding)) return;
                } finally {
                    entry.span().close();
                }
                if (!drop) decoding = generation;
                continue;
            }
            if (!drop && packet == null && this.backward) {
                this.audioDone = generation;
                continue;
            }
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
                        if (block.timeMs() == Frame.NO_TIME) block = new Samples(block.pcm(), block.type(), block.sampleRate(), block.channels(), timeMs);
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

    // GIVES THE PICTURES OF A SPAN FROM THE LAST TO THE FIRST, OR RETURNS false ONCE THE QUEUE IS ABORTED. IT DECODES THEM IN PARTS THAT FIT IN MEMORY, THE LAST ONE
    // FIRST, EACH FROM THE KEYFRAME BEFORE IT: A LONG GROUP DECODES ITS FIRST PICTURES SEVERAL TIMES. ONE THAT COMES LATE KEEPS FEWER PICTURES OF THE NEXT ONES
    private boolean showBack(final PacketQueue.Span span, final int generation, final boolean fresh) {
        final Decoder decoder = this.videoDecoder;
        final FFDecoder ffmpeg = decoder instanceof final FFDecoder own ? own : null;
        final List<Packet> packets = span.packets();
        final long[] times = times(packets);
        final Deque<FrameQueue.Slot<IFrame>> held = new ArrayDeque<>();
        if (this.keptBytes == 0) {
            final PixelFormat format = this.videoTrack.format() == null ? PixelFormat.BGRA : this.videoTrack.format();
            this.keptBytes = (int) Math.max(1L, Math.min(KEPT_BYTES, format.frameBytes(Math.max(1, this.videoTrack.width()), Math.max(1, this.videoTrack.height()), Math.max(8, this.videoTrack.bits()))));
        }
        if (fresh) {
            this.shownMs = NONE;
            this.step = 1;
            this.hurried = false;
            this.packetMs = 0.0;
            this.punctual = 0;
            this.patience = 1;
        }
        long untilMs = span.untilMs();
        while (generation == this.generation && !this.aborted) {
            // WHAT THE CLOCK ALREADY PASSED IS NOT DECODED, AND BEHIND ONE TOO FAST TO FOLLOW ONLY THE KEYFRAME CLOSEST TO IT IS
            final long floor = this.floorMs;
            final long rush = this.rushMs;
            if (floor != NONE) untilMs = Math.min(untilMs, 1L - floor);
            // AFTER A LATE PART THE NEXT ONE ENDS WHERE ITS OWN DECODE STILL GETS BEFORE THE CLOCK, UNTIL ONE NEEDS NO SUCH HELP
            if (this.hurried && floor != NONE && rush == NONE) {
                final long aimMs = aim(times, packets, untilMs, 1L - floor, this.packetMs);
                this.hurried = aimMs < untilMs;
                untilMs = aimMs;
            }
            if (rush != NONE) untilMs = Math.min(untilMs, rush + 1L);
            int key = -1, last = -1;
            for (int i = 0; i < times.length; i++) {
                if (times[i] >= untilMs) continue;
                last = i;
                if (packets.get(i).key()) key = i;
            }
            if (key < 0 || untilMs <= span.fromMs()) break;
            // THE CLOCK CROSSES THE GROUP BEFORE IT DECODES
            final boolean leap = rush != NONE && this.packetMs * (last - key + 2) > untilMs - times[key];

            // THE PART: AS MANY OF ITS LAST PICTURES AS FIT
            final long fromMs = key == 0 ? span.fromMs() : times[key];
            final long endMs = untilMs;
            final long[] shown = LongStream.of(times).filter(time -> time >= fromMs && time < endMs).sorted().distinct().toArray();
            int room = (int) Math.max(2L, this.resting ? 0L : KEPT_BYTES / this.keptBytes);
            final int first = Math.max(0, shown.length - room * this.step);
            final long sinceMs = leap ? times[key] : first == 0 ? fromMs : shown[first];
            if (leap) {
                last = key;
                this.leapt = true;
            }
            // A DECODER THAT TIMES NOTHING GIVES ITS PICTURES IN THE ORDER THEY SHOW
            final long[] order = LongStream.of(Arrays.copyOfRange(times, key, last + 1)).sorted().toArray();
            int given = 0;
            boolean trimmed = false; // SOME OF THE PART DID NOT FIT, SO THE NEXT ONE TAKES THEM
            boolean gone = false;    // THE CLOCK PASSED ALL OF IT WHILE IT DECODED, SO ITS REST IS NOT WORTH IT
            long atMs = floor;
            long stepMs = END;       // THE LEAST THE CLOCK WENT WHILE ONE OF ITS PACKETS DECODED
            decoder.flush();
            if (ffmpeg != null) ffmpeg.floor(sinceMs);
            for (int i = key; i <= last + 1 && !gone && generation == this.generation && !this.aborted; i++) try {
                decoder.packet(i > last ? null : packets.get(i) instanceof final FFPacket own ? own.retain() : again(packets.get(i)));
                for (IFrame frame; (frame = decoder.frame()) != null;) {
                    if (ffmpeg == null) this.videoDecoded++;
                    final long timeMs = frame.timeMs() != Frame.NO_TIME ? frame.timeMs() : order[Math.min(given, order.length - 1)];
                    given++;
                    final int index = Arrays.binarySearch(shown, timeMs);
                    if (timeMs < sinceMs || timeMs >= untilMs || !leap && index >= 0 && (shown.length - 1 - index) % this.step != 0) {
                        FrameQueue.close(frame);
                        continue;
                    }
                    final long lengthMs = frame.durationMs() > 0L ? frame.durationMs() : FRAME_MS;
                    final FramePool.Kept kept;
                    try {
                        kept = this.host.keep(frame, this.pool);
                    } finally {
                        FrameQueue.close(frame);
                    }
                    if (kept == null) continue;
                    this.keptBytes = kept.download().pixels().remaining();
                    held.addLast(new FrameQueue.Slot<>(kept, timeMs, lengthMs, generation));
                    // THE ENGINE MAY TAKE THEM IN A LAYOUT LARGER THAN THE ONE OF THE TRACK
                    room = (int) Math.max(2L, Math.min(room, KEPT_BYTES / this.keptBytes));
                    while (held.size() > room) {
                        FrameQueue.close(held.pollFirst().frame());
                        trimmed = true;
                    }
                }
                final long nowMs = this.floorMs;
                stepMs = Math.min(stepMs, nowMs - atMs);
                atMs = nowMs;
                gone = rush == NONE && floor != NONE && i > key && 1L - nowMs <= sinceMs;
            } catch (final IOException | RuntimeException e) {
                if (this.aborted) break;
                if (!this.videoWarned) LOGGER.warn(IT, "The video decoder failed on a packet, which is skipped", e);
                this.videoWarned = true;
            }
            if (ffmpeg != null) this.videoDecoded = ffmpeg.decoded();
            final long nextMs = trimmed && !held.isEmpty() ? held.peekFirst().ptsMs() : sinceMs;

            // A PART THE CLOCK REACHED BEFORE IT CAME WAS TOO SLOW: THE NEXT ONE STARTS WHERE THE CLOCK WILL BE BY THEN (SEE aim), AND WITH ANOTHER LATE ONE BEHIND IT ONLY EVERY SECOND
            // PICTURE STAYS. AFTER A FEW ON TIME THEY ALL COME BACK, LATER EACH TIME THAT PROVES TOO MANY
            final long clock = this.floorMs;
            final boolean late = gone || this.videoFrames.empty() && !held.isEmpty() && 1L - held.peekLast().ptsMs() <= clock;
            if (floor != NONE && clock > floor) {
                // A CLOCK THAT JUMPED SAYS NOTHING OF THE DECODER, AND ONLY ONE OF THE PACKETS OF A PART LEFT HALFWAY SAW IT JUMP
                final double packetMs = gone ? stepMs : (clock - floor) / (double) (last - key + 2);
                this.packetMs = this.packetMs == 0.0 ? packetMs : (this.packetMs + packetMs) / 2.0;
            }
            this.hurried |= late;
            while (late && !held.isEmpty() && 1L - held.peekLast().ptsMs() <= clock) FrameQueue.close(held.pollLast().frame());
            if (late) {
                if (this.punctual < 0 && this.step < MAX_STEP) {
                    this.step *= 2;
                    this.patience = Math.min(MAX_PATIENCE, this.patience * 2);
                }
                this.punctual = -1;
            } else if (++this.punctual >= this.patience && this.step > 1) {
                this.step /= 2;
                this.punctual = 0;
            }

            // EACH ONE LASTS UNTIL THE ONE GIVEN BEFORE IT STARTS, WHATEVER WAS SKIPPED BETWEEN THEM
            for (FrameQueue.Slot<IFrame> slot; (slot = held.pollLast()) != null;) {
                final long lengthMs = this.shownMs > slot.ptsMs() ? this.shownMs - slot.ptsMs() : slot.durationMs();
                this.shownMs = slot.ptsMs();
                if (this.videoFrames.put(slot.frame(), 1L - slot.ptsMs() - lengthMs, lengthMs, generation, room)) continue;
                held.forEach(left -> FrameQueue.close(left.frame()));
                return false;
            }
            if (nextMs == NONE) break;
            untilMs = nextMs;
        }
        return true;
    }

    // GIVES THE SOUND OF A SPAN BACKWARDS, SAMPLE FRAME BY SAMPLE FRAME SO THE CHANNELS KEEP THEIR PLACE, OR RETURNS false ONCE THE QUEUE IS ABORTED. A PART ENDS AT THE
    // EXACT SAMPLE WHERE THE ONE GIVEN BEFORE IT STARTS, WHICH IS A BLOCK OF THE CODEC BOTH TIMES
    private boolean soundBack(final PacketQueue.Span span, final int generation, final boolean fresh) {
        final Decoder decoder = this.audioDecoder;
        final List<Packet> packets = span.packets();
        final long[] times = times(packets);
        if (fresh) this.cutMs = NONE;
        long untilMs = this.cutMs != NONE ? this.cutMs : span.untilMs();
        if (untilMs == END) {
            final Packet end = packets.get(packets.size() - 1);
            untilMs = times[times.length - 1] + Math.max(end.durationMs(), 1_000L); // WHAT THE LAST PACKET HOLDS
        }
        try {
            while (generation == this.generation && !this.aborted && untilMs > Math.max(span.fromMs(), times[0])) {
                // SOUND THE CLOCK PASSED, OR NOBODY CAN HEAR, IS NOT DECODED
                final long floor = this.floorMs;
                final long muted = this.mutedMs;
                final long limitMs = Math.min(floor == NONE ? END : 1L - floor, muted == NONE ? END : muted + 1L);
                if (limitMs < untilMs) {
                    untilMs = limitMs;
                    this.cutMs = NONE;
                }
                if (muted != NONE) {
                    // A CLOCK THAT STANDS AT THE START, AS ONE ABOUT TO REPEAT, PASSED IT ALL
                    if (muted <= Math.max(span.fromMs(), times[0])) break;
                    synchronized (this.control) {
                        if (!this.aborted && generation == this.generation && this.mutedMs != NONE) this.control.wait(PARK_MS / 5L);
                    }
                    continue;
                }
                final long sinceMs = untilMs - SOUND_PART_MS > span.fromMs() && untilMs - SOUND_PART_MS > times[0] ? untilMs - SOUND_PART_MS : span.fromMs();
                int first = 0;
                for (int i = 0; i < times.length; i++) if (sinceMs != NONE && times[i] <= sinceMs - SOUND_MARGIN_MS) first = i;

                decoder.flush();
                this.resampler.flush();
                final List<Samples> blocks = new ArrayList<>();
                for (int i = first; i < times.length && times[i] < untilMs && generation == this.generation && !this.aborted; i++) try {
                    decoder.packet(packets.get(i) instanceof final FFPacket own ? own.retain() : again(packets.get(i)));
                    for (Samples block; (block = decoder.samples()) != null;) blocks.add(direct(this.resampler.samples(block)));
                } catch (final IOException | RuntimeException e) {
                    if (this.aborted) break;
                    if (!this.audioWarned) LOGGER.warn(IT, "The audio decoder failed on a packet, which is skipped", e);
                    this.audioWarned = true;
                }
                if (generation != this.generation || this.aborted) break;
                try {
                    decoder.packet(null);
                    for (Samples block; (block = decoder.samples()) != null;) blocks.add(direct(this.resampler.samples(block)));
                    blocks.add(direct(this.resampler.samples(null)));
                } catch (final IOException | RuntimeException e) {
                    LOGGER.debug(IT, "The audio decoder kept its last sound", e);
                }
                blocks.removeIf(block -> block.count() == 0);

                // THE SAMPLE EACH BLOCK STARTS AT, COUNTED FROM THE EXACT TIME OF THE FIRST ONE, SO MILLISECONDS NEVER ROUND A JOIN
                final long[] starts = new long[blocks.size()];
                final long[] startMs = new long[starts.length];
                long next = 0L;
                int from = -1;
                for (int i = 0; i < starts.length; i++) {
                    final Samples block = blocks.get(i);
                    final long rate = block.sampleRate();
                    final long guess = block.timeMs() == Frame.NO_TIME ? next : Math.round(block.timeMs() * rate / 1_000.0);
                    if (i == 0 || Math.abs(guess - next) > rate / 200L) {
                        next = guess;
                        for (int p = first; p < times.length && times[p] <= block.timeMs(); p++)
                            if (times[p] == block.timeMs() && packets.get(p) instanceof final FFPacket own && own.pts() != avutil.AV_NOPTS_VALUE)
                                next = Math.round(own.pts() * (double) own.timeBase().num() * rate / own.timeBase().den());
                    }
                    starts[i] = next;
                    startMs[i] = block.timeMs() == Frame.NO_TIME ? next * 1_000L / rate : block.timeMs();
                    if (from < 0 && (sinceMs == NONE || startMs[i] >= sinceMs)) from = i;
                    next += block.count();
                }
                boolean given = false;
                for (int i = starts.length - 1; i >= from && from >= 0; i--) {
                    final Samples block = blocks.get(i);
                    final int rate = block.sampleRate();
                    // A TIME BASE COARSER THAN A SAMPLE PUTS THE SAME BLOCK UP TO A MILLISECOND AWAY EACH TIME
                    final long end = this.cutMs != NONE ? this.cutSample : Math.round(untilMs * (double) rate / 1_000.0);
                    if (starts[i] >= end || startMs[i] == this.cutMs) continue;
                    final long over = starts[i] + block.count() - end;
                    final boolean joined = this.cutMs != NONE && over <= (exact(packets.get(first), rate) ? 0L : rate / 1_000L + 1L);
                    final int count = over <= 0L || joined ? block.count() : (int) (end - starts[i]);
                    final long lengthMs = Math.max(1L, count * 1_000L / rate);
                    this.cutMs = startMs[i];
                    this.cutSample = starts[i];
                    given = true;
                    if (!this.audioFrames.put(reversed(block, count), 1L - startMs[i] - lengthMs, lengthMs, generation)) return false;
                }
                if (sinceMs == span.fromMs()) break; // WHERE THIS PART STARTED IS KNOWN FOR THE NEXT SPAN
                untilMs = given ? this.cutMs : sinceMs;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return true;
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
        if (video == null && audio == null)
            throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_NOTHING) + "Failed to open the media, neither its picture nor its sound can play", failure);

        if (audio == null) this.sound = this.main; // NOTHING READS A SEPARATE TRACK NOBODY HEARS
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
        input.whole = this.registered(uri, cached);
        if (input.whole != null) return CodecsAPI.demuxer(input.whole);
        if (this.aborted) throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_ABORTED) + "Failed to open the media, it was aborted");
        this.reached = true;
        input.source = cached != null ? FFSource.open(cached, null, input.abort) : FFSource.open(uri, this.headers, input.abort);
        return new FFDemuxer(input.source);
    }

    // THE BYTES OF A SOURCE WHOSE SIGNATURE A MOD REGISTERED, OR null FOR ANY OTHER. ASKING READS NO MORE THAN THE LONGEST SIGNATURE: AN ENDLESS OR SLOW
    // SOURCE MAY SEND LITTLE ELSE. IT WAITS WHERE AN INTERRUPT CUTS IT, WHICH NO READ OF A SOCKET HERE WOULD NOTICE
    private ByteBuffer registered(final URI uri, final Path cached) throws IOException {
        final int signature = Registry.signature();
        final boolean file = cached != null || "file".equalsIgnoreCase(uri.getScheme());
        if (signature == 0 || !file && !IOTool.web(uri)) return null;
        final String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return null;
        final byte[] head;
        try {
            if (!file) head = NetworkCache.head(uri, this.headers, signature);
            else try (final InputStream in = Files.newInputStream(cached != null ? cached : Path.of(uri))) { head = in.readNBytes(signature); }
        } catch (final IOException | RuntimeException e) {
            if (this.aborted) throw e;
            LOGGER.debug(IT, "No signature read from {}, it goes to FFmpeg", uri, e);
            return null;
        }
        final Registry.Format format = Registry.format(ByteBuffer.wrap(head), 0);
        if (format == null || format.demuxer() == null) return null; // FFMPEG MAY READ WHAT A MOD ONLY WRITES
        final long limit = DataTool.megabytes(Math.max(1L, WaterMediaConfig.codecs.maxRegisteredSourceSize));
        return ByteBuffer.wrap(NetworkCache.read(cached != null ? cached.toUri() : uri, this.headers, "*/*", limit, false).bytes());
    }

    // STARTS A SOURCE THAT CANNOT SEEK OVER FROM ITS FIRST PACKET: FFMPEG OPENS ITS AGAIN, AND A REGISTERED ONE IS WHOLE IN MEMORY
    private void restart(final Input input) throws IOException {
        if (input.whole == null) {
            if (!input.demuxer.seek(0L)) throw new IOException(DataTool.errCode(WaterMedia.ERR_PIPELINE_NO_SEEK) + "Failed to seek, the source only goes forward");
            return;
        }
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
        return new Samples(pcm, samples.type(), samples.sampleRate(), samples.channels(), samples.timeMs());
    }

    // THE LATEST PLACE UP TO untilMs WHERE A PART MAY END SO THAT A CLOCK AT clockMs, WHICH GOES BACK packetMs PER PACKET DECODED FROM ITS KEYFRAME, IS STILL
    // AHEAD OF IT ONCE DECODED, OR Long.MIN_VALUE WITHOUT ONE
    static long aim(final long[] times, final List<Packet> packets, final long untilMs, final long clockMs, final double packetMs) {
        long best = NONE;
        int key = -1;
        for (int i = 0; i < times.length; i++) {
            if (packets.get(i).key()) key = i;
            if (key >= 0 && times[i] < untilMs && times[i] > best && times[i] + 1L + packetMs * (i - key + 2) <= clockMs) best = times[i];
        }
        return best == NONE ? NONE : Math.min(untilMs, best + 1L);
    }

    // THE FIRST count SAMPLE FRAMES OF A BLOCK FROM THE LAST TO THE FIRST
    private static Samples reversed(final Samples samples, final int count) {
        final int size = samples.channels() * samples.type().bytes();
        final ByteBuffer from = samples.pcm();
        final ByteBuffer pcm = ByteBuffer.allocateDirect(count * size).order(from.order());
        for (int i = 0; i < count; i++) pcm.put(i * size, from, from.position() + (count - 1 - i) * size, size);
        return new Samples(pcm, samples.type(), samples.sampleRate(), samples.channels(), samples.timeMs());
    }

    // WHETHER THE TIMES OF A PACKET NAME A SAMPLE
    private static boolean exact(final Packet packet, final int rate) {
        return packet instanceof final FFPacket own && own.timeBase().num() == 1 && own.timeBase().den() == rate;
    }

    // WHEN A PACKET SHOWS, AND WHEN EACH OF A SPAN DOES: ONE THAT DOES NOT SAY FOLLOWS THE ONE BEFORE
    private static long time(final Packet packet) { return packet.timeMs() != Frame.NO_TIME ? packet.timeMs() : packet.decodeMs() != Frame.NO_TIME ? packet.decodeMs() : 0L; }

    private static long[] times(final List<Packet> packets) {
        final long[] times = new long[packets.size()];
        for (int i = 0; i < times.length; i++) {
            final Packet packet = packets.get(i);
            times[i] = i > 0 && packet.timeMs() == Frame.NO_TIME && packet.decodeMs() == Frame.NO_TIME ? times[i - 1] + 1L : time(packet);
        }
        return times;
    }

    // THE SAME PACKET FOR ANOTHER PASS OF THE DECODER, WHICH CLOSES WHAT IT TAKES. THE SPAN CLOSES THE FIRST ONE
    private static Packet again(final Packet packet) {
        return new Packet(packet.track(), packet.data(), packet.timeMs(), packet.decodeMs(), packet.durationMs(), packet.key());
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
    // THE PLAYER BEHIND IT. EVERY CALL COMES FROM THE MAIN READER, EXCEPT failed, WHICH ANY READER MAKES, AND keep
    interface Host {
        // THE CACHED COPY OF AN ADDRESS, OR null TO READ IT FROM ITS ORIGIN; IT MAY BLOCK
        Path cached(final URI uri) throws IOException;
        // THE VULKAN DEVICE OF THE ENGINE FOR AN FFMPEG CODEC, WHOSE REFERENCE THE DECODER THEN OWNS, OR null
        FFDecoder.Device vulkan(final int codecId);
        // FORMATS THE AUDIO ENGINE FOR A SOURCE AND RETURNS THE PCM IT TAKES, OR null TO PLAY NO SOUND
        Pcm audio(final SampleType type, final int channels, final int rate);
        // A COPY OF A PICTURE IN RAM, AT THE SIZE AND IN A LAYOUT THE GRAPHICS ENGINE TAKES, OR null WHEN IT CANNOT BE MADE. FROM THE VIDEO DECODER
        FramePool.Kept keep(final IFrame frame, final FramePool pool) throws IOException;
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
        private long videoUntilMs, audioUntilMs; // WHERE WHAT PLAYS BACKWARDS OF EACH TRACK IS STILL TO READ, OF ITS READER ONLY
        private boolean covered; // THE COVER OF THIS GENERATION WAS READ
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
