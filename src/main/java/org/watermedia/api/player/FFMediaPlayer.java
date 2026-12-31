package org.watermedia.api.player;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.lwjgl.system.MemoryUtil;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.codecs.ffmpeg.FFFrame;
import org.watermedia.api.codecs.ffmpeg.FFTrack;
import org.watermedia.api.codecs.ffmpeg.VkFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MathUtil;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Track;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.swscale.SwsContext;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.natives.ffmpeg.global.swscale;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.M3UTool;
import org.watermedia.tools.ThreadTool;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadFactory;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * MediaPlayer implementation for video and sound: anything FFmpeg opens and the formats mods register, which need no FFmpeg.
 * <p>A lifecycle thread opens one {@link Pipeline} per run and consumes the frames its demux, video
 * and audio threads produce, pacing them on the {@link PlaybackClock}. HLS inputs add a
 * short-lived probe thread that classifies the playlist as live or VOD while playback
 * already runs.
 * <p>Video frames are uploaded to GFXEngine as native YUV planes whenever the pixel
 * format is directly supported (YUV420P, NV12, etc.), avoiding CPU-side sws_scale.
 * For unsupported formats, sws_scale to BGRA is used as a fallback.
 * <p>When {@link #scale(int, int)} or a {@link LodLevel} below MAX is active, frames
 * are downscaled with sws_scale before upload, in the native pixel format when
 * supported as sws output, otherwise as BGRA. The target is resolved per frame, so
 * LOD changes apply on the fly without disturbing playback.
 * <p>With a {@link VKEngine} whose device decodes video, frames stay on the GPU: libplacebo
 * turns them into SDR RGBA there when the device runs it, and the engine scales them.
 */
public final class FFMediaPlayer extends MediaPlayer {
    private static final Marker IT = MarkerManager.getMarker(FFMediaPlayer.class.getSimpleName());
    // PIPELINE THREADS ARE OWNED WORKERS (THEIR CALLBACKS CANNOT RUN LIFECYCLE OPERATIONS) NAMED FFThread-<PLAYER>-<ROLE>
    private static final ThreadFactory THREADS = ThreadTool.workerFactory("FFThread", Thread.NORM_PRIORITY);

    // A/V SYNC THRESHOLDS (SECONDS)
    private static final long EARLY_MS = 40;
    private static final double AV_SYNC_TOO_EARLY_SEC = EARLY_MS / 1_000.0;
    // AUDIO FEEDS THE SFX ENGINE EAGERLY: ITS BUFFER POOL IS THE BACKPRESSURE (upload() FALSE WHEN FULL) AND ITS QUEUE DEPTH
    // ABSORBS GAME HITCHES. THIS LEAD ONLY CAPS BOGUS PTS JUMPS AND MUST STAY WELL BELOW THE CLOCK JUMPS FFDemuxer CORRECTS
    private static final long AUDIO_MAX_LEAD_MS = 500;

    // PERFORMANCE MONITORING: THE CLOCK RATE IS SAMPLED AND CHECKED EVERY INTERVAL; SLOW CONSUMPTION ITERATIONS ARE
    // COUNTED AND REPORTED ONCE WHEN THE RUN ENDS
    private static final long PERF_CHECK_INTERVAL_MS = 2_000;
    private static final double PERF_RATE_WARN_THRESHOLD = 0.90;
    private static final String SLOW_REPORT = "Slow consumption iterations: {} in {}ms (worst={}ms, audio={}ms, video={}ms, frame={}ms)";

    // BUFFERING: HOW LONG A STREAM MAY HAVE NOTHING TO PLAY OR THE PICTURE MAY TRAIL ITS DECODER BEFORE BOTH WAIT, AND THE MEDIA EVERY
    // STREAM QUEUES BEFORE A STARVED ONE RESUMES, DOUBLED WHEN IT STARVES AGAIN WITHIN THE WINDOW
    private static final long STARVED_MS = 300;
    private static final long BEHIND_MS = 3_000;
    private static final long CUSHION_MS = 1_000;
    private static final long CUSHION_WINDOW_MS = 30_000;
    // HOW FAR PAST THE TARGET OF ITS SEEK THE SESSION OF A FOLLOWER MAY BE FOR THE LANDING TO FOLLOW IT, AND HOW FAR AHEAD A SEEK IS
    // SERVED BY DROPPING WHAT WAS READ (VP9 AND AV1 DECODE EVERY FRAME THEY DROP)
    private static final long GUIDE_RANGE_MS = 10_000;
    private static final long CATCH_UP_MS = 3_000;
    // THE SOUND A REPEAT MAY CUT WHEN IT FLUSHES THE ENGINE
    private static final long TAIL_MS = 50;
    // A CLOCK OF THE HOST: HOW FAR THE SOUND MAY BE FROM IT, HOW CLOSE IT STARTS OVER, WHERE A CLOCK PAST THE END LEAVES THE PICTURE AND
    // HOW OFTEN A HELD ONE IS ASKED WHETHER IT RUNS AGAIN
    private static final long SOUND_DRIFT_MS = 80;
    private static final long SOUND_START_MS = 10;
    private static final long LAST_PICTURE_MS = 1_000;
    private static final long HOST_POLL_MS = 10;
    private static final float MAX_SOUND_SPEED = 4.0f;
    // BUFFER SETS OF THE ROTATING UPLOAD POOL (SEE planePool)
    private static final int PLANE_POOL_SETS = 4;
    // A RESUME AFTER THIS LONG ON HOLD READS AN HLS INPUT AGAIN (SEE pause)
    private static final long REREAD_HOLD_MS = 10_000L;
    // HOW FAR APART SOUND AND PICTURE MAY START FOR A LANDING TO WAIT FOR BOTH
    private static final long JOIN_MS = 500L;
    private static final long NO_SOUND = Long.MIN_VALUE;

    private static int players; // GUARDED BY THREADS

    // WHAT READS AND DECODES: ONE PER RUN (A QUALITY SWITCH OPENS ANOTHER), null BETWEEN RUNS
    private volatile Pipeline decoder;
    private final Pipeline.Host callbacks = new Callbacks();

    // CONVERSION: FORMAT CONVERSION AND/OR scale/LOD DOWNSCALE OF THE FRAMES OF FFMPEG, AND OF THE ONES IN PLAIN MEMORY A REGISTERED DECODER DELIVERS
    private Scaler scaler;
    private Scaler keeper; // THE SAME FOR THE PICTURES KEPT TO PLAY BACKWARDS, OF THE VIDEO DECODER THREAD
    private Resampler resampler;
    private PixelFormat resampledFormat;
    private int resampledWidth;
    private int resampledHeight;
    private ByteBuffer resampled; // WHAT IT WRITES, REUSED

    // THREADS: lifecycleLock SERIALIZES start()/stop()/release() AGAINST EACH OTHER; IT IS NEVER
    // HELD ACROSS A JOIN, SO A LIFECYCLE PUBLISHING ITS LAST STATUS CANNOT DEADLOCK A RELEASE
    private final String group;
    private final Object lifecycleLock = new Object();
    private final Object releaseLock = new Object();
    private volatile Thread lifecycleThread;

    // STATUS + SYNCHRONIZATION
    private final PlaybackClock clock = new PlaybackClock();
    private volatile boolean switchRequest = false; // A QUALITY OR AUDIO TRACK CHANGE THE CONSUMPTION LOOP APPLIES WITH A NEW DECODER
    private volatile boolean released = false; // ONCE release() RUNS THE ENGINES ARE FREED: REJECT NEW start()s
    private volatile boolean releaseDone; // SET ONCE THE ENGINES ARE FREED, SO A REPEATED release() IS A NO-OP
    private volatile boolean releasing; // A release() IS JOINING THE PIPELINE: STATUS DELIVERY WAITS FOR IT (SEE holdStatus)
    private volatile boolean playable; // THE SOURCE OPENED AT LEAST ONCE AND NOTHING FAILED SINCE (canPlay())
    private volatile float fps; // 0 UNTIL THE VIDEO STREAM REPORTS A PLAUSIBLE RATE; AUDIO-ONLY STAYS 0
    private volatile long displayTimeMs; // HOW LONG A SINGLE-FRAME SOURCE STAYS UP BEFORE ENDED (0 = FOREVER)
    private volatile int runSerial; // BUMPED PER lifecycle() RUN SO ASYNC PROBES CANNOT WRITE INTO A LATER RUN
    private volatile long seekTargetMs; // WHERE THE SEEK STAMPED IN seekNanos WAS SENT, FOR ITS LANDING REPORT
    private volatile Boolean hlsLiveSource;
    private volatile boolean still; // THE SOURCE OF THIS RUN HAS A SINGLE PICTURE AND NO SOUND

    // NATIVE-FREE SNAPSHOTS FOR PUBLIC GETTERS: duration()/live()/canPlay() RUN ON THE GAME/RENDER THREAD WHILE THE
    // LIFECYCLE THREAD MAY BE CLOSING THE DECODER, AND READING ITS NATIVE STRUCTS THERE IS A USE-AFTER-FREE (JVM CRASH)
    private volatile boolean opened;
    private volatile long mediaDurationMs = NO_DURATION;

    // AUDIO TRACKS: THE LIST HOSTS READ (IMMUTABLE, REPLACED WHOLE ON EACH OPEN BY THE DECODER'S DEMUX THREAD), THE TRACK THE
    // CURRENT OR LAST RUN DECODES AND THE HOST'S PICK, WHICH SURVIVES QUALITY SWITCHES AND RESTARTS (null LETS THE DECODER CHOOSE)
    private volatile List<AudioTrack> audioTracks;
    private volatile AudioTrack audioTrack;
    private volatile AudioTrack audioPick;

    // ROTATING PLANE POOL FOR UPLOADS: FrameQueue RECYCLES FRAME DATA AFTER next() AND THE RENDER THREAD MAY RUN A QUEUED
    // UPLOAD AFTER SEVERAL LATER FRAMES (~1ms APART), SO ONE BUFFER SET WOULD TEAR MID-READ; THE SETS COVER THE REALISTIC
    // BURST DEPTH (POST-HITCH CATCH-UP ≈ skipThreshold)
    private final ByteBuffer[][] planePool = new ByteBuffer[PLANE_POOL_SETS][];
    private int planePoolIdx;
    // BASE-ADDRESS ALIGNMENT THE GFXENGINE WANTS FOR ZERO-COPY HOST IMPORT (-1 = NOT YET QUERIED, 0 = NONE).
    // WHEN > 0 THE POOLED BUFFERS ARE PAGE-ALIGNED VIA MemoryUtil AND MUST BE FREED EXPLICITLY.
    private int planeAlign = -1;

    // STATS
    private long totalSkippedFrames = 0;
    private long totalRenderedFrames = 0;

    // FORMAT CHANGE DETECTION (RENDER THREAD ONLY)
    private int lastFrameWidth;
    private int lastFrameHeight;
    private PixelFormat lastFormat;
    private int lastBitsPerComponent;
    private Colorimetry lastColor;
    private boolean uploadRefused; // THE ENGINE REFUSED THE LAST LAYOUT: FRAMES DROP UNTIL IT CHANGES

    // WHAT THE RUN PLAYS (LIFECYCLE THREAD ONLY): THE DECODER GENERATION AND THE CLOCK EPOCH, WHETHER THEIR FRAMES LANDED (THE CLOCK RUNS
    // FROM FRAMES EVERY STREAM HAS) AND THE FLOOR SENT TO THE DECODER, BELOW WHICH NOTHING PLAYS
    private int generation;
    private int epoch;
    private boolean settled;
    private boolean reversed;  // THE FRAMES PLAY BACKWARDS AND CARRY THEIR TIME NEGATED, AND SO DOES EVERY TIME BELOW THAT IS COMPARED WITH THEM (SEE at)
    private boolean starting;  // THE RUN STARTS FROM AN END AND HAS NOT LANDED YET
    private boolean fromStart; // THE LANDING PLAYS FROM THE BEGINNING OF THE MEDIA, OR FROM ITS END BACKWARDS
    private long floorMs = Long.MIN_VALUE;
    // THE MEDIA A REBUFFER WAITS FOR, AND WHERE THE FOLLOWER SAYS THE SESSION IS WHILE A SEEK FLIES
    private volatile long cushionMs;
    private volatile long guideMs = Long.MIN_VALUE;

    // THE CLOCK OF THE HOST (LIFECYCLE THREAD ONLY): THE ONE FOLLOWED, WHETHER THIS RUN ALREADY WENT WHERE IT IS, WHETHER IT DECIDES THE TIME OF THIS
    // MEDIA, IS OUT OF IT OR RUNS AT A SPEED THE ENGINE CANNOT PLAY, AND WHERE WHAT PLAYED LAST AND WHAT THE ENGINE TOOK LAST END
    private Host followed;
    private Correction correction;
    private boolean aligned;
    private boolean governed;
    private boolean outside;
    private boolean resting;  // A CLOCK HELD PAST THE END LEFT IT ON THE LAST PICTURE, WHICH ONLY A SEEK BACKWARDS FROM THE END FINDS FOR SURE
    private boolean pictured; // A PICTURE WAS SHOWN SINCE THE LAST SEEK
    private boolean silent;
    private boolean rushed; // THE CLOCK RUNS FASTER THAN A DECODER IS EXPECTED TO FOLLOW
    private long playedMs = Long.MIN_VALUE;
    private long pictureMs = Long.MIN_VALUE; // WHERE THE LAST PICTURE SHOWN STARTS, OR WHERE THE LAST SEEK WENT BEFORE IT SHOWS ANY
    private long soundMs = NO_SOUND;
    private long uploadedMs = NO_SOUND; // WHERE WHAT THE ENGINE TOOK LAST ENDS, WHOEVER THE CLOCK BELONGS TO

    // PERFORMANCE COUNTERS
    private long perfLastCheckMs;
    private long perfLastClockMs;
    private double perfLastSpeed = 1.0;
    private int perfAudioUploads;
    private int perfVideoRenders;
    private long warnedMs; // WHEN THE WARNINGS OF THE PIPELINE WERE LAST TAKEN

    // ANOMALY LATCHES: EACH REPEATABLE ANOMALY IS LOGGED ONCE PER PLAYER
    private boolean rateWarned;
    private boolean refusedWarned;
    private boolean decodedWarned;
    private boolean convertWarned;
    private boolean starvationWarned;
    private boolean behindWarned;

    // NOTHING IS OPENED UNTIL start(); THE HEAVY FFMPEG SETUP RUNS ON THE DECODER'S THREADS SPAWNED THEN.
    // A NULL gfx MEANS AUDIO-ONLY AND A NULL sfx VIDEO-ONLY PLAYBACK
    FFMediaPlayer(final MRL mrl, final int sourceIndex, final GFXEngine gfx, final SFXEngine sfx) {
        super(mrl, sourceIndex, gfx, sfx);
        synchronized (THREADS) {
            this.group = "FFThread-" + players++;
        }
        // EVERY SEPARATE TRACK IS A PROVISIONAL ENTRY UNTIL A RUN OPENS IT; WITHOUT AN AUDIO ENGINE THERE IS NOTHING TO PICK
        final List<AudioTrack> provisional = new ArrayList<>();
        final List<Track> tracks = sfx == null ? List.of() : this.source.audioTracks();
        for (int i = 0; i < tracks.size(); i++) provisional.add(new AudioTrack(i, -1, tracks.get(i).name(), tracks.get(i).lang()));
        this.audioTracks = List.copyOf(provisional);
        // EVERY CLOCK TRANSITION (INCLUDING THE ONES THE PIPELINE MAKES INTERNALLY) REACHES THE LISTENERS, HELD WHILE A RELEASE
        // JOINS THE PIPELINE (SEE holdStatus)
        this.clock.listener((previous, current) -> {
            this.queueStatus(previous, current);
            this.deliverStatus();
        });
        this.arm();
    }

    // PUBLIC API

    @Override
    public void release() {
        // FAIL FAST FROM THE PLAYER'S OWN THREADS BEFORE TOUCHING ANY STATE, SO THE HOST CAN RETRY LATER
        final Thread caller = Thread.currentThread();
        final Pipeline decoder = this.decoder;
        if (caller == this.lifecycleThread || decoder != null && decoder.owns(caller))
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFPLAYER_RELEASE_CALLBACK) + "Failed to release the player from a playback callback, release it from its host thread");
        // ONE RELEASE AT A TIME: A CONCURRENT SECOND CALL WAITS AND THEN FINDS THE WORK DONE. STOPPED AND WHATEVER THE PIPELINE
        // PUBLISHED WHILE IT WAS JOINED ARE HEARD AFTER THE LOCK, SO A LISTENER CAN WAIT FOR A THREAD THAT CALLS INTO THIS PLAYER
        try {
            synchronized (this.releaseLock) {
                this.releasing = true;
                this.disarm();
                final Thread lifecycle;
                synchronized (this.lifecycleLock) {
                    if (this.releaseDone) return;
                    LOGGER.debug(IT, "Release requested");
                    this.released = true; // GATE OUT ANY LATER start(): THE ENGINES ARE ABOUT TO BE FREED
                    // TEAR DOWN DIRECTLY RATHER THAN THROUGH stop(): THE RELEASE PUBLISHES ITS OWN STOPPED ONCE THE PIPELINE IS JOINED
                    this.abort();
                    lifecycle = this.lifecycleThread;
                }
                // WAIT FOR THE PIPELINE TO EXIT BEFORE FREEING ENGINES: THE CONSUMPTION LOOP KEEPS TOUCHING sfx/gfx
                // AND NATIVE CONTEXTS UNTIL IT FINISHES; abort() CUTS THE DECODER'S NATIVE I/O SHORT
                if (lifecycle != null) ThreadTool.join(lifecycle);
                // RETIRE EACH GPU IMPORT BEFORE FREEING ITS HOST BUFFER, WHILE THE GRAPHICS ENGINE IS LIVE.
                // AUDIO ADAPTER CLEANUP MAY THROW, SO THE DECODED PLANE POOL MUST ALREADY BE RELEASED.
                this.freePlanePool();
                this.playable = false;
                this.clock.halt(); // EVERY PLAYER LANDS STOPPED ON RELEASE, EVEN FROM ERROR
                this.releaseDone = true;
                super.release();
            }
        } finally {
            this.releasing = false;
            this.clock.drain();
            this.deliverStatus();
        }
    }

    @Override
    public boolean pause(final boolean paused) {
        // THE CLOCK OF THE HOST IS ONLY ASKED FOR WHAT WOULD CHANGE SOMETHING
        final Host host = this.host();
        if (host == null) return this.hold(paused);
        if (!this.clock.pausable(paused) || !host.asks(() -> host.clock.pause(paused))) return false;
        // THE PLAYBACK THREAD MAY HAVE READ THE CLOCK AND DONE IT ALREADY: THE CALL CHANGED THE PLAYER ALL THE SAME
        this.hold(paused);
        return true;
    }

    // PAUSES OR RESUMES WITHOUT ASKING THE CLOCK OF THE HOST, WHICH ALSO LEADS HERE WHEN IT STOPS OR RUNS AGAIN
    private boolean hold(final boolean paused) {
        // THE ORIGIN CUTS A SEGMENT DOWNLOAD LEFT IDLE AND FFMPEG SKIPS ITS REST: A LONG HOLD RESUMES BY READING AGAIN
        final Pipeline decoder = this.decoder;
        final long heldMs = this.clock.heldMs();
        final boolean reread = !paused && heldMs >= REREAD_HOLD_MS && decoder != null && decoder.hls() && this.canSeek()
                && !decoder.ended() && this.clock.reread();
        // NOBODY ANSWERS AN RTSP SERVER WHILE ITS READER IS PARKED AND IT CLOSES THE SESSION: THE INPUT OPENS AGAIN, A LIVE ONE AT ITS EDGE
        if (!paused && heldMs >= REREAD_HOLD_MS && decoder != null && !decoder.ended()
                && ("rtsp".equalsIgnoreCase(decoder.uri().getScheme()) || "rtsps".equalsIgnoreCase(decoder.uri().getScheme()))) this.switchRequest = true;
        // A CLOCK OF THE HOST RUNS ON WHILE THE INPUT READS AGAIN, SO THE LANDING FOLLOWS IT AS AFTER ANY OTHER SEEK (SEE guide)
        if (reread && this.host() != null) {
            this.seekTargetMs = this.time();
            this.seekNanos = System.nanoTime();
        }
        final boolean changed = reread || this.clock.paused(paused);
        // THE AUDIO ENGINE FOLLOWS, OR OPENAL PLAYS ITS QUEUE INTO AN UNDERRUN AND RESUMES FROM A STOPPED SOURCE (AUDIBLE
        // GAP). ONLY ON A REAL TRANSITION: play() ON A TERMINAL STATE (ENDED/STOPPED) WOULD REPLAY THE RESIDUAL QUEUE
        if (changed && this.sfx != null) {
            if (paused) this.sfx.pause();
            // A CLOCK THAT STILL BUFFERS (SEEK, REREAD) STAYS QUIET: ITS LANDING STARTS THE ENGINE
            else if (this.clock.status() == Status.PLAYING) this.sfx.play();
        }
        if (reread) LOGGER.debug(IT, "Resume after a {}ms hold reads the HLS input again from {}ms", heldMs, this.time());
        else if (changed) LOGGER.debug(IT, "Pause -> {}", paused);
        return changed;
    }

    @Override
    public boolean stop() {
        synchronized (this.lifecycleLock) {
            final Thread lifecycle = this.lifecycleThread;
            if (lifecycle != null && lifecycle.isAlive() && !lifecycle.isInterrupted()) return this.abort();
        }
        // AN ENDED OR FAILED PIPELINE IS ALREADY GONE: stop() ONLY MOVES THE STATUS AND REWINDS THE CLOCK.
        // OUTSIDE THE LOCK BECAUSE THE TRANSITION NOTIFIES THE LISTENER; A RESTART RACING IT RE-CHECKS LOADING
        final Status status = this.clock.status();
        return (status == Status.ENDED || status == Status.ERROR) && this.clock.transition(Status.STOPPED);
    }

    @Override
    public boolean togglePlay() {
        return switch (this.clock.status()) {
            case ENDED, STOPPED -> this.launch(false, -1L);
            case WAITING, ERROR -> false;
            default -> this.pause(!this.clock.pauseRequested());
        };
    }

    @Override
    public boolean seek(final long timeMs) {
        return this.askSeek(timeMs, true, false);
    }

    @Override
    public boolean seekQuick(final long timeMs) {
        return this.askSeek(timeMs, false, false);
    }

    // FRAME STEPPING IS A PAUSED-ONLY CONTROL ON EVERY PLAYER
    @Override
    public boolean previousFrame() {
        if (!super.previousFrame() || !this.paused() || !this.canSeek()) return false;
        return this.askSeek(this.time() - this.clock.frameDurationMs(), true, this.speed() < 0f);
    }

    @Override
    public boolean nextFrame() {
        if (!super.nextFrame() || !this.paused() || !this.canSeek()) return false;
        // THE NEXT FRAME IS ALMOST ALWAYS READ ALREADY, SO THE STEP DROPS UP TO IT INSTEAD OF ASKING THE INPUT AGAIN
        // BACKWARDS A PICTURE LANDS ON ITS LAST INSTANT, SO ONE THAT ENDS THERE WOULD STAY
        return this.askSeek(this.time() + this.clock.frameDurationMs() + (this.speed() < 0f ? 1L : 0L), true, this.speed() > 0f);
    }

    @Override
    public float fps() { return this.fps; }

    @Override
    public Status status() { return this.clock.status(); }

    @Override
    public void displayTime(final long ms) { this.displayTimeMs = ms; }

    @Override
    public long displayTime() { return this.displayTimeMs; }

    @Override
    public boolean live() {
        final Boolean hls = this.hlsLiveSource;
        if (hls != null) return hls;
        return this.opened && this.mediaDurationMs == NO_DURATION;
    }

    @Override
    public boolean canSeek() { return this.playable && !this.live(); }

    @Override
    public boolean canPlay() { return this.playable; }

    @Override
    public long duration() { return this.live() ? NO_DURATION : this.mediaDurationMs; }

    @Override
    public int buffered() {
        // A PIPELINE THAT IS PLAYING OR PAUSED IS KEEPING UP, AND ONE THAT READ ITS INPUT TO THE END HAS NOTHING LEFT TO WAIT FOR.
        // LOADING AND BUFFERING REPORT THE STREAM WITH THE LEAST QUEUED, AGAINST THE MEDIA THE PLAYER WAITS FOR
        final Status status = this.clock.status();
        final Pipeline decoder = this.decoder;
        if (decoder == null) return 0;
        if (this.opened && (status == Status.PLAYING || status == Status.PAUSED || decoder.ended())) return 100;
        final long wanted = Math.max(CUSHION_MS, this.cushionMs);
        return (int) (Math.min(decoder.buffered(), wanted) * 100L / wanted);
    }

    @Override
    public void quality(final MediaQuality quality) {
        super.quality(quality);
        final Thread lifecycle = this.lifecycleThread;
        if (lifecycle != null && lifecycle.isAlive() && !lifecycle.isInterrupted()) {
            this.switchRequest = true;
            LOGGER.debug(IT, "Quality switch requested -> {}", quality);
        }
    }

    @Override
    public List<AudioTrack> audioTracks() { return this.audioTracks; }

    @Override
    public AudioTrack audioTrack() { return this.audioTrack; }

    @Override
    public boolean audioTrack(final AudioTrack track) {
        if (track == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_FFPLAYER_NULL_TRACK) + "Failed to select the audio track due to null track");
        if (this.sfx == null || this.released) return false;
        // ONLY AN ENTRY OF THE LIST COUNTS, FOUND BY ORIGIN AND STREAM; A PROVISIONAL PICK IS THE STREAM ITS ORIGIN PLAYS ONCE OPEN
        AudioTrack entry = null;
        for (final AudioTrack listed: this.audioTracks)
            if (listed.track() == track.track() && listed.stream() == track.stream()) entry = listed;
        final AudioTrack pick = this.audioPick;
        final AudioTrack playing = this.audioTrack;
        final AudioTrack current = pick == null || pick.provisional() && playing != null && playing.track() == pick.track() ? playing : pick;
        if (entry == null || current != null && current.track() == entry.track() && current.stream() == entry.stream()) return false;
        this.audioPick = entry;
        // A RUNNING PIPELINE SWITCHES ON ITS LOOP; ANY OTHER PLAYS THE PICK FROM ITS NEXT START
        final Thread lifecycle = this.lifecycleThread;
        if (lifecycle != null && lifecycle.isAlive() && !lifecycle.isInterrupted()) this.switchRequest = true;
        LOGGER.debug(IT, "Audio track switch requested -> {}", entry);
        return true;
    }

    @Override
    public long time() { return Math.max(0L, this.clock.timeMs()); }

    @Override
    public boolean speed(final float speed) {
        if (!super.speed(speed)) return false;
        // THE LOOP ADOPTS THE SPEED A CLOCK OF THE HOST TOOK
        if (this.host() == null) this.clock.speed(speed);
        LOGGER.debug(IT, "Speed -> {}x", speed);
        return true;
    }

    @Override
    boolean reversible() { return !this.opened || this.canSeek() && !this.still; }

    @Override
    boolean adopt(final float speed) {
        if (!super.adopt(speed)) return false;
        if (this.clock.speed() != speed) this.clock.speed(speed); // THE LOOP FINDS OUT WHETHER THE SOUND CAN FOLLOW (SEE rate)
        return true;
    }

    /** Whether the active video pipeline decodes on the GPU (a hardware decoder is in use). */
    public boolean hwAccel() {
        final Pipeline decoder = this.decoder;
        return decoder != null && decoder.hardware();
    }

    // INTERNAL API

    // LAUNCHES A LIFECYCLE RUN, ABORTING THE ONE IN FLIGHT. THE PAUSE INTENT AND THE INITIAL SEEK TRAVEL
    // WITH THE RUN (THE CLOCK IS RESET BY IT); THE THREAD STARTS UNDER THE LOCK SO release() ALWAYS JOINS IT
    @Override
    boolean launch(final boolean paused, final long seekMs) {
        synchronized (this.lifecycleLock) {
            // release() FREES gfx/sfx: REBUILDING THE PIPELINE ON DEAD ENGINES WOULD CRASH ON UPLOAD
            if (this.released) {
                LOGGER.debug(IT, "start() ignored: player already released");
                return false;
            }
            LOGGER.debug(IT, "Start requested (quality={}, paused={}, at={}ms)", this.quality, paused, seekMs);
            this.exception = null;
            this.warnings.clear();
            final Thread oldThread = this.lifecycleThread;
            // A RUN THAT ALREADY ENDED OR FAILED IS ONLY TEARING DOWN: THE NEW RUN JOINS IT INSTEAD OF ABORTING IT, SO NO
            // STRAY STOPPED CONSUMES THE LISTENERS A TERMINAL CALLBACK JUST REGISTERED
            final Status current = this.clock.status();
            if (oldThread != null && oldThread.isAlive() && !oldThread.isInterrupted() && current != Status.ENDED && current != Status.ERROR)
                this.abort();
            final Thread thread = this.thread("lifecycle", () -> {
                // join RETURNS false WHEN THIS THREAD IS INTERRUPTED WHILE WAITING: THE RESTART WAS
                // DROPPED, SO LEAVE A CLEAN TERMINAL STATE INSTEAD OF THE PREVIOUS RUN'S STALE STATUS
                if (oldThread != null && !ThreadTool.join(oldThread)) {
                    LOGGER.warn(IT, "Restart aborted: interrupted while joining the previous lifecycle");
                    this.publishTransition(Status.STOPPED);
                    return;
                }
                // THE PREVIOUS RUN MAY HAVE RECORDED A FAILURE WHILE IT TORE DOWN; IT IS GONE NOW, SO ITS FAILURE IS TOO
                this.exception = null;
                this.lifecycle(paused, seekMs);
            });
            this.lifecycleThread = thread;
            thread.start();
        }
        return true;
    }

    @Override
    boolean holdStatus() { return this.releasing; }

    // BEHIND THE SESSION, WHAT WAS ALREADY READ MAY REACH IT: THE CONSUMPTION LOOP DROPS UP TO THERE, OR SEEKS WHEN IT DOES NOT REACH
    @Override
    boolean catchUp(final long ms) { return this.requestClampedSeek(ms, true, true); }

    // PRECISE, OR A LONG GROUP LEAVES IT AT A KEYFRAME FURTHER THAN THE TOLERANCE, FROM WHERE IT IS CORRECTED AGAIN FOREVER
    @Override
    boolean seekTo(final long ms) { return this.requestClampedSeek(ms, true, false); }

    // READ BY THE CONSUMPTION LOOP WHILE A SEEK HAS NOT LANDED
    @Override
    void guide(final long ms) { this.guideMs = ms; }

    // HELPERS

    // FREES THE ROTATING PLANE POOL. PAGE-ALIGNED BUFFERS (memAlignedAlloc, FOR ZERO-COPY VULKAN IMPORT) ARE
    // NOT GC-MANAGED AND MUST BE FREED EXPLICITLY; allocateDirect SETS ARE LEFT TO THE GC.
    private void freePlanePool() {
        if (this.planeAlign > 0) {
            for (final ByteBuffer[] set: this.planePool) {
                if (set == null) continue;
                for (int i = 0; i < set.length; i++) {
                    if (set[i] != null) {
                        this.gfx.release(set[i]); // DRAINS GPU READS AND DROPS THE IMPORT BEFORE FREEING HOST MEMORY
                        MemoryUtil.memAlignedFree(set[i]);
                    }
                    set[i] = null;
                }
            }
        }
        Arrays.fill(this.planePool, null);
        this.planePoolIdx = 0;
        this.planeAlign = -1;
    }

    // INTERRUPTS THE PIPELINE AND ABORTS BLOCKING NATIVE I/O. SHARED BY stop(), THE RESTART PATH IN launch() AND release()
    private boolean abort() {
        final Thread lifecycle = this.lifecycleThread;
        if (lifecycle != null) {
            LOGGER.debug(IT, "Stop requested (status={}, clock={}ms)", this.clock.status(), this.clock.timeMs());
            final Pipeline decoder = this.decoder;
            if (decoder != null) decoder.abort(); // ABORT BLOCKING NATIVE I/O (OPEN/READ) ASAP
            lifecycle.interrupt();
            return true;
        }
        return false;
    }

    // A SEEK OF THE CALLER, WHICH THE CLOCK OF THE HOST HAS TO TAKE FIRST
    private boolean askSeek(final long timeMs, final boolean precise, final boolean ahead) {
        final Host host = this.host();
        if (host != null) {
            final Status status = this.clock.status();
            if (!this.canSeek() || status == Status.WAITING || status == Status.ERROR) return false;
            final long target = this.clamp(timeMs);
            if (!host.asks(() -> host.clock.seek(target))) return false;
        }
        return this.requestClampedSeek(timeMs, precise, ahead);
    }

    private long clamp(final long timeMs) {
        final long duration = this.duration();
        return Math.max(0L, duration > 0 ? Math.min(timeMs, duration) : timeMs);
    }

    // CLAMP ONLY AGAINST A KNOWN DURATION: duration() RETURNS NO_DURATION (0)
    // FOR UNPROBED/UNKNOWN MEDIA, AND CLAMPING AGAINST THAT SENDS EVERY SEEK TO 0.
    private boolean requestClampedSeek(final long timeMs, final boolean precise, final boolean ahead) {
        if (!this.canSeek()) {
            LOGGER.debug(IT, "Seek to {}ms ignored: source is not seekable", timeMs);
            return false;
        }
        final long target = this.clamp(timeMs);
        LOGGER.debug(IT, "Seek requested -> {}ms (precise={}, clamped from {}ms)", target, precise, timeMs);
        // A FINISHED OR STOPPED PIPELINE IS GONE: SCRUBBING IT MEANS A PAUSED RESTART AT THE TARGET
        final Status status = this.clock.status();
        if (status == Status.ENDED || status == Status.STOPPED) return this.launch(true, target);
        if (!this.clock.requestSeek(target, precise, ahead)) return false;
        // STAMPED ONCE THE CLOCK BUFFERS: THE FOLLOWER TIMES THE LANDING AND THE CONSUMPTION LOOP REPORTS IT
        this.seekTargetMs = target;
        this.seekNanos = System.nanoTime();
        return true;
    }

    // TERMINAL TRANSITION: THE CLOCK NOTIFIES THE LISTENER ITSELF (SEE THE CONSTRUCTOR); A FAILURE
    // ALSO ENDS THE MEDIA'S PLAYABLE LIFE UNTIL THE NEXT start()
    private void publishTransition(final Status next) {
        if (next == Status.ERROR) this.playable = false;
        this.clock.transition(next);
    }

    // COPIES THE PLANES AT from, WHOSE ROWS START strides APART, INTO A POOLED BUFFER SET AND UPLOADS IT: GLEngine MAY RUN THE UPLOAD LATER ON THE RENDER
    // THREAD, BUT THE QUEUE GIVES THE FRAME BACK
    private void uploadPlanes(final long[] from, final int[] strides, final PixelFormat cs, final int height) {
        // QUERY THE ENGINE'S BUFFER ALIGNMENT ONCE: NON-ZERO ASKS FOR PAGE-ALIGNED POOLS SO A ZERO-COPY ENGINE CAN IMPORT THE HOST POINTER
        if (this.planeAlign < 0) this.planeAlign = this.gfx.alignment();

        // GRAB THE NEXT BUFFER SET FROM THE ROTATING POOL (SEE planePool), ALLOCATING ON FIRST USE
        ByteBuffer[] planes = this.planePool[this.planePoolIdx];
        if (planes == null) {
            planes = new ByteBuffer[4];
            this.planePool[this.planePoolIdx] = planes;
        }
        this.planePoolIdx = (this.planePoolIdx + 1) % PLANE_POOL_SETS;
        // EACH PLANE COPIES ITS STRIDE TIMES ITS ROWS; PixelFormat ROUNDS SUBSAMPLED ROWS UP LIKE FFMPEG ALLOCATES THEM
        final ByteBuffer[] bufs = new ByteBuffer[from.length];
        for (int i = 0; i < bufs.length; i++) {
            final long size = (long) strides[i] * cs.planeHeight(i, height);
            planes[i] = this.ensurePlane(planes[i], size);
            // DIRECT NATIVE-TO-NATIVE COPY, NO WRAPPER ByteBuffer PER PLANE PER FRAME; CLEARED FIRST SO memAddress IS THE BASE
            planes[i].clear();
            MemoryUtil.memCopy(from[i], MemoryUtil.memAddress(planes[i]), size);
            planes[i].limit((int) size);
            bufs[i] = planes[i];
        }
        this.gfx.upload(bufs, strides);
    }

    private ByteBuffer ensurePlane(final ByteBuffer buf, final long needed) {
        if (buf != null && buf.capacity() >= needed) return buf;
        if (this.planeAlign > 0) {
            // PAGE-ALIGNED DIRECT BUFFER SO A VULKAN ENGINE CAN IMPORT THE HOST POINTER (VK_EXT_external_memory_host).
            // ROUND THE SIZE UP TO THE ALIGNMENT: THE IMPORT REQUIRES BOTH BASE AND SIZE TO BE MULTIPLES OF IT.
            if (buf != null) {
                // DROP THE ENGINE'S IMPORT OF THE OLD POINTER FIRST: FREEING HOST MEMORY UNDER A
                // LIVE IMPORT (OR RECYCLING ITS ADDRESS) CRASHES THE DRIVER ON THE LATER vkFreeMemory.
                this.gfx.release(buf);
                MemoryUtil.memAlignedFree(buf);
            }
            final long rounded = (needed + this.planeAlign - 1) / this.planeAlign * this.planeAlign;
            return MemoryUtil.memAlignedAlloc(this.planeAlign, (int) rounded);
        }
        return ByteBuffer.allocateDirect((int) needed);
    }

    // THE PLANES OF A PICTURE OF FFMPEG AT THE UPLOAD TARGET, THROUGH A SCALER WHEN THE ENGINE CANNOT TAKE THEM AS THEY ARE, OR null WHEN IT FAILS
    private Planes planes(final FFFrame picture, final Scaler scaler, final boolean direct, final int targetW, final int targetH) {
        final PixelFormat format = picture.format();
        final long[] planes = new long[format.planes()];
        final int[] strides = new int[planes.length];
        boolean flipped = false; // STORED UPSIDE DOWN
        for (int i = 0; i < planes.length; i++) {
            planes[i] = picture.address(i);
            strides[i] = picture.stride(i);
            flipped |= strides[i] < 0;
        }
        final Planes own = new Planes(format, picture.bits(), picture.width(), picture.height(), planes, strides);
        if (direct && !flipped && targetW == picture.width() && targetH == picture.height()) return own;
        final int converted = scaler.scale(picture, direct, targetW, targetH);
        if (converted < 0 || converted == 0 && (!direct || flipped)) return null;
        // WITHOUT A SCALER WHAT THE ENGINE TAKES DEGRADES TO THE SOURCE SIZE
        if (converted == 0) return own;
        final long[] scaled = new long[scaler.format.planes()];
        final int[] steps = new int[scaled.length];
        for (int i = 0; i < scaled.length; i++) {
            scaled[i] = scaler.address(i);
            steps[i] = scaler.stride(i);
        }
        return new Planes(scaler.format, scaler.bits, targetW, targetH, scaled, steps);
    }

    // SHOWS A FRAME AT THE UPLOAD TARGET, OR RETURNS false WHEN IT CANNOT BE SHOWN. THE ENGINE TAKES WHAT IT SAMPLES AS IT IS, IN RAM OR ON ITS OWN DEVICE, AND
    // THE REST IS CONVERTED
    private boolean present(final IFrame source) {
        IFrame frame = source;
        VkFrame gpu = null;
        FFFrame fetched = null;
        try {
            // A FRAME DECODED FOR THE VULKAN ENGINE IS SAMPLED ON THE GPU AND SCALED BY THE ENGINE. A LAYOUT IT CANNOT SAMPLE, OR A TWIN'S POOL ITS DEVICE CANNOT
            // IMPORT, COMES DOWN TO RAM AND FOLLOWS THE SOFTWARE PATH
            if (frame instanceof final VkFrame decoded) {
                if (this.gfx instanceof final VKEngine vk && vk.supports(decoded.format(), decoded.bits()) && vk.samples(decoded)) gpu = decoded;
                else try {
                    frame = fetched = decoded.fetch();
                } catch (final IOException e) {
                    if (!this.decodedWarned) LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_GPU_FRAMES) + "Failed to read GPU decoded frames in {} due to frames that can neither be sampled nor downloaded, frames are dropped", decoded.format(), e);
                    this.decodedWarned = true;
                    return false;
                }
            }

            // scale/LOD MAY REQUIRE A DOWNSCALE BEFORE UPLOAD; THE TARGET IS RESOLVED PER FRAME, SO HOT LOD
            // CHANGES APPLY WITHOUT TOUCHING THE DECODE PIPELINE OR THE CLOCK
            final int targetW = scaled(frame.width(), this.scaleWidth, this.lod.percent());
            final int targetH = scaled(frame.height(), this.scaleHeight, this.lod.percent());
            int width = frame.width(), height = frame.height();
            PixelFormat format = frame.format();
            int bits = frame.bits();
            final Colorimetry color = frame.color();
            final boolean direct = gpu != null || this.gfx.supports(format, bits);
            long[] planes = null;
            int[] strides = null;
            if (gpu != null) {
                width = targetW;
                height = targetH;
            } else if (frame instanceof final FFFrame picture) {
                if (this.scaler == null) this.scaler = new Scaler();
                final Planes ready = this.planes(picture, this.scaler, direct, targetW, targetH);
                if (ready == null) return false;
                width = ready.width();
                height = ready.height();
                format = ready.format();
                bits = ready.bits();
                planes = ready.addresses();
                strides = ready.strides();
            } else {
                Frame plain = frame.download();
                if (!direct || targetW != width || targetH != height) {
                    final PixelFormat target = direct && bits == 8 ? format : PixelFormat.BGRA;
                    if (this.resampler == null || target != this.resampledFormat || targetW != this.resampledWidth || targetH != this.resampledHeight) {
                        if (this.resampler != null) this.resampler.close();
                        this.resampler = Resampler.frames(target, targetW, targetH);
                        this.resampledFormat = target;
                        this.resampledWidth = targetW;
                        this.resampledHeight = targetH;
                        this.resampled = ByteBuffer.allocateDirect(Math.toIntExact(target.frameBytes(targetW, targetH, 8)));
                    }
                    plain = this.resampler.frame(plain, this.resampled);
                    width = targetW;
                    height = targetH;
                    format = target;
                    bits = 8;
                } else if (!plain.pixels().isDirect()) {
                    final int bytes = plain.pixels().remaining();
                    if (this.resampled == null || this.resampled.capacity() < bytes) this.resampled = ByteBuffer.allocateDirect(bytes);
                    this.resampled.clear().put(plain.pixels().duplicate()).flip();
                    plain = new Frame(this.resampled, width, height, format, bits, color, plain.timeMs(), plain.durationMs());
                }
                planes = new long[format.planes()];
                strides = new int[planes.length];
                long address = MemoryUtil.memAddress(plain.pixels());
                for (int i = 0; i < planes.length; i++) {
                    planes[i] = address;
                    strides[i] = format.planeWidth(i, width) * format.texelBytes(i, bits);
                    address += (long) strides[i] * format.planeHeight(i, height);
                }
            }

            // FORMAT CHANGE DETECTION: RECONFIGURE GFXEngine; A REFUSED LAYOUT DROPS FRAMES UNTIL IT CHANGES. RGB
            // LAYOUTS UPLOAD AS THEY ARE, SO ONLY YUV AND GRAY RECONFIGURE ON A COLOR CHANGE
            final boolean tinted = format != PixelFormat.BGRA && format != PixelFormat.RGBA && format != PixelFormat.RGB;
            if (format != this.lastFormat || bits != this.lastBitsPerComponent || width != this.lastFrameWidth || height != this.lastFrameHeight || tinted && !color.equals(this.lastColor)) {
                this.uploadRefused = !this.gfx.format(format, width, height, bits, color);
                this.lastFormat = format;
                this.lastBitsPerComponent = bits;
                this.lastFrameWidth = width;
                this.lastFrameHeight = height;
                this.lastColor = color;
                if (!this.uploadRefused)
                    LOGGER.debug(IT, "GFX format: {} {}x{} {}bit {} (source={}x{})", format, width, height, bits, color, source.width(), source.height());
                else if (!this.refusedWarned) {
                    this.refusedWarned = true;
                    LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_GFX_REFUSED) + "Failed to upload the frame, the graphics engine refused {} {}x{} {}bit and frames are dropped until the layout changes",
                            format, width, height, bits);
                }
            }
            // A REFUSED LAYOUT SKIPS ONLY THE UPLOAD: THE FRAME IS STILL CONSUMED AND THE CLOCK ADVANCES, SO
            // PLAYBACK AND LOOPING KEEP THEIR PACE
            if (this.uploadRefused) return false;
            if (gpu != null) ((VKEngine) this.gfx).upload(gpu);
            else this.uploadPlanes(planes, strides, format, height);
            return true;
        } catch (final IOException e) {
            if (!this.convertWarned) LOGGER.warn(IT, "A picture could not be converted for the graphics engine and is dropped", e);
            this.convertWarned = true;
            return false;
        } finally {
            if (fetched != null) fetched.close();
        }
    }

    // EAGER AUDIO UPLOADS WHILE THE CLOCK RUNS, LIFECYCLE LOOP ONLY (A SECOND CONSUMER RACES THE PIPELINE). THE ENGINE
    // POOL IS THE BACKPRESSURE AND THE CLOCK TRACKS THE AUDIBLE POSITION; A JUST-IN-TIME GATE
    // UNDERRUNS ON EVERY HICCUP; AUDIO_MAX_LEAD_MS ONLY CAPS RUNAWAY PTS JUMPS.
    private boolean drainAudio(final Pipeline decoder) {
        if (this.sfx == null || !decoder.audio()) return false;
        final FrameQueue<Samples> frames = decoder.audioFrames();
        boolean didWork = false;
        // A CLOCK OF THE HOST IS NEVER CORRECTED BY THE SOUND: WHAT IS HEARD TOO FAR FROM IT IS DROPPED AND THE SOUND STARTS OVER WHERE THE CLOCK IS
        if (this.governed && this.soundMs != NO_SOUND) {
            final long pending = this.sfx.pendingMs();
            if (pending == 0L) this.soundMs = NO_SOUND;
            else {
                final long away = this.soundMs - pending - this.at(this.clock.timeMs());
                if (Math.abs(away) > SOUND_DRIFT_MS) {
                    LOGGER.debug(IT, "The sound starts over, it was {}ms away from the clock of the host", away);
                    this.quiet();
                }
            }
        }
        while (true) {
            final FrameQueue.Slot<Samples> slot = frames.peek();
            if (slot == null) break;

            // LEFT BEHIND BY A SEEK, OR ENDS BEFORE THE FLOOR
            if (slot.generation() != this.generation || slot.ptsMs() + slot.durationMs() <= this.floorMs) {
                frames.next();
                didWork = true;
                continue;
            }
            // PAST THE END THE CLOCK STANDS STILL: SOUND THAT COMES LATER THAN THE END IS NEVER HEARD, AND LEFT HERE THE MEDIA WOULD NEVER BE OVER
            if (this.over()) {
                frames.next();
                didWork = true;
                continue;
            }
            if (slot.ptsMs() - this.at(this.clock.timeMs()) > AUDIO_MAX_LEAD_MS) break;
            // SOUND THE ENGINE CANNOT PLAY AT THIS SPEED NEVER REACHES IT, WHOEVER THE CLOCK BELONGS TO, AND A HOLE BEFORE THE NEXT ONE PLAYS OUT AS SILENCE
            final long aheadMs = slot.ptsMs() - this.at(this.clock.timeMs());
            if (!this.governed && (this.silent || aheadMs > EARLY_MS && this.sfx.pendingMs() == 0L)) {
                if (aheadMs + slot.durationMs() > 0L) break;
                frames.next();
                didWork = true;
                continue;
            }
            if (this.governed) {
                final long clockMs = this.at(this.clock.timeMs());
                if (this.silent || this.outside || this.soundMs == NO_SOUND) {
                    // NOTHING IS QUEUED: WHAT IS OVER IS DROPPED AND WHAT COMES LATER WAITS FOR ITS TIME
                    if (slot.ptsMs() + slot.durationMs() <= clockMs) {
                        frames.next();
                        didWork = true;
                        continue;
                    }
                    if (this.silent || this.outside || slot.ptsMs() - clockMs > SOUND_START_MS) break;
                } else if (slot.ptsMs() - this.soundMs > SOUND_DRIFT_MS) break; // A HOLE: WHAT IS QUEUED PLAYS OUT FIRST
            }

            final long framePtsMs = slot.ptsMs();
            final long frameDurationMs = slot.durationMs();

            // THE PIPELINE QUEUES INTERLEAVED PCM IN THE LAYOUT THE ENGINE WAS FORMATTED WITH
            final ByteBuffer audioData = slot.frame().pcm();

            // ENGINE FULL: ITS BUFFER POOL IS THE BACKPRESSURE; STOP UNTIL IT FREES SLOTS
            if (!this.sfx.upload(audioData)) {
                // RE-ASSERT PLAY EVEN ON FAILURE: A STALE MAINTENANCE pause() RACING A RESUME WOULD
                // OTHERWISE DEADLOCK: A PAUSED ENGINE NEVER FREES BUFFERS, SO UPLOADS FAIL FOREVER
                if (!this.clock.pauseRequested()) this.sfx.play();
                break;
            }

            // DON'T START THE SOURCE WHEN A PAUSE IS REQUESTED: AN UPLOAD THAT RACES IT WOULD LEAK A FEW MS OF AUDIO
            if (!this.clock.pauseRequested()) this.sfx.play();
            frames.next();
            this.perfAudioUploads++;

            // CLOCK = AUDIBLE POSITION: THE FRAME PTS ALONE WOULD RUN AHEAD BY THE ENGINE'S QUEUE
            // DEPTH, SO SUBTRACT THE PENDING (LATENCY-COMPENSATED) AUDIO FROM THIS FRAME'S END.
            this.playedMs = Math.max(this.playedMs, framePtsMs + frameDurationMs);
            this.uploadedMs = framePtsMs + frameDurationMs;
            if (this.governed) this.soundMs = framePtsMs + frameDurationMs;
            else this.clock.update(this.at(framePtsMs + frameDurationMs - this.sfx.pendingMs()) / 1_000.0, this.epoch);
            didWork = true;
        }
        return didWork;
    }

    // DROPS WHAT THE ENGINE DID NOT PLAY YET
    private void quiet() {
        if (this.sfx != null) this.sfx.flush();
        this.soundMs = this.uploadedMs = NO_SOUND;
    }

    // KEEPS THE PLAYBACK WHERE THE CLOCK OF THE HOST IS, ONCE PER PASS OF THE LOOP AND WITHOUT ANY LOCK. IT DECIDES THE PAUSE OF ANY MEDIA AND THE TIME
    // OF THE ONES THAT SEEK: A JUMP PAST THE TOLERANCE IS A SEEK AND A SMALLER ONE MOVES THE CLOCK OF THE PLAYER
    private void followHost(final Pipeline decoder, final boolean drained) {
        final Host host = this.host();
        if (host != this.followed) {
            this.followed = host;
            this.correction = new Correction();
            this.aligned = false;
            if (host == null) {
                this.governed = this.outside = this.resting = false;
            }
        }
        if (host == null) {
            // A SESSION RUNS AT ANY SPEED AND A SOURCE MAY TURN OUT TO BE LIVE, WHERE NOTHING GOES BACK
            if (this.ownSpeed() < 0f && !this.canSeek()) this.unreverse();
            if (this.reversed && !this.canSeek()) this.switchRequest = true;
            this.rate(this.ownSpeed());
            this.pace(decoder, false);
            return;
        }
        final Reading reading = host.read();
        if (reading == null) return;

        final boolean held = reading.speed() == 0f;
        if (held != this.clock.pauseRequested()) this.hold(held);
        final long duration = this.duration();
        final boolean repeat = this.repeat();
        this.governed = this.canSeek() && duration > 0L;
        this.rate(!this.governed ? 1.0f : held ? (float) this.clock.speed() : reading.speed());
        if (!this.governed) {
            // IT MAY HAVE TURNED OUT LIVE MIDWAY: NOTHING IS MUTED NOR SKIPPED FOR A CLOCK IT NO LONGER FOLLOWS, AND WHAT PLAYED BACKWARDS OPENS AGAIN AT ITS EDGE
            this.outside = this.resting = false;
            this.pace(decoder, held);
            if (this.reversed && !this.canSeek()) this.switchRequest = true;
            return;
        }
        this.pace(decoder, held);

        // PAST THE END THE LAST PICTURE STAYS AND BEFORE THE START THE FIRST ONE, IN SILENCE
        final boolean outside = reading.outside(duration, repeat);
        if (outside != this.outside) this.quiet();
        this.outside = outside;
        final long local = this.clock.timeMs();
        final long last = Math.max(0L, duration - LAST_PICTURE_MS);
        final long target = reading.at(0L, duration, repeat);
        final long loop = repeat ? duration : 0L;
        final boolean backwards = this.clock.speed() < 0.0;
        final boolean pictures = this.gfx != null && decoder.video() && !decoder.videoTrack().cover();
        final boolean rests = held && outside && target > 0L && pictures && !backwards;
        if (rests && !this.resting) {
            // PLAYED TO ITS END IT ALREADY SHOWS THE LAST PICTURE
            this.aligned = true;
            if (this.settled && this.pictured && !decoder.videoComing() && decoder.videoFrames().empty()) return;
            this.resting = this.seekTo(target);
        }
        if (rests) return;
        if (this.resting) {
            this.resting = false;
            if (this.seekTo(target)) return;
        }
        final long frame = Math.max(1L, this.clock.frameDurationMs());
        // A RUN STARTS WHERE THE CLOCK ALREADY IS, AND A MEDIA PLAYED TO ITS END GOES BACK AS SOON AS THE CLOCK DOES. PAST THE END WHAT IS LEFT PLAYS OUT
        final long goal = !outside || backwards ? target : target > last && local >= last ? local : Math.min(last, target);
        if (!this.aligned) {
            this.aligned = true;
            if (Math.abs(circular(goal - local, loop)) > (held ? frame : this.tolerance()) && this.seekTo(goal)) return;
        }
        // WITH NO PICTURE LEFT, BEHIND THE LAST ONE THERE IS NOTHING TO SHOW, WHATEVER THE SOUND STILL HOLDS. SOUND ALONE IS WHERE IT IS HEARD
        final boolean lost = !repeat && (pictures ? !decoder.videoComing() && decoder.videoFrames().empty() && this.at(target) + EARLY_MS < this.pictureMs
                : drained && this.at(target) + SOUND_DRIFT_MS < (this.soundMs == NO_SOUND ? this.playedMs : this.soundMs - this.sfx.pendingMs()));
        if (!this.correction.correct(ahead -> outside ? goal : reading.at(ahead, duration, repeat), loop, !held && !outside, lost, !held ? 0L : outside ? 1L : frame)) return;
        if (this.settled && this.clock.status() == Status.PLAYING) this.clock.follow(Math.max(0L, local + circular(target - local, loop)) / 1_000.0);
    }

    // WHAT THE ENGINE CANNOT PLAY IS NOT DECODED, AND PAST THE SPEEDS A DECODER IS EXPECTED TO FOLLOW A LATE PICTURE LEAPS BETWEEN KEYFRAMES
    private void pace(final Pipeline decoder, final boolean held) {
        // PAST THE END THE CLOCK STANDS STILL, AND SOUND THAT COMES LATER THAN THE END WOULD WAIT FOR IT FOREVER
        decoder.mute(!this.silent ? Pipeline.NONE : this.over() ? Pipeline.END : this.clock.timeMs());
        this.rushed = !held && Math.abs(this.clock.speed()) > MAX_SOUND_SPEED;
        if (this.rushed) decoder.rush(this.clock.timeMs());
        else this.unrush(decoder);
    }

    // WHETHER A CLOCK OF THE HOST PAST THE END LEFT NOTHING TO HEAR
    private boolean over() { return this.outside && !this.reversed && this.clock.timeMs() >= this.duration(); }

    // WHICH WAY THE NEXT SEEK READS
    private boolean backward() { return this.resting || this.clock.speed() < 0.0; }

    // A TIME OF THE MEDIA AS THE FRAMES CARRY IT, OR BACK
    private long at(final long ms) { return this.reversed ? -ms : ms; }

    // BACK AT A SPEED THE DECODER FOLLOWS, A PICTURE THAT LEAPT HAS NO FRAMES UNTIL ITS NEXT KEYFRAME, SO IT READS AGAIN WHERE THE CLOCK IS
    private void unrush(final Pipeline decoder) {
        this.rushed = false;
        decoder.rush(Pipeline.NONE);
        // PAST THE END NO FRAME IS MISSED, AND A SEEK THERE WOULD FIND NO PICTURE
        if (decoder.leapt() && this.settled && this.canSeek() && !this.over()) this.requestClampedSeek(this.clock.timeMs(), true, false);
    }

    // RUNS THE CLOCK AND THE ENGINE AT A SPEED, WHICH GETS REVERSED SOUND WHEN IT IS NEGATIVE. AN ENGINE THAT CANNOT GOES QUIET, WHICH ONLY A CLOCK OF THE HOST
    // OR A SESSION ASKS FOR
    private void rate(final float speed) {
        if (this.clock.speed() != speed) this.clock.speed(speed);
        final float pitch = Math.abs(speed);
        final boolean silent = this.sfx != null && this.sfx.speed() != pitch && !(pitch <= MAX_SOUND_SPEED && this.sfx.speed(pitch));
        if (silent && !this.silent) this.quiet();
        this.silent = silent;
    }

    // LIFECYCLE (SUPERVISOR THREAD). paused LATCHES THE startPaused() INTENT; seekMs >= 0 IS THE POSITION A
    // RESTART FROM ENDED/STOPPED RESUMES AT (PAUSED), -1 STARTS FROM THE BEGINNING
    private void lifecycle(final boolean paused, final long seekMs) {
        final long started = System.nanoTime();
        long slowCount = 0;
        long slowWorstMs = 0;
        long slowAudioMs = 0;
        long slowVideoMs = 0;
        long slowFrameMs = 0;
        try {
            this.runSerial++;
            this.clock.reset();
            // A stop() THAT RACED THIS RESTART ALREADY MOVED THE FRESH CLOCK TO STOPPED: THE USER WINS
            if (!this.clock.transition(Status.LOADING)) return;
            // THE PAUSE INTENT AND THE RESTART POSITION LATCH INTO LOADING: THE DECODER OPENS AT THE POSITION AND THE LANDING
            // RESOLVES INTO PAUSED
            if (paused) this.clock.paused(true);
            if (seekMs >= 0) this.clock.requestSeek(seekMs, true, false);
            this.totalSkippedFrames = 0;
            this.totalRenderedFrames = 0;
            this.aligned = false;
            this.playedMs = this.pictureMs = Long.MIN_VALUE;
            this.resting = this.pictured = this.still = false;
            this.soundMs = NO_SOUND;
            double renderDebtSec = 0; // ADAPTIVE FRAME DROPPING: CONVERT+UPLOAD TIME OWED TO THE FRAME BUDGET
            this.switchRequest = false; // THE QUALITY AND AUDIO PICK ARE ALREADY THE LATEST; A STALE SWITCH WOULD REBUILD THE FRESH PIPELINE
            // BUFFERING DETECTION: SINCE WHEN A STREAM HAS NOTHING TO PLAY, SINCE WHEN THE PICTURE TRAILS ITS DECODER, THE LAST REBUFFER
            long starvedStartMs = 0;
            long behindStartMs = 0;
            long lastRebufferMs = Long.MIN_VALUE / 4; // "NEVER", FAR ENOUGH FROM ANY MONOTONIC STAMP
            long playMs = 0; // WHERE THE CLOCK LAST WAS ONCE LANDED, PLAYING OR PAUSED
            long landStamp = this.seekNanos; // THE SEEK WHOSE LANDING WAS ALREADY REPORTED
            this.hlsLiveSource = null;
            this.opened = false;
            this.fps = 0f;
            this.mediaDurationMs = NO_DURATION;

            // THE DECODER OPENS THE INPUT, STARTS THE CLOCK AND ITS DECODE THREADS; LOADING LEAVES ONCE IT OPENED OR FAILED
            if (!this.open()) return;

            // CONSUMPTION LOOP
            while (!Thread.currentThread().isInterrupted()) {
                Status current = this.clock.status();

                if (this.switchRequest) {
                    this.switchRequest = false;
                    this.switchSource();
                    if (this.clock.status() == Status.ERROR) break;
                    continue;
                }

                final Pipeline decoder = this.decoder;
                final FrameQueue<IFrame> videoFrames = decoder.videoFrames();
                final FrameQueue<Samples> audioFrames = decoder.audioFrames();
                final boolean videoOn = this.gfx != null && decoder.video();
                if (current == Status.PLAYING || current == Status.PAUSED || current == Status.BUFFERING) {
                    this.followHost(decoder, decoder.ended() && videoFrames.empty() && audioFrames.empty());
                    current = this.clock.status();
                }
                if (this.switchRequest) continue;
                // A CHANGE OF DIRECTION READS AGAIN FROM WHERE THE CLOCK IS, UNLESS A SEEK ALREADY DOES
                if (this.backward() != this.reversed && (current == Status.PLAYING || current == Status.PAUSED || current == Status.BUFFERING)) {
                    final PlaybackClock.Seek pending = this.clock.consumeSeek();
                    // ONE THAT DID NOT LAND YET STARTS FROM THE OTHER END
                    final long turnMs = pending != null ? pending.targetMs() : this.starting ? this.backward() ? this.duration() : 0L : this.clamp(this.clock.timeMs());
                    if (this.clock.requestSeek(turnMs, pending == null || pending.precise(), false)) {
                        this.seekTargetMs = turnMs;
                        this.seekNanos = System.nanoTime();
                    }
                }
                final boolean audioOn = this.sfx != null && decoder.audio() && !this.silent;
                if (nowMs() - this.warnedMs > PERF_CHECK_INTERVAL_MS) {
                    this.warnedMs = nowMs();
                    this.warnings.join(decoder.warnings());
                }
                if (this.settled && (current == Status.PLAYING || current == Status.PAUSED)) playMs = this.clock.timeMs();

                // SEEKS: A NEW GENERATION OF THE DECODER, OR ONLY A FLOOR WHEN A STEP OR A CATCH-UP STAYS INSIDE WHAT WAS ALREADY READ. THE
                // SOUND OF THE OLD POSITION STOPS AT ONCE AND NOTHING PLAYS UNTIL EVERY STREAM HAS A FRAME OF THE NEW ONE
                final PlaybackClock.Seek seek = this.clock.consumeSeek();
                if (seek != null) {
                    final boolean backward = this.backward();
                    final long ahead = this.at(seek.targetMs()) - this.at(playMs);
                    // THE STEP DROPS THE SOUND THE ENGINE HOLDS, WHICH ONLY A SEEK BRINGS BACK WHEN IT GOES PAST THE TARGET
                    final boolean heard = audioOn && this.uploadedMs != NO_SOUND && this.uploadedMs > this.at(seek.targetMs());
                    if (seek.ahead() && !heard && this.settled && backward == this.reversed && ahead > 0L && ahead <= CATCH_UP_MS && decoder.covers(seek.targetMs())) {
                        this.floorMs = this.at(seek.targetMs());
                        decoder.floor(this.generation, this.floorMs);
                    } else {
                        this.reversed = backward;
                        decoder.rest(this.resting);
                        this.generation = decoder.seek(seek.targetMs(), seek.precise(), backward);
                        this.floorMs = backward || seek.precise() ? this.at(seek.targetMs()) : Long.MIN_VALUE;
                    }
                    this.epoch = seek.epoch();
                    this.starting &= seek.targetMs() == (backward ? this.duration() : 0L);
                    this.settled = false;
                    this.fromStart = backward ? seek.targetMs() >= this.duration() : seek.targetMs() == 0;
                    this.cushionMs = 0;
                    this.guideMs = Long.MIN_VALUE;
                    this.playedMs = Long.MIN_VALUE;
                    this.pictureMs = this.at(seek.targetMs());
                    this.pictured = false;
                    this.quiet();
                    continue;
                }

                // BACKWARDS THE PICTURES COME IN PARTS, WHICH ONLY REACH A FAST CLOCK WHEN THEY ARE DECODED FROM WHERE IT IS
                if (this.reversed && this.settled && current == Status.PLAYING) decoder.floor(this.generation, this.at(this.clock.timeMs()));

                // PAUSED BY REQUEST AND LANDED, THE READERS PARK. A PAUSE THAT CAME BEFORE THE LANDING STILL READS UP TO ITS FRAMES
                decoder.hold(this.settled && this.clock.holding());

                // READ BEFORE THE HEADS: A DECODER PUSHES ITS LAST FRAMES BEFORE IT SAYS IT IS DONE, SO NONE OF THEM IS LEFT BEHIND
                final boolean ended = decoder.ended();

                // WHAT A SEEK OR THE FLOOR LEFT BEHIND NEVER PLAYS, NOR COUNTS AS SOMETHING TO PLAY
                FrameQueue.Slot<IFrame> videoHead;
                while ((videoHead = videoFrames.peek()) != null
                        && (videoHead.generation() != this.generation || videoHead.ptsMs() + videoHead.durationMs() <= this.floorMs)) {
                    if (videoHead.generation() == this.generation) this.totalSkippedFrames++;
                    videoFrames.next();
                }
                FrameQueue.Slot<Samples> audioHead;
                while ((audioHead = audioFrames.peek()) != null
                        && (audioHead.generation() != this.generation || audioHead.ptsMs() + audioHead.durationMs() <= this.floorMs))
                    audioFrames.next();

                // SOUND THE ENGINE CANNOT PLAY AT THIS SPEED WAITS FOR NOBODY
                if (this.silent) audioHead = null;

                if (ended && videoHead == null && audioHead == null) {
                    // A VIDEO STREAM THAT DRAINED WITHOUT DECODING A FRAME IS A DECODE FAILURE, E.G. AN AV1 STREAM THE SELECTED DECODER
                    // CANNOT HANDLE: ENDED WOULD LOOK LIKE AN INSTANT 0-LENGTH PLAYBACK AND repeat() WOULD RETRY IT FOREVER
                    if (decoder.video() && decoder.videoDecoded() == 0) {
                        LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_NO_FRAMES_LOG) + "Failed to decode video for {} due to no frames emitted, failing instead of reporting ENDED", decoder.uri());
                        this.exception(new IOException(DataTool.errCode(WaterMedia.ERR_FFPLAYER_NO_FRAMES) + "Failed to decode video due to no frames emitted, the stream is unsupported or broken"));
                        this.publishTransition(Status.ERROR);
                        break;
                    }
                    // A CLOCK OF THE HOST NEVER ENDS THE MEDIA: THE LAST PICTURE STAYS UNTIL IT GOES BACK (SEE followHost)
                    if (this.governed && this.settled && !this.repeat()) {
                        this.clock.awaitChange(HOST_POLL_MS);
                        continue;
                    }
                    // A STILL (ONE VIDEO FRAME, NO AUDIO) BEHAVES LIKE THE IMAGE PLAYER'S: SHOWN UNTIL displayTime
                    // ENDS IT, FOREVER WHEN UNTIMED, NEVER LOOPED (REPLAYING THE PIPELINE FOR THE SAME PIXELS BUYS NOTHING)
                    if (decoder.video() && !decoder.audio() && decoder.videoDecoded() <= 1 && this.fromStart) this.still = true;
                    if (decoder.video() && !decoder.audio() && (this.still || decoder.videoDecoded() <= 1)) {
                        // A STILL HAS NOTHING BEFORE IT, AND ITS TIME ON SCREEN ONLY COUNTS FORWARD
                        if (this.reversed) {
                            this.unreverse();
                            this.clock.speed(1.0);
                            this.clock.requestSeek(0L, true, false);
                            continue;
                        }
                        this.hlsLiveSource = false; // A FULLY DRAINED FINITE SOURCE IS NEVER LIVE
                        final long shown = this.displayTimeMs;
                        if (shown > 0) {
                            this.mediaDurationMs = shown; // THE TIMED STILL EXPOSES ITS DISPLAY WINDOW AS DURATION
                            if (this.clock.timeMs() >= shown) {
                                this.publishTransition(Status.ENDED);
                                break;
                            }
                        }
                        this.clock.awaitChange(shown > 0 ? MathUtil.clamp(shown - this.clock.timeMs(), 1L, 500L) : 500L);
                        continue;
                    }
                    // BACKWARDS IT REPEATS FROM THE END, WHICH NOBODY KNOWS WITHOUT A DURATION
                    if (this.repeat() && (!this.reversed || this.duration() > 0L)) {
                        // ALL DATA CONSUMED: SEEK TO THE BEGINNING, OR TO THE END BACKWARDS, AFTER THE FULL DRAIN, NOT AT THE END OF THE INPUT, SO NO PACKET IS LOST.
                        // THE SEEK FLUSHES THE ENGINE, SO IT WAITS UNTIL THE LAST SOUND WAS HEARD
                        if (audioOn && this.sfx.pendingMs() > TAIL_MS) {
                            this.clock.awaitChange(TAIL_MS);
                            continue;
                        }
                        this.clock.requestSeek(this.reversed ? this.duration() : 0L, false, false);
                        continue;
                    }
                    this.publishTransition(Status.ENDED);
                    break;
                }

                if (current == Status.BUFFERING && decoder.demuxDied()) {
                    LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_DEMUX_DEAD_LOG) + "Failed to keep buffering due to a dead demux thread, setting ERROR");
                    this.exception(new IOException(DataTool.errCode(WaterMedia.ERR_FFPLAYER_DEMUX_DEAD) + "Failed to keep buffering due to a dead demux thread"));
                    this.publishTransition(Status.ERROR);
                    break;
                }

                if (current == Status.PAUSED && this.settled) {
                    // KEEP THE ENGINE PAUSED EVEN WHEN PAUSED WAS REACHED BY A LANDING AND NOT THROUGH pause(true)
                    if (this.sfx != null) this.sfx.pause();
                    this.clock.awaitChange(this.followed != null ? HOST_POLL_MS : 50);
                    continue;
                }

                // STOPPED, ERROR AND EVERY OTHER STATUS LEFT HERE END THE LOOP
                if (current != Status.PLAYING && current != Status.BUFFERING && current != Status.PAUSED) break;
                // A CLOCK THAT RUNS WITHOUT A LANDING HAS NO FRAMES UNDER IT: IT BUFFERS UNTIL IT DOES
                if (current == Status.PLAYING && !this.settled) {
                    this.clock.transition(Status.BUFFERING);
                    continue;
                }

                // LANDING: A START, A SEEK OR A REBUFFER ENDS WHEN EVERY STREAM THAT STILL DELIVERS HAS A FRAME, AND THE CLOCK STARTS
                // WHERE THE LAST OF THEM STARTS, SO SOUND AND PICTURE COME BACK TOGETHER
                boolean landing = false;
                long landMs = 0;
                long landVideoMs = -1;
                long landAudioMs = -1;
                if (!this.settled) {
                    // THE FOLLOWER SAYS WHERE THE SESSION IS WHILE ITS SEEK FLIES: THE LANDING GOES THERE, NOT WHERE THE SEEK WAS SENT
                    // TODO: A DECODER SLOWER THAN THE SESSION NEVER GETS THERE AND THE PLAYER BUFFERS FOREVER, WHERE LEAPING BETWEEN KEYFRAMES WOULD SHOW SOMETHING
                    final long guide = this.guideMs == Long.MIN_VALUE ? Long.MIN_VALUE : this.at(this.guideMs);
                    if (guide > this.floorMs && guide >= this.at(this.seekTargetMs) && guide - this.at(this.seekTargetMs) <= GUIDE_RANGE_MS) {
                        this.floorMs = guide;
                        decoder.floor(this.generation, guide);
                        continue;
                    }
                    // A REBUFFER ALSO WAITS FOR ITS CUSHION OF QUEUED MEDIA
                    if (videoOn && decoder.videoComing() && (videoHead == null || !decoder.videoHolds(this.cushionMs))
                            || audioOn && decoder.audioComing() && (audioHead == null || !decoder.audioHolds(this.cushionMs))) {
                        Thread.sleep(1);
                        continue;
                    }
                    // WHAT A STREAM HAS BEFORE THE START OF THE OTHER IS DROPPED, HERE AND IN ITS DECODER, AND THE WAIT GOES ON. THE SOUND A
                    // REBUFFER LEFT IN THE ENGINE PLAYS FIRST, SO THE SOUND STARTS WHERE IT IS AUDIBLE (A SEEK FLUSHED THE ENGINE)
                    final long videoStart = videoHead != null ? videoHead.ptsMs() : Long.MIN_VALUE;
                    final long audioStart = audioHead != null ? audioHead.ptsMs() - (audioOn ? this.sfx.pendingMs() : 0L) : Long.MIN_VALUE;
                    // FROM THE BEGINNING NOTHING IS DROPPED: A STREAM THAT STARTS LATE (A DELAYED AUDIO TRACK) JOINS WHEN IT STARTS, AND
                    // THE CLOCK NEVER STARTS BEFORE 0 FOR THE PRE-ROLL OF A CODEC
                    long start = this.fromStart && videoHead != null && audioHead != null ? Math.max(this.at(this.reversed ? this.duration() : 0L), Math.min(videoStart, audioStart)) : Math.max(videoStart, audioStart);
                    // NOR IS IT WHEN ONE STARTS LONG AFTER THE OTHER, AS A TRACK THAT ENDS EARLIER DOES BACKWARDS: IT JOINS WHEN THE CLOCK GETS THERE
                    if (videoHead != null && audioHead != null && Math.abs(videoStart - audioStart) > JOIN_MS) start = Math.max(this.floorMs, Math.min(videoStart, audioStart));
                    // BACKWARDS A PICTURE BEGINS WHERE IT ENDS IN THE MEDIA, PAST THE TARGET. PAUSED IT STAYS WHERE IT BEGINS THERE, AS FORWARD,
                    // BUT FOR A CLOCK PAST THE END, WHICH STAYS THERE
                    if (this.reversed && this.floorMs != Long.MIN_VALUE) start = this.resting ? this.floorMs : Math.max(start, this.floorMs);
                    if (this.reversed && videoHead != null && this.clock.pauseRequested() && !this.resting) start = Math.max(start, videoHead.ptsMs() + videoHead.durationMs() - 1L);
                    if (videoHead != null && videoHead.ptsMs() + videoHead.durationMs() <= start || audioHead != null && audioHead.ptsMs() + audioHead.durationMs() <= start) {
                        this.floorMs = start;
                        decoder.floor(this.generation, start);
                        continue;
                    }
                    landing = true;
                    landMs = start != Long.MIN_VALUE ? this.at(start) : this.clock.timeMs();
                    if (videoHead != null) landVideoMs = this.at(videoHead.ptsMs());
                    if (audioHead != null) landAudioMs = this.at(audioHead.ptsMs());
                }

                boolean didWork = false;

                // PLAYBACK RATE MONITOR
                final long nowMs = nowMs();
                if (current == Status.PLAYING && nowMs - this.perfLastCheckMs > PERF_CHECK_INTERVAL_MS && this.perfLastClockMs > 0) {
                    final long wallElapsed = nowMs - this.perfLastCheckMs;
                    final long clockElapsed = this.clock.timeMs() - this.perfLastClockMs;
                    final double speed = this.clock.speed();
                    // THE CLOCK ADVANCES AT speed TIMES WALL TIME BY DESIGN, SO THE DEVIATION IS MEASURED AGAINST THAT;
                    // A SPEED CHANGE INSIDE THE WINDOW MAKES THE SAMPLE MEANINGLESS, SO IT IS SKIPPED
                    final double rate = clockElapsed / (wallElapsed * speed);
                    if (!this.rateWarned && speed == this.perfLastSpeed && (rate < PERF_RATE_WARN_THRESHOLD || rate > (2.0 - PERF_RATE_WARN_THRESHOLD))) {
                        this.rateWarned = true;
                        LOGGER.warn(IT, "Playback rate {} (clock {}ms over {}ms at {}x, vQ={}, aQ={}, aUploads={}, vRenders={})",
                                String.format("%.3f", rate), clockElapsed, wallElapsed, speed,
                                videoFrames.remaining(), audioFrames.remaining(), this.perfAudioUploads, this.perfVideoRenders);
                    }
                    this.perfAudioUploads = 0;
                    this.perfVideoRenders = 0;
                    this.perfLastCheckMs = nowMs;
                    this.perfLastClockMs = this.clock.timeMs();
                    this.perfLastSpeed = speed;
                } else if (this.perfLastCheckMs == 0 || current != Status.PLAYING) {
                    this.perfLastCheckMs = nowMs;
                    this.perfLastClockMs = this.clock.timeMs();
                    this.perfLastSpeed = this.clock.speed();
                    this.perfAudioUploads = 0;
                    this.perfVideoRenders = 0;
                }

                final long iterStart = System.nanoTime();

                // AUDIO: FILL THE ENGINE QUEUE EAGERLY (SEE drainAudio). NOTHING SOUNDS BEFORE THE LANDING
                if (!landing) didWork |= this.drainAudio(decoder);
                final long afterAudio = System.nanoTime();

                // VIDEO: ONE FRAME PER ITERATION (INLINED POLL: A/V SYNC, ADAPTIVE DROP, THEN
                // UPLOAD VIA NATIVE PLANES OR sws_scale). A SECOND CONSUMER ON THIS QUEUE WOULD RACE.
                if (videoOn) {
                    while (true) {
                        final FrameQueue.Slot<IFrame> slot = videoFrames.peek();
                        if (slot == null) break;

                        // LEFT BEHIND BY A SEEK, OR ENDS BEFORE THE FLOOR
                        if (slot.generation() != this.generation || slot.ptsMs() + slot.durationMs() <= this.floorMs) {
                            videoFrames.next();
                            continue;
                        }

                        // A/V SYNC, BYPASSED BY THE LANDING: ITS FRAME IS THE ONE THE CLOCK IS ABOUT TO START ON, AND IT GOES UP EVEN
                        // WHEN THE LANDING RESOLVES INTO PAUSED, SO A SEEK ON A PAUSED PLAYER SHOWS ITS TARGET
                        final double clockSec = this.reversed ? -this.clock.time() : this.clock.time();
                        final double frameSec = slot.ptsMs() / 1_000.0;
                        final double diff = frameSec - clockSec;

                        if (!landing && diff > AV_SYNC_TOO_EARLY_SEC) break;
                        // A PICTURE THAT LASTS UNTIL AFTER THE CLOCK, WITH NONE DUE BEHIND IT, IS THE ONE TO SHOW HOWEVER LATE IT CAME: WHAT A SLOW DECODER
                        // SKIPS MAKES EACH ONE LAST LONGER
                        final FrameQueue.Slot<IFrame> following = videoFrames.peekNext();
                        final boolean covers = diff < 0 && (slot.ptsMs() + slot.durationMs()) / 1_000.0 > clockSec && (following == null || following.ptsMs() / 1_000.0 > clockSec);
                        // PAST THE END THE LAST PICTURE IS SHOWN HOWEVER LATE IT IS, AND SO IS THE NEWEST ONE BEHIND A CLOCK TOO FAST TO FOLLOW
                        if (!landing && (this.outside || this.rushed) && diff < 0) {
                            if (videoFrames.peekNext() != null) {
                                videoFrames.next();
                                this.totalSkippedFrames++;
                                continue;
                            }
                            if (this.outside && !decoder.ended()) break;
                        } else if (!landing && !covers && diff < -(this.clock.skipThresholdMs() / 1_000.0)) {
                            // LATE: THE DECODER DROPS WHAT PLAYS BEFORE THE CLOCK ITSELF, BEFORE IT LEAVES THE GPU OR TAKES A SLOT, INSTEAD
                            // OF HANDING EVERY LATE FRAME OVER TO BE SKIPPED HERE
                            this.floorMs = Math.max(this.floorMs, (long) (clockSec * 1_000.0));
                            decoder.floor(this.generation, this.floorMs);
                            videoFrames.next();
                            this.totalSkippedFrames++;
                            continue;
                        }

                        // ADAPTIVE FRAME DROP
                        final double frameDurSec = this.clock.frameDurationSec();
                        if (!landing && renderDebtSec >= frameDurSec) {
                            final FrameQueue.Slot<IFrame> nextSlot = videoFrames.peekNext();
                            if (nextSlot != null) {
                                renderDebtSec -= frameDurSec;
                                videoFrames.next();
                                this.totalSkippedFrames++;
                                continue;
                            }
                        }

                        // A FRAME THAT CANNOT BE SHOWN COUNTS AS SKIPPED: IT WAS DECODED, SO THE ZERO-FRAME → ERROR CHECK MUST NOT TAKE IT FOR A DEAD DECODER
                        final long workStart = System.nanoTime();
                        final boolean shown = this.present(slot.frame());
                        if (!shown) this.totalSkippedFrames++;

                        // TRACK RENDER DEBT (CONVERT+UPLOAD TIME VS FRAME BUDGET)
                        final double workSec = (System.nanoTime() - workStart) / 1_000_000_000.0;
                        if (workSec > frameDurSec) renderDebtSec += (workSec - frameDurSec);
                        else renderDebtSec = Math.max(0, renderDebtSec - (frameDurSec - workSec));

                        this.playedMs = Math.max(this.playedMs, slot.ptsMs() + slot.durationMs());
                        this.pictureMs = slot.ptsMs();
                        this.pictured = true;
                        // CONSUME (frameSec ALREADY HOLDS THE TIMING; THE FRAME GOES BACK TO ITS POOL)
                        videoFrames.next();
                        if (shown) {
                            this.totalRenderedFrames++;
                            this.perfVideoRenders++;
                        }

                        // CLOCK UPDATE: THE PICTURE DRIVES THE CLOCK ONLY WITHOUT SOUND
                        if (!audioOn && !landing && !covers && !this.governed) this.clock.update(this.reversed ? -frameSec : frameSec, this.epoch);

                        didWork = true;
                        break;
                    }
                }
                final long afterVideo = System.nanoTime();

                if (landing) {
                    // A LANDING A NEWER SEEK BEAT IS LEFT FOR THE NEXT PASS TO SERVE. THE STAMP IS READ FIRST: A SEEK STAMPED AFTER THE
                    // LANDING NEVER TAKES ITS REPORT, AND ONE STAMPED BEFORE ALREADY MOVED THE EPOCH, SO THE LANDING FAILS
                    final long stamp = this.seekNanos;
                    final long target = this.seekTargetMs;
                    if (this.clock.land(landMs / 1_000.0, this.epoch)) {
                        this.settled = true;
                        this.starting = false;
                        playMs = landMs; // THE NEXT PASS MAY ASK FOR ANOTHER SEEK BEFORE IT READS THE CLOCK
                        starvedStartMs = 0;
                        behindStartMs = 0;
                        // THE LANDING MOVED THE CLOCK, SO THE RATE WINDOW STARTS THERE
                        this.perfLastCheckMs = nowMs();
                        this.perfLastClockMs = landMs;
                        if (audioOn && !this.outside && !this.clock.pauseRequested()) this.sfx.play();
                        // WHERE EACH STREAM STARTED AGAINST THE TARGET, AND HOW LONG THE SEEK TOOK TO GET THERE
                        if (stamp != landStamp) {
                            landStamp = stamp;
                            LOGGER.debug(IT, "Seek to {}ms landed at {}ms after {}ms (picture at {}ms, sound at {}ms, -1 without one)",
                                    target, landMs, (System.nanoTime() - stamp) / 1_000_000L, landVideoMs, landAudioMs);
                        }
                    }
                    continue;
                }

                // AUDIO AGAIN AFTER VIDEO (REFILL WHAT THE ENGINE CONSUMED DURING VIDEO UPLOAD)
                didWork |= this.drainAudio(decoder);
                final long afterWork = System.nanoTime();

                // PERFORMANCE MONITOR
                final long audioMs = (afterAudio - iterStart + afterWork - afterVideo) / 1_000_000;
                final long videoMs = (afterVideo - afterAudio) / 1_000_000;
                final long totalMs = (afterWork - iterStart) / 1_000_000;
                if (totalMs > this.clock.frameDurationMs() && didWork) {
                    slowCount++;
                    if (totalMs > slowWorstMs) {
                        slowWorstMs = totalMs;
                        slowAudioMs = audioMs;
                        slowVideoMs = videoMs;
                        slowFrameMs = this.clock.frameDurationMs();
                    }
                }

                // BUFFERING, DECIDED BY THE STREAM THAT HAS THE LEAST. A STREAM WITH NOTHING TO PLAY NOR TO DECODE WHILE MORE IS DUE WAITS
                // FOR THE NETWORK, AND A PICTURE WITH PACKETS BUT NO FRAME TRAILS ITS DECODER. EITHER WAY BOTH STREAMS WAIT, SO THE SOUND
                // NEVER RUNS ON OVER A FROZEN PICTURE, AND NEVER THROUGH A SEEK: THE PIPELINE STILL READS
                final long checkMs = nowMs();
                final boolean starved = videoOn && videoFrames.empty() && decoder.videoBuffered() == 0 && decoder.videoComing()
                        || audioOn && audioFrames.empty() && decoder.audioBuffered() == 0 && decoder.audioComing();
                final boolean behind = videoOn && videoFrames.empty() && decoder.videoBuffered() > 0;
                starvedStartMs = !starved ? 0 : starvedStartMs == 0 ? checkMs : starvedStartMs;
                behindStartMs = !behind ? 0 : behindStartMs == 0 ? checkMs : behindStartMs;
                if (starved && checkMs - starvedStartMs > STARVED_MS || behind && checkMs - behindStartMs > BEHIND_MS) {
                    if (starved && !this.starvationWarned) LOGGER.warn(IT, "Starvation: BUFFERING (clock={}ms)", this.clock.timeMs());
                    if (!starved && !this.behindWarned) LOGGER.warn(IT, "The picture fell {}ms behind its decoder: BUFFERING (clock={}ms)", BEHIND_MS, this.clock.timeMs());
                    this.starvationWarned |= starved;
                    this.behindWarned |= !starved;
                    // A STARVED STREAM COMES BACK WITH A CUSHION, TWICE AS LARGE WHEN IT STARVED AGAIN SOON. A PICTURE THAT TRAILS COMES
                    // BACK AS SOON AS IT REACHES THE CLOCK, WHICH STAYS WHERE IT STOPPED
                    this.cushionMs = !starved ? 0 : checkMs - lastRebufferMs < CUSHION_WINDOW_MS ? CUSHION_MS * 2 : CUSHION_MS;
                    lastRebufferMs = checkMs;
                    starvedStartMs = 0;
                    behindStartMs = 0;
                    if (this.clock.transition(Status.BUFFERING)) {
                        this.settled = false;
                        this.fromStart = false;
                        this.floorMs = Math.max(this.floorMs, this.at(this.clock.timeMs()));
                        decoder.floor(this.generation, this.floorMs);
                        if (this.sfx != null) this.sfx.pause();
                    }
                    continue;
                }

                if (!didWork) Thread.sleep(1);
            }

            LOGGER.debug(IT, "Consumption loop exited (R: {}, S: {}, clock: {}ms, status: {})",
                    this.totalRenderedFrames, this.totalSkippedFrames, this.clock.timeMs(), this.clock.status());

            this.stopDecoder();

            // AN INTERRUPTED EXIT (stop()/RESTART RACING THE LOOP) MUST STILL LAND ON A TERMINAL STATE: LEAVING
            // PLAYING/BUFFERING BEHIND WOULD REPORT A LIVE STATUS, AND A stop() DURING THE ENDED TEARDOWN MUST WIN
            final Status finalStatus = this.clock.status();
            final boolean interrupted = Thread.currentThread().isInterrupted();
            if (finalStatus != Status.ERROR && finalStatus != Status.STOPPED && (finalStatus != Status.ENDED || interrupted))
                this.publishTransition(interrupted ? Status.STOPPED : Status.ENDED);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            this.stopDecoder();
            this.publishTransition(Status.STOPPED);
        } catch (final Throwable e) {
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_LIFECYCLE) + "Failed to run the lifecycle for URI {}", this.source.uri(this.quality), e);
            this.exception(e);
            this.stopDecoder();
            this.publishTransition(Status.ERROR);
        } finally {
            if (slowCount > 0)
                LOGGER.warn(IT, SLOW_REPORT, slowCount, (System.nanoTime() - started) / 1_000_000, slowWorstMs, slowAudioMs, slowVideoMs, slowFrameMs);
            // THE FIELD KEEPS THE DECODER UNTIL ITS THREADS ARE JOINED, SO release() STILL REJECTS A LISTENER RUNNING ON ONE OF THEM
            final Pipeline decoder = this.decoder;
            if (decoder != null) decoder.close();
            this.decoder = null;
            this.cleanup();
        }
    }

    // OPENS THE DECODER OF THE CURRENT QUALITY AND AUDIO: THE HOST'S PICK, WHOSE LANGUAGE FINDS ITS STREAM AGAIN WHEN THE INDEX
    // MOVED, ELSE THE DECODER'S CHOICE BY THE PREFERRED LANGUAGE AMONG THE SEPARATE TRACKS, OR THE MAIN INPUT'S STREAMS WITHOUT ANY
    // IT COMES BACK ONCE THE SOURCE OPENED, OR false WHEN IT FAILED
    private boolean open() throws InterruptedException {
        final URI uri = this.source.uri(this.quality);
        super.quality(this.source.qualityOf(uri));
        LOGGER.debug(IT, "Resolved quality {}", this.quality);
        final AudioTrack pick = this.audioPick;
        final Pipeline.AudioChoice audio = this.sfx == null ? null : pick == null
                ? new Pipeline.AudioChoice(this.source.audioTracks(), Pipeline.AudioChoice.AUTO, -1, this.audioLanguage())
                : new Pipeline.AudioChoice(this.source.audioTracks(), pick.track(), pick.stream(), pick.lang() != null ? pick.lang() : this.audioLanguage());
        final Pipeline decoder = new Pipeline(this.group, uri, this.source.headers(), this.gfx != null, audio, this.callbacks);
        // THE POSITION ASKED FOR SO FAR IS WHERE THE DECODER OPENS, SO IT NEVER READS FROM THE BEGINNING FIRST. A SEEK THAT COMES
        // WHILE IT OPENS STAYS PENDING FOR THE CONSUMPTION LOOP
        final PlaybackClock.Seek initial = this.clock.consumeSeek();
        // BACKWARDS A RUN STARTS FROM THE END, WHICH ONLY THE OPEN FINDS
        final boolean backward = this.backward();
        decoder.rest(this.resting);
        this.pictured = false;
        this.generation = initial == null && !backward ? decoder.generation() : decoder.seek(initial == null ? Pipeline.END : initial.targetMs(), initial == null || initial.precise(), backward);
        this.epoch = initial == null ? this.clock.epoch() : initial.epoch();
        this.settled = false;
        this.cushionMs = 0;
        this.guideMs = Long.MIN_VALUE;
        this.decoder = decoder; // PUBLISHED BEFORE IT RUNS, SO abort() ALWAYS REACHES ITS NATIVE I/O
        decoder.start();
        if (this.clock.awaitNotStatus(Status.LOADING, 0) == Status.ERROR) return false;
        // THE OPEN TURNS A RUN FORWARD WHEN THE SOURCE CANNOT GO BACK
        this.reversed = decoder.backward();
        this.floorMs = initial != null && (this.reversed || initial.precise()) ? this.at(initial.targetMs()) : Long.MIN_VALUE;
        this.starting = initial == null;
        this.fromStart = initial == null || (this.reversed ? initial.targetMs() >= this.duration() : initial.targetMs() == 0);
        return true;
    }

    // JOINS THE DECODER'S THREADS BEFORE THE RUN PUBLISHES ITS LAST STATUS
    private void stopDecoder() {
        final Pipeline decoder = this.decoder;
        if (decoder == null) return;
        decoder.stop();
        this.warnings.join(decoder.warnings());
    }

    // SOURCE SWITCH (QUALITY OR AUDIO TRACK): A NEW DECODER RESUMES WHERE THE OLD ONE WAS; LIVE STREAMS START AT THE LIVE EDGE
    // INSTEAD, WHERE A SEEK FAILS AND FEEDS BACK
    private void switchSource() throws InterruptedException {
        final long currentMs = this.time();
        final boolean live = this.live();

        LOGGER.info(IT, "Switching to quality {} and audio {} at {}ms (live={})", this.quality, this.audioPick, currentMs, live);

        // THE OLD DECODER STAYS IN THE FIELD UNTIL open() REPLACES IT, AS IN THE LIFECYCLE'S TEARDOWN
        this.clock.transition(Status.BUFFERING);
        final Pipeline old = this.decoder;
        if (old != null) old.close();
        this.cleanup();

        this.totalSkippedFrames = 0;
        this.totalRenderedFrames = 0;
        this.quiet();

        // A PAUSE OR RESUME THAT RACED THE TEARDOWN STILL RELOADS, ONLY A TERMINAL STATUS ENDS THE SWITCH. THE PAUSE INTENT STAYS
        // LATCHED, SO THE LANDING AT THE NEW QUALITY RESOLVES INTO PAUSED WHEN IT WAS
        if (!this.clock.reload()) return;
        if (!live) this.clock.requestSeek(currentMs, true, false);
        if (!this.open()) return;

        LOGGER.info(IT, "Switched to quality {} and audio {}", this.quality, this.audioTrack);
    }

    // FREES THE CONVERSION AND UPLOAD STATE OF A RUN; THE DECODER FREES ITS OWN
    private void cleanup() {
        if (this.scaler != null) this.scaler.close();
        this.scaler = null;
        if (this.keeper != null) this.keeper.close(); // ITS DECODER THREAD IS GONE
        this.keeper = null;
        if (this.resampler != null) this.resampler.close();
        this.resampler = null;
        this.resampled = null;

        // FREE THE PLANE POOL ON EVERY TEARDOWN SO A STOPPED-BUT-KEPT PLAYER RETAINS NO FRAME MEMORY (UP TO 4 FRAME SETS); SAFE
        // FOR VULKAN, WHOSE release(buffer) DROPS EACH HOST IMPORT (DRAINING GPU READS) FIRST. release() REPEATS IT IDEMPOTENTLY
        this.freePlanePool();
        this.lastFormat = null;
        this.lastColor = null;
        this.uploadRefused = false;
        this.lastBitsPerComponent = 0;

        this.opened = false;
        this.fps = 0f;
    }

    // AN UNSTARTED PIPELINE THREAD OF THIS PLAYER'S GROUP, SO A CALLER CAN PUBLISH IT IN ITS FIELD BEFORE IT RUNS
    private Thread thread(final String role, final Runnable task) {
        final Thread thread = THREADS.newThread(task);
        thread.setName(this.group + "-" + role);
        return thread;
    }

    // NESTED TYPES
    // WHERE THE PLANES OF A PICTURE ARE IN RAM, WHOSE ROWS START strides APART
    private record Planes(PixelFormat format, int bits, int width, int height, long[] addresses, int[] strides) {}

    // THE PLAYER SIDE OF THE PIPELINE: THE NETWORK CACHE, THE VULKAN ENGINE'S DEVICE, THE AUDIO ENGINE'S FORMAT AND THE OPEN
    // AND FAILURE REPORTS. EVERY CALL RUNS ON ITS DEMUX THREAD
    private final class Callbacks implements Pipeline.Host {
        @Override
        public Path cached(final URI uri) throws IOException {
            // PLAYLISTS ARE NEVER CACHED BY EXTENSION (THE CACHE ALSO REJECTS THEM BY CONTENT TYPE, BUT ONLY
            // AFTER DOWNLOADING); THE SCHEME AND CONFIG GATES LIVE INSIDE NetworkCache.readFile
            final String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
            if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return null;
            final NetworkCache.CachedFile cached = NetworkCache.readFile(
                    uri,
                    FFMediaPlayer.this.source.headers(),
                    "video/*,audio/*,application/octet-stream,*/*",
                    DataTool.megabytes(Math.max(1L, WaterMediaConfig.codecs.ffmpeg.cacheMaxResponse)),
                    WaterMediaConfig.codecs.ffmpeg.cache);
            if (cached == null) return null;
            LOGGER.debug(IT, "{} FFMediaPlayer cache entry for {}", cached.cached() ? "Using" : "Stored", uri);
            return cached.path();
        }

        @Override
        public FFDecoder.Device vulkan(final int codecId) {
            if (!(FFMediaPlayer.this.gfx instanceof final VKEngine vk)) return null;
            final AVBufferRef device = vk.hwDevice(codecId);
            return device == null ? null : new FFDecoder.Device(device, vk.placebo());
        }

        @Override
        public Pipeline.Pcm audio(final SampleType type, final int channels, final int rate) {
            final SFXEngine sfx = FFMediaPlayer.this.sfx;
            // CHANNELS: THE EXACT COUNT WHEN SUPPORTED, ELSE THE CLOSEST; AN UNKNOWN LAYOUT (0 CHANNELS) NEGOTIATES AS THE
            // STEREO THE DECODER DEFAULTS IT TO. TYPE: KEPT WHEN SUPPORTED THERE, ELSE S16, ELSE THE ENGINE'S FIRST
            final SFXEngine.ChannelSupport exact = sfx.channelSupport(channels);
            final SFXEngine.ChannelSupport entry = exact != null ? exact : sfx.closestChannelSupport(channels > 0 ? channels : 2);
            if (entry == null) {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SFX_EMPTY_TABLE) + "Failed to pick the audio format due to an empty channel-support table in the SFX engine");
                return null;
            }
            final SampleType out = entry.supports(type) ? type : entry.supports(SampleType.S16) ? SampleType.S16
                    : Arrays.stream(sfx.supportedTypes()).filter(entry::supports).findFirst().orElse(null);
            if (out == null) {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SFX_NO_TYPES) + "Failed to pick the audio format due to no supported types in the SFX engine for {} channels", entry.channels());
                return null;
            }
            if (!sfx.format(out, entry.channels(), rate)) {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SFX_REJECTED) + "Failed to set the audio format, the SFX engine rejected it: type={}, ch={}, rate={}", out, entry.channels(), rate);
                return null;
            }
            return new Pipeline.Pcm(out, entry.channels());
        }

        @Override
        public FramePool.Kept keep(final IFrame source, final FramePool pool) throws IOException {
            final FFMediaPlayer player = FFMediaPlayer.this;
            FFFrame fetched = null;
            try {
                final IFrame frame = source instanceof final VkFrame gpu ? fetched = gpu.fetch() : source;
                if (!(frame instanceof final FFFrame picture)) {
                    // A REGISTERED DECODER'S KEEPS ITS SIZE AND IS SCALED WHEN IT SHOWS
                    final Frame plain = frame.download();
                    final ByteBuffer pixels = pool.take(Math.toIntExact(plain.format().frameBytes(plain.width(), plain.height(), plain.bits()))).order(plain.pixels().order());
                    pixels.put(0, plain.pixels(), plain.pixels().position(), pixels.capacity());
                    return new FramePool.Kept(pool, new Frame(pixels, plain.width(), plain.height(), plain.format(), plain.bits(), plain.color(), plain.timeMs(), plain.durationMs()));
                }
                if (player.keeper == null) player.keeper = new Scaler();
                final Planes ready = player.planes(picture, player.keeper, player.gfx.supports(picture.format(), picture.bits()),
                        scaled(picture.width(), player.scaleWidth, player.lod.percent()), scaled(picture.height(), player.scaleHeight, player.lod.percent()));
                if (ready == null) return null;
                final PixelFormat format = ready.format();
                final ByteBuffer pixels = pool.take(Math.toIntExact(format.frameBytes(ready.width(), ready.height(), ready.bits())));
                long into = MemoryUtil.memAddress(pixels);
                for (int i = 0; i < ready.addresses().length; i++) {
                    final int row = format.planeWidth(i, ready.width()) * format.texelBytes(i, ready.bits());
                    final int rows = format.planeHeight(i, ready.height());
                    final int stride = ready.strides()[i];
                    if (stride == row) MemoryUtil.memCopy(ready.addresses()[i], into, (long) row * rows);
                    else for (int y = 0; y < rows; y++) MemoryUtil.memCopy(ready.addresses()[i] + (long) y * stride, into + (long) y * row, row);
                    into += (long) row * rows;
                }
                return new FramePool.Kept(pool, new Frame(pixels, ready.width(), ready.height(), format, ready.bits(), picture.color(), picture.timeMs(), picture.durationMs()));
            } finally {
                if (fetched != null) fetched.close();
            }
        }

        @Override
        public void opened(final Pipeline decoder) {
            final FFMediaPlayer player = FFMediaPlayer.this;
            player.mediaDurationMs = decoder.durationMs();
            if (decoder.hls()) {
                // ASYNC ON PURPOSE: THE PROBE COSTS 1-2 HTTP ROUNDTRIPS AND ONLY REFINES live(), WHICH THE DURATION HEURISTIC
                // ANSWERS MEANWHILE (HLS VOD PLAYLISTS CARRY A DURATION). IT USES THE SOURCE'S HEADERS (AUTHENTICATED PLAYLISTS
                // ARE COMMON) AND WRITES ONLY INTO THE RUN THAT STARTED IT; A FAILED PROBE LEAVES THE HEURISTIC IN CHARGE
                final int run = player.runSerial;
                final URI uri = decoder.uri();
                final Thread probe = player.thread("hls-probe", () -> {
                    try {
                        M3UTool.Playlist hlsResult = M3UTool.fetch(uri, player.source.headers());
                        // MASTER PLAYLIST: FOLLOW THE FIRST VARIANT (URL ALREADY ABSOLUTE) DOWN TO A REAL MEDIA PLAYLIST
                        if (hlsResult instanceof final M3UTool.Master master && !master.variants().isEmpty())
                            hlsResult = M3UTool.fetch(master.variants().get(0).uri(), player.source.headers());
                        if (run != player.runSerial) return;
                        if (hlsResult instanceof final M3UTool.Media media) {
                            player.hlsLiveSource = media.live();
                            LOGGER.debug(IT, "HLS probe: live={}, vod={}, totalDuration={}s", media.live(), media.vod(), media.totalDuration());
                        } else {
                            LOGGER.warn(IT, "HLS probe: inconclusive ({}), keeping the duration heuristic", hlsResult.kind());
                        }
                    } catch (final IOException e) {
                        LOGGER.warn(IT, "HLS probe failed, keeping the duration heuristic", e);
                    }
                });
                probe.start();
            }

            if (decoder.video()) {
                // THE CLOCK KEEPS ITS PACING DEFAULT WITHOUT A PLAUSIBLE RATE; fps() STAYS 0 BECAUSE THE RATE IS GENUINELY UNKNOWN
                final MediaInfo.Track track = decoder.videoTrack();
                final float fps = track.fps();
                if (fps > 0f) {
                    player.clock.fps(fps);
                    player.fps = fps;
                }
                LOGGER.debug(IT, "Video timing: {}fps, frame duration: {}ms, skip threshold: {}ms",
                        player.clock.fps(), player.clock.frameDurationMs(), player.clock.skipThresholdMs());

                final int w = track.width();
                final int h = track.height();
                player.sourceWidth = w;
                player.sourceHeight = h;
                player.resolveQuality(w, h);

                // PRE-CONFIGURE THE ENGINE WITH THE UPLOAD TARGET (scale/LOD APPLIED) SO THE FIRST FRAME DOESN'T PAY AN EXTRA RECONFIGURATION. ONLY FFMPEG SAYS THE
                // LAYOUT BEFORE A FRAME DECODES
                final FFTool.Pixels layout = track instanceof final FFTrack ffmpeg && w > 0 && h > 0 ? FFTool.pixels(ffmpeg.parameters().format()) : null;
                if (layout != null) {
                    final int targetW = scaled(w, player.scaleWidth, player.lod.percent());
                    final int targetH = scaled(h, player.scaleHeight, player.lod.percent());
                    player.uploadRefused = !player.gfx.format(layout.format(), targetW, targetH, layout.bits(), track.color());
                    player.lastFormat = layout.format();
                    player.lastBitsPerComponent = layout.bits();
                    player.lastFrameWidth = targetW;
                    player.lastFrameHeight = targetH;
                    player.lastColor = track.color();
                }
            }

            // AUDIO TRACKS: THE STREAMS THIS DECODER FOUND REPLACE THEIR ORIGIN'S ENTRIES, THE MAIN INPUT'S ALWAYS (A QUALITY SWITCH
            // MAY CHANGE THEM); EVERY OTHER ORIGIN KEEPS WHAT AN EARLIER RUN FOUND OR ITS PROVISIONAL ENTRY. RUNS NEVER OVERLAP, AND
            // EACH DEMUX THREAD STARTS AFTER THE PREVIOUS ONE WAS JOINED, SO THESE WRITES NEVER RACE
            if (player.sfx != null) {
                final List<Pipeline.AudioStream> found = decoder.audioStreams();
                final List<AudioTrack> previous = player.audioTracks;
                final List<AudioTrack> next = new ArrayList<>();
                for (int origin = AudioTrack.MAIN; origin < player.source.audioTracks().size(); origin++) {
                    final int size = next.size();
                    for (final Pipeline.AudioStream stream: found)
                        if (stream.track() == origin) next.add(new AudioTrack(origin, stream.stream(), stream.name(), stream.lang()));
                    if (origin == AudioTrack.MAIN || next.size() > size) continue;
                    for (final AudioTrack kept: previous)
                        if (kept.track() == origin) next.add(kept);
                }
                final Pipeline.AudioStream playing = decoder.audioStream();
                player.audioTracks = List.copyOf(next);
                player.audioTrack = playing == null ? null : new AudioTrack(playing.track(), playing.stream(), playing.name(), playing.lang());
                LOGGER.debug(IT, "Audio track {} of {}", player.audioTrack, player.audioTracks);
            }

            player.opened = true;
            player.playable = true;
            LOGGER.info(IT, "FFMediaPlayer started - video: {} (hw: {}{}), audio: {}", decoder.video(), decoder.hardware(),
                    !decoder.vulkan() ? "" : decoder.filters() ? ", frames stay on the GPU through libplacebo" : ", frames stay on the GPU", decoder.audio());
            // A SOURCE THAT CANNOT GO BACK PLAYS FORWARD. A CLOCK OF THE HOST KEEPS ITS SPEED AND ONLY PAUSES IT
            if (decoder.backward() && !player.canSeek()) {
                if (player.host() == null) player.unreverse();
                player.clock.speed(1.0);
                decoder.forward();
            }
            // LOADING ENDS HERE: THE CLOCK BUFFERS UNTIL THE CONSUMPTION LOOP LANDS IT ON THE FIRST FRAMES, THE LAST ONES BACKWARDS
            player.clock.start(decoder.backward() ? decoder.durationMs() / 1_000.0 : 0.0);
        }

        @Override
        public void failed(final Throwable cause) {
            FFMediaPlayer.this.exception(cause);
            FFMediaPlayer.this.publishTransition(Status.ERROR);
        }
    }

    // SWS OVER THE FRAMES OF FFMPEG: FORMAT CONVERSION AND/OR DOWNSCALE, IN THE NATIVE LAYOUT AND DEPTH WHEN IT CAN WRITE THEM (NO BGRA EXPANSION, FEWER
    // UPLOADED BYTES), OR INTO BGRA. ITS OUTPUT STAYS UNTIL THE NEXT FRAME
    private static final class Scaler {
        private SwsContext context;
        private AVFrame out;
        private int fromFormat, fromWidth, fromHeight, toFormat = avutil.AV_PIX_FMT_NONE;
        private Colorimetry color; // WHAT THE CONTEXT CONVERTS TO BGRA WITH, null UNTIL SET
        private PixelFormat format;
        private int bits;

        // 1 WHEN IT WROTE THE FRAME, 0 WITHOUT A SCALER FOR IT AND -1 WHEN THIS FRAME FAILED
        private int scale(final FFFrame frame, final boolean keep, final int width, final int height) {
            final AVFrame from = frame.frame();
            final int layout = from.format();
            final int target = keep && swscale.sws_isSupportedOutput(layout) != 0 ? layout : avutil.AV_PIX_FMT_BGRA;
            // (RE)ALLOCATE THE DESTINATION ON FIRST USE OR A TARGET CHANGE, AND THE CONTEXT WITH IT: ONE KEPT FOR THE OLD TARGET CORRUPTS THE HEAP
            boolean moved = this.context == null || layout != this.fromFormat || from.width() != this.fromWidth || from.height() != this.fromHeight;
            if (this.out == null || this.out.width() != width || this.out.height() != height || target != this.toFormat) {
                if (this.out != null) avutil.av_frame_free(this.out);
                this.out = avutil.av_frame_alloc();
                this.out.format(target).width(width).height(height);
                if (avutil.av_frame_get_buffer(this.out, 32) < 0) {
                    LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SCALED_ALLOC) + "Failed to allocate scaled frame buffer");
                    avutil.av_frame_free(this.out);
                    this.out = null;
                    return 0;
                }
                this.toFormat = target;
                moved = true;
            }
            if (moved) {
                if (this.context != null) swscale.sws_freeContext(this.context);
                this.color = null;
                // SWS_AREA AVERAGES THE WHOLE SOURCE BLOCK PER OUTPUT PIXEL, THE RIGHT QUALITY/COST TRADE FOR STRONG LOD DOWNSCALES; PURE FORMAT
                // CONVERSIONS KEEP THE CHEAPER FAST BILINEAR.
                this.context = swscale.sws_getContext(from.width(), from.height(), layout, width, height, target,
                        width != from.width() || height != from.height() ? swscale.SWS_AREA : swscale.SWS_FAST_BILINEAR, null, null, (double[]) null);
                final String source = FFTool.string(avutil.av_get_pix_fmt_name(layout), layout);
                final String result = FFTool.string(avutil.av_get_pix_fmt_name(target), target);
                if (FFTool.isNull(this.context)) {
                    this.context = null;
                    LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SWS_CONTEXT) + "Failed to create SwsContext: {} ({}x{}) -> {} ({}x{})", source, from.width(), from.height(), result, width, height);
                    return 0;
                }
                this.fromFormat = layout;
                this.fromWidth = from.width();
                this.fromHeight = from.height();
                LOGGER.debug(IT, "SwsContext: {} ({}x{}) -> {} ({}x{})", source, from.width(), from.height(), result, width, height);
            }

            // BGRA OUTPUT NEEDS THE SOURCE MATRIX AND RANGE, OR SWS CONVERTS EVERY YUV FRAME AS BT.601; IT CANNOT TONE MAP, SO
            // HDR REACHES SOFTWARE ENGINES UNMAPPED. YUV OUTPUT KEEPS ITS SAMPLES AND THE ENGINE CONVERTS THEM
            if (target == avutil.AV_PIX_FMT_BGRA && !frame.color().equals(this.color)) {
                final IntPointer coefficients = swscale.sws_getCoefficients(switch (frame.color().matrix()) {
                    case BT601 -> swscale.SWS_CS_ITU601;
                    case BT709, RGB -> swscale.SWS_CS_ITU709;
                    case BT2020 -> swscale.SWS_CS_BT2020;
                });
                final int details = swscale.sws_setColorspaceDetails(this.context, coefficients, frame.color().full() ? 1 : 0, coefficients, 1, 0, 1 << 16, 1 << 16);
                if (details < 0) LOGGER.warn(IT, "The scaler refused {} (code {}) and keeps its default colorimetry", frame.color(), details);
                this.color = frame.color();
            }
            final int rows = swscale.sws_scale(this.context, from.data(), from.linesize(), 0, from.height(), this.out.data(), this.out.linesize());
            if (rows <= 0) {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_FFPLAYER_SWS_SCALE) + "Failed to scale the frame with sws_scale: result={}, fmt={}, size={}x{} -> {}x{}", rows, layout, from.width(), from.height(), width, height);
                return -1;
            }
            this.format = target == layout ? frame.format() : PixelFormat.BGRA;
            this.bits = target == layout ? frame.bits() : 8;
            return 1;
        }

        private long address(final int plane) {
            final BytePointer data = this.out.data(plane);
            return data.address() + data.position();
        }

        private int stride(final int plane) { return this.out.linesize(plane); }

        private void close() {
            if (this.context != null) swscale.sws_freeContext(this.context);
            this.context = null;
            if (this.out != null) avutil.av_frame_free(this.out);
            this.out = null;
        }
    }
}
