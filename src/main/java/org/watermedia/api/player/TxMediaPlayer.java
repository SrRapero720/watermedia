package org.watermedia.api.player;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.util.MathUtil;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.ThreadTool;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Media player for static and animated images: PNG, APNG, GIF, WebP, NETPBM, JPEG, SVG and the image formats mods register.
 * <p>
 * Preparation runs on a shared single-frame pool. After the source is opened and metadata is
 * resolved, {@link #prepare(int)} dispatches to one of three playback modes implemented in
 * dedicated sections below:
 * <ul>
 *   <li><b>Mode 1, static image:</b> a single frame is uploaded once. No lifecycle thread is
 *       spawned and the texture remains live until {@link #stop()} or {@link #release()}.</li>
 *   <li><b>Mode 2, pre-uploaded frame textures:</b> when the animation's decoded RGBA frames
 *       fit under the configured VRAM budget <i>and</i> the engine reports
 *       {@link GFXEngine#preload()}, every frame is uploaded as its own texture.
 *       Playback is driven by a passive clock: no thread exists, the displayed frame is
 *       resolved from wall time on each {@link #texture()} call, so steady-state cost is zero
 *       uploads and zero wakeups.</li>
 *   <li><b>Mode 3, streaming decode with prefetch:</b> a {@link Demuxer} is
 *       driven from the playback clock and decodes one frame on demand,
 *       like a video decoder. During the current frame's display window the loop pre-decodes
 *       upcoming frames into a bounded queue ("decode ahead instead of just sleeping"). A frame whose
 *       window already passed is dropped when a later one is queued. If the
 *       queue empties because decoding fell behind the clock, playback drops into
 *       {@link Status#BUFFERING} and pre-decodes a handful of frames before resuming. Aggregate
 *       decode CPU across all players is bounded by a shared permit pool.</li>
 * </ul>
 * <p>
 * Seek / loop / step-backwards rewind the source ({@link Demuxer#seek(long)} when supported,
 * otherwise a full re-open) and decode forward to the target. Animated image formats are not
 * random-access because each frame's canvas depends on prior frames, exactly like video's GOP
 * semantics.
 * <p>
 * When {@link #scale(int, int)} or a {@link LodLevel} below MAX is active, decoded frames
 * are downscaled (area average) before upload. Streaming playback (Mode 3) picks up LOD
 * changes on the fly; static images and preloaded texture sets (Modes 1-2) apply the target
 * at preparation time.
 * <p>
 * An image shown at its largest is also kept on disk as the compressed textures of the GPU, made in the background. The next
 * time they play in its place, until {@link #scale(int, int)} or the LOD asks for another size or they do not read.
 * <p>
 * Backwards the textures are walked the other way, and the streaming mode shows spans of frames its own thread decoded
 * forward and kept, from the last to the first. An animation of unknown length has no end to start from and plays forward.
 * <p>
 * A clock of the host drives the three modes: a still takes the pause from it, the textures its time each time they
 * are drawn, and the streaming loop seeks and drops frames to stay on it.
 */
public final class TxMediaPlayer extends MediaPlayer {
    private static final Marker IT = MarkerManager.getMarker(TxMediaPlayer.class.getSimpleName());

    // PREFETCH: HOLD UP TO PREFETCH_MAX PRE-DECODED FRAMES; REFILL PREFETCH_REFILL ON BUFFERING STALL.
    // PIXEL BUFFERS CYCLE THROUGH A POOL SO STEADY-STATE ALLOCATIONS ARE ZERO.
    // TOTAL LIVE MEMORY IS ROUGHLY PREFETCH AND IN-FLIGHT BUFFER COUNT TIMES THE FRAME BYTE SIZE.
    private static final int PREFETCH_MAX = 6;
    private static final int PREFETCH_REFILL = 3;
    private static final int POOL_SPARE = 2;
    private static final long PREFETCH_BUDGET_BYTES = 64L * 1_024 * 1_024;
    private static final long PREFETCH_SAFETY_MARGIN_MS = 2L;
    // BACKWARDS: THE FRAMES DECODED AND THE ONES WAITING TO SHOW TAKE THESE BYTES EACH, AND NO MORE THAN THESE FRAMES
    private static final long REWIND_BUDGET_BYTES = 64L * 1_024 * 1_024;
    private static final int REWIND_MAX = 256;
    // ENGINES CONSUME OR DROP A SUBMITTED FRAME BEFORE THE SECOND SUBSEQUENT upload() RETURNS,
    // SO ONLY THE LAST TWO SUBMITTED BUFFERS MUST STAY UNTOUCHED.
    private static final int IN_FLIGHT_KEEP = 2;
    // MODE 2 HARD CAP: AVOIDS CREATING THOUSANDS OF GL TEXTURE OBJECTS FOR TINY LONG ANIMATIONS
    private static final int MAX_FRAME_TEXTURES = 256;
    private static final long PAUSE_WAIT_MS = 200L;
    private static final long HOST_POLL_MS = 10L; // HOW OFTEN THE STREAMING LOOP READS A CLOCK OF THE HOST
    private static final long REFILL_PERMIT_TIMEOUT_MS = 5_000L;
    // A TIMED-OUT RELEASE RETAINS ENGINE OWNERSHIP UNTIL THE HOST RETRIES AFTER I/O FINISHES.
    private static final long RELEASE_WAIT_TIMEOUT_MS = 5_000L;
    private static final long SKIP_STEP_MS = 1_000L;
    private static final ExecutorService SINGLE_FRAME_POOL = Executors.newFixedThreadPool(
            Math.max(1, ThreadTool.baseThreads()),
            ThreadTool.workerFactory("TxPlayer-SingleFrame", Thread.NORM_PRIORITY - 1)
    );
    // ONE STREAMING DECODE THREAD PER PLAYING ANIMATION, OWNED LIKE THE POOL SO ITS CALLBACKS CANNOT RUN LIFECYCLE OPERATIONS
    private static final ThreadFactory STREAM_THREADS = ThreadTool.workerFactory("TxPlayer-Stream", Thread.NORM_PRIORITY - 1);
    // GLOBAL PERMITS BOUNDING AGGREGATE DECODE CPU ACROSS ALL TX PLAYERS: MANY ANIMATED
    // IMAGES THROTTLE EACH OTHER INSTEAD OF STARVING THE GAME'S OWN THREADS
    private static final Semaphore DECODE_PERMITS = new Semaphore(Math.max(2, ThreadTool.baseThreads()));
    private static final byte[] DDS_MAGIC = { 'D', 'D', 'S', ' ' };
    // ACCEPT HEADER SHARED BY IMAGE REQUESTS AND THEIR CACHE KEYS.
    private static final String IMAGE_ACCEPT = "image/*,*/*";

    // METADATA (RESOLVED ON FIRST READER OPEN; DURATION MAY REMAIN UNKNOWN UNTIL EOF).
    // THE NATIVE FRAME SIZE LIVES IN MediaPlayer#sourceWidth / sourceHeight.
    private volatile boolean animated;
    private volatile boolean loaded;
    private volatile long knownDuration;       // 0 = UNKNOWN / STATIC. SET BY READER METADATA OR EOF.
    private volatile PixelFormat pixelFormat = PixelFormat.BGRA;

    // THE COPY OF THE IMAGE AS TEXTURES. ONLY THE THREAD THAT PREPARES OR PLAYS TOUCHES THE FIRST TWO
    private TextureCache.Textures kept; // WHAT PLAYS INSTEAD OF THE SOURCE, OR null
    private boolean original;           // THE COPY FAILED IN THIS RUN, SO IT IS NOT TRIED AGAIN
    private Closeable making;           // THE COPY BEING MADE FOR THE NEXT TIME (GUARDED BY signals)

    // UPLOAD TARGET: SOURCE DIMENSIONS SHRUNK BY scale/LOD (SEE MediaPlayer#scaled).
    // WRITTEN ONLY BY THE PREPARE/LIFECYCLE THREAD THAT DECODES AND UPLOADS FRAMES.
    private int outWidth;
    private int outHeight;
    // SIZE THE ENGINE WAS LAST CONFIGURED WITH: GL APPLIES format() ON ITS RENDER THREAD, SO gfx.width() LAGS BEHIND
    private int uploadWidth;
    private int uploadHeight;
    private boolean refusedWarned; // A REFUSED SIZE IS LOGGED ONCE PER PLAYER

    // STATUS
    private volatile Status status = Status.WAITING;

    // STATIC-IMAGE DISPLAY CLOCK: A STILL ENDS AFTER displayTimeMs OF PLAYBACK SO STATUS-DRIVEN PLAYLISTS ADVANCE OFF ended()
    // (0 = SHOW FOREVER). WITH staticTimed SET THE STILL RIDES MODE 2'S PASSIVE clock (texTime()), knownDuration =
    // displayTimeMs AND NO FRAME-TEXTURE SWITCHING
    private volatile long displayTimeMs;
    private volatile boolean staticTimed;

    // LIFECYCLE THREAD (MODE 3 ONLY)
    private volatile Thread lifecycleThread;
    private volatile Future<?> lifecycleTask;
    private volatile Thread prepareThread; // POOL THREAD RUNNING prepare(), SO release() FROM ITS LISTENER FAILS FAST
    private volatile boolean released;
    private volatile boolean releaseDone; // SET ONCE THE ENGINE IS FREED, SO A RETRIED OR REPEATED release() IS A NO-OP
    private volatile boolean releasing; // A release() IS JOINING THE PIPELINE: STATUS DELIVERY WAITS FOR IT (SEE holdStatus)
    private volatile boolean playable; // THE SOURCE LOADED AT LEAST ONCE AND NOTHING FAILED SINCE (canPlay())
    private volatile long startSeekMs = -1L; // A RESTART FROM ENDED/STOPPED LANDS PAUSED HERE (-1 = FROM THE BEGINNING)
    private volatile int lifecycleSerial;

    // TRIGGERS (CALLER TO LIFECYCLE THREAD); signals WAKES THE LIFECYCLE OUT OF ITS WAITS AND GUARDS EVERY
    // status WRITE (TAKEN INSIDE clock WHEN THE PASSIVE CLOCK WRITES ONE, NEVER THE OTHER WAY AROUND)
    private final Object signals = new Object();
    private final Object releaseLock = new Object();
    // IN-FLIGHT PREPARE TASKS ON THE SHARED POOL (GUARDED BY signals). release() AWAITS ZERO,
    // BECAUSE Future.cancel() RETURNS IMMEDIATELY EVEN WHILE THE TASK STILL RUNS ON A POOL THREAD.
    private int prepareActive;
    private volatile boolean paused;
    private volatile boolean triggerStop;
    private volatile boolean triggerPause;
    private volatile boolean triggerResume;
    private volatile boolean triggerNextFrame;
    private volatile boolean triggerPrevFrame;
    private volatile long seekTarget = -1L;

    // PLAYBACK CLOCK (LIFECYCLE WRITES, CALLER READS)
    private volatile long time;
    private volatile long currentDelayMs;
    private volatile int currentFrameIndex = -1; // OF THE TEXTURE SHOWN

    // MODE 2 PASSIVE CLOCK: texTimeline[i] IS THE CUMULATIVE START TIME OF FRAME i. WHEN
    // NON-NULL, THE DISPLAYED FRAME IS RESOLVED FROM ELAPSED TIME ON EACH texture() CALL AND NO
    // LIFECYCLE THREAD EXISTS. clock GUARDS THE (clockBase, wallBase) PAIR, WHICH ALSO PACES THE STREAMING LOOP.
    private final Object clock = new Object();
    private volatile long[] texTimeline;
    private volatile long[] texDelays;
    private long clockBase;     // MEDIA TIME AT wallBase
    private long wallBase;      // MONOTONIC nowMs() WHEN clockBase WAS TAKEN

    // PREFETCH STATE (ACCESSED ONLY BY THE LIFECYCLE THREAD IN STREAMING MODE)
    private final ArrayDeque<Frame> prefetchQueue = new ArrayDeque<>(PREFETCH_MAX);
    private int prefetchMax = PREFETCH_MAX;
    private int prefetchRefill = PREFETCH_REFILL;
    private boolean readerExhausted;

    // THE CLOCK OF THE HOST IN STREAMING MODE (LIFECYCLE THREAD ONLY): THE ONE FOLLOWED AND WHETHER THIS RUN ALREADY WENT WHERE IT IS.
    // governed SAYS THAT IT DECIDES THE TIME
    private Host followed;
    private Correction correction;
    private boolean aligned;
    private volatile boolean governed;
    private volatile boolean outside; // IT IS OUT OF THE ANIMATION, WHOSE TIME STANDS AT AN END

    // FRAME POOL: THE FRAMES CYCLE THROUGH QUEUE, UPLOAD AND SPARES INSTEAD OF BEING ALLOCATED, AND ONE THAT COMES BACK SOON ONLY TAKES WHAT CHANGED
    // SINCE (Demuxer.frame(Frame)). THE LAST IN_FLIGHT_KEEP UPLOADED ONES ARE HELD BACK TO HONOR THE ENGINE'S ASYNC CONSUMPTION CONTRACT
    private final ArrayDeque<Frame> spares = new ArrayDeque<>();
    private final ArrayDeque<Frame> inFlight = new ArrayDeque<>(IN_FLIGHT_KEEP + 1);
    private volatile int bufferByteSize;
    private volatile int spareMax = PREFETCH_MAX + POOL_SPARE;
    private Rewind rewind; // WHAT DECODES WHILE THE STREAM PLAYS BACKWARDS, ELSE null. IT OWNS THE SOURCE, full, scaler AND THE TARGET SIZE MEANWHILE
    // A scale/LOD TARGET: THE FRAME AT ITS NATIVE SIZE AND WHAT SHRINKS IT, REBUILT WHEN THE TARGET CHANGES
    private Frame full;
    private boolean shrunk; // THE SOURCE ALREADY DELIVERS THE TARGET SIZE, WHICH STAYS FOR A SET OF TEXTURES
    private Resampler scaler;
    private int scalerWidth;
    private int scalerHeight;

    TxMediaPlayer(final MRL mrl, final int sourceIndex, final GFXEngine gfxEngine) {
        super(mrl, sourceIndex, gfxEngine, null);
        this.arm();
    }

    // PUBLIC API: CONTROLS
    @Override
    public boolean pause(final boolean paused) {
        // THE CLOCK OF THE HOST IS ONLY ASKED FOR WHAT WOULD CHANGE SOMETHING
        final Host host = this.host();
        if (host == null) return this.hold(paused);
        if (!this.pausable(paused) || !host.asks(() -> host.clock.pause(paused))) return false;
        // THE PLAYBACK THREAD MAY HAVE READ THE CLOCK AND DONE IT ALREADY: THE CALL CHANGED THE PLAYER ALL THE SAME
        this.hold(paused);
        return true;
    }

    // WHETHER hold(paused) WOULD CHANGE SOMETHING NOW
    private boolean pausable(final boolean paused) {
        final Status status = this.status;
        if (!this.loaded) return (status == Status.LOADING || status == Status.BUFFERING) && this.triggerPause != paused;
        if (!this.animated || this.texTimeline != null) return status == (paused ? Status.PLAYING : Status.PAUSED);
        final Thread lifecycle = this.lifecycleThread;
        return lifecycle != null && lifecycle.isAlive() && status != Status.ENDED && status != Status.ERROR && status != Status.STOPPED
                && paused != (this.triggerPause || this.paused && !this.triggerResume);
    }

    // PAUSES OR RESUMES WITHOUT ASKING THE CLOCK OF THE HOST, WHICH ALSO LEADS HERE WHEN IT STOPS OR RUNS AGAIN
    private boolean hold(final boolean paused) {
        if (!this.pausable(paused)) return false;
        if (!this.loaded) {
            // LATCHED WHILE LOADING, LIKE THE VIDEO PLAYER: APPLIED THE INSTANT THE FIRST FRAME GOES LIVE
            this.triggerPause = paused;
            return true;
        }
        if (!this.animated || this.texTimeline != null) {
            // A STILL OR THE PASSIVE CLOCK FLIPS BETWEEN PLAYING AND PAUSED IN PLACE; ENDED HAS NOTHING
            // TO RESUME AND A REPEATED CALL CHANGES NOTHING. THE CLOCK IS FROZEN OR REBASED ON THE FLIP
            synchronized (this.clock) {
                synchronized (this.signals) {
                    final Status prev = this.status;
                    if (paused ? prev != Status.PLAYING : prev != Status.PAUSED) return false;
                    this.paused = paused;
                    this.status = paused ? Status.PAUSED : Status.PLAYING;
                    this.queueStatus(prev, this.status);
                }
                final long now = nowMs();
                if (paused && (this.staticTimed || this.texTimeline != null)) this.clockBase = this.within(this.clockBase + (long) ((now - this.wallBase) * this.pace()));
                this.wallBase = now;
            }
            this.deliverStatus();
            return true;
        }
        // STREAMING: THE LIVE LOOP TAKES THE TRIGGER
        if (paused) { this.triggerPause = true; this.triggerResume = false; }
        else { this.triggerResume = true; this.triggerPause = false; }
        this.wake();
        return true;
    }

    @Override
    public boolean stop() {
        return this.teardown(false);
    }

    @Override
    public boolean togglePlay() {
        return switch (this.status()) {
            case ENDED, STOPPED -> this.launch(false, -1L);
            case WAITING, ERROR -> false;
            default -> this.pause(!this.paused());
        };
    }

    @Override
    public boolean seek(final long time) {
        final Host host = this.host();
        if (host != null) {
            if (!this.canSeek() || !this.loaded && this.status != Status.STOPPED && this.status != Status.ENDED) return false;
            final long target = Math.max(0L, this.knownDuration > 0L ? Math.min(time, this.knownDuration - 1L) : time);
            if (!host.asks(() -> host.clock.seek(target))) return false;
        }
        return this.seekTo(time);
    }

    @Override
    boolean seekTo(final long time) {
        if (!this.canSeek()) return false;
        long target = Math.max(0L, time);
        if (this.knownDuration > 0L) target = Math.min(target, this.knownDuration - 1L);
        final Status status = this.status();
        // A FINISHED OR STOPPED ANIMATION IS SCRUBBED INTO A PAUSED RESTART AT THE TARGET; THE PASSIVE
        // CLOCK STILL HOLDS ITS TEXTURES AFTER ENDED, SO IT JUST REWINDS AND PAUSES IN PLACE
        if (status == Status.STOPPED || (status == Status.ENDED && this.texTimeline == null)) return this.launch(true, target);
        if (!this.loaded) return false;
        if (this.texTimeline != null) {
            synchronized (this.clock) {
                synchronized (this.signals) {
                    if (this.status == Status.ENDED) {
                        this.paused = true;
                        this.status = Status.PAUSED;
                        this.queueStatus(Status.ENDED, Status.PAUSED);
                    }
                }
                this.clockBase = target;
                this.wallBase = nowMs();
            }
            this.deliverStatus();
            return true;
        }
        this.seekTarget = target;
        this.wake();
        return true;
    }

    @Override
    public boolean seekQuick(final long time) { return this.seek(time); }

    // IMAGES USE A FINER 1s STEP THAN THE 5s VIDEO DEFAULT
    @Override
    public boolean forward() { return this.skipTime(SKIP_STEP_MS); }

    @Override
    public boolean rewind() { return this.skipTime(-SKIP_STEP_MS); }

    @Override
    public boolean previousFrame() { return super.previousFrame() && this.stepFrame(-1); }

    @Override
    public boolean nextFrame() { return super.nextFrame() && this.stepFrame(1); }

    @Override
    public void release() {
        // FAIL FAST FROM THE PLAYER'S OWN THREADS: A LISTENER FIRED BY prepare() OR THE STREAMING LOOP
        // WOULD OTHERWISE WAIT FOR ITSELF
        final Thread t = this.lifecycleThread;
        if (Thread.currentThread() == this.prepareThread || (t != null && t == Thread.currentThread()))
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_RELEASE_CALLBACK) + "Failed to release the image player due to a playback callback call, release it from its host thread");
        // ONE RELEASE AT A TIME: A CONCURRENT SECOND CALL WAITS AND THEN FINDS THE WORK DONE. STOPPED IS QUEUED UNDER THE LOCK
        // AND HEARD AFTER IT, SO A LISTENER CAN WAIT FOR A THREAD THAT CALLS INTO THIS PLAYER
        try {
            synchronized (this.releaseLock) {
                this.releasing = true;
                synchronized (this.signals) {
                    if (this.releaseDone) return;
                    this.released = true;
                    this.triggerStop = true;
                    this.lifecycleSerial++;
                }
                // OFF THE TICKER BEFORE THE JOINS, SO NO CORRECTION RUNS ON A DYING PLAYER
                this.disarm();
                this.making(null);
                this.texTimeline = null;
                this.texDelays = null;
                final Future<?> task = this.lifecycleTask;
                if (task != null) task.cancel(true);
                if (t != null) t.interrupt();
                if (t != null) ThreadTool.join(t);
                // CANCELLING A FUTURE DOES NOT END A RUNNING TASK; KEEP ITS ENGINE ALIVE UNTIL IT EXITS.
                boolean interrupted = false;
                final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RELEASE_WAIT_TIMEOUT_MS);
                try {
                    synchronized (this.signals) {
                        while (this.prepareActive > 0) {
                            final long remaining = deadline - System.nanoTime();
                            if (remaining <= 0L)
                                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_RELEASE_BUSY) + "Failed to release the image player due to image preparation still running, retry after I/O finishes");
                            try {
                                TimeUnit.NANOSECONDS.timedWait(this.signals, remaining);
                            } catch (final InterruptedException e) {
                                interrupted = true;
                            }
                        }
                    }
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
                // PREPARATION MAY HAVE HANDED OFF TO STREAMING WHILE RELEASE WAS WAITING FOR ITS EXIT.
                final Thread streaming = this.lifecycleThread;
                if (streaming != null && streaming != t && streaming != Thread.currentThread()) {
                    streaming.interrupt();
                    ThreadTool.join(streaming);
                }
                this.lifecycleThread = null;
                this.lifecycleTask = null;
                this.playable = false;
                this.releaseDone = true;
                synchronized (this.signals) {
                    final Status prev = this.status;
                    this.loaded = false;
                    this.paused = false;
                    this.status = Status.STOPPED;
                    this.clearBuffers();
                    this.queueStatus(prev, Status.STOPPED);
                }
                super.release();
            }
        } finally {
            this.releasing = false;
            this.deliverStatus();
        }
    }

    // PUBLIC API: STATE QUERIES
    @Override
    public Status status() {
        this.poll();
        // TEXTURE MODE AND TIMED STATICS RESOLVE THE ENDED TRANSITION LAZILY FROM THE PASSIVE CLOCK
        if ((this.texTimeline != null || this.staticTimed) && this.status == Status.PLAYING && (this.staticTimed || !this.repeat())) this.texTime();
        return this.status;
    }

    @Override
    public long time() {
        this.poll();
        if (this.texTimeline != null || this.staticTimed) return this.texTime();
        if (!this.governed) return this.time;
        synchronized (this.clock) {
            return Math.max(0L, Math.min(this.mediaTime(), this.knownDuration));
        }
    }

    @Override
    public long texture() {
        this.poll();
        final long[] timeline = this.texTimeline;
        if (timeline != null) {
            // PASSIVE CLOCK: THE FRAME IS RESOLVED AT RENDER TIME
            final int frame = frameAt(timeline, this.texTime());
            if (frame != this.currentFrameIndex) {
                this.currentFrameIndex = frame;
                this.currentDelayMs = delayAt(this.texDelays, frame);
            }
            this.gfx.frame(frame);
        }
        return super.texture();
    }

    @Override
    public void displayTime(final long ms) {
        // STATIC-IMAGE DISPLAY DURATION; ms <= 0 SHOWS THE STILL UNTIL IT IS STOPPED
        this.displayTimeMs = ms;
        // (RE)ARM AT ONCE IF A STATIC IMAGE IS ALREADY LIVE; OTHERWISE showStatic ARMS IT AT LOAD.
        if (this.loaded && !this.animated && this.texTimeline == null) this.armStaticClock();
    }

    @Override
    public long displayTime() { return this.displayTimeMs; }

    @Override
    public float fps() {
        if (!this.loaded || this.currentDelayMs <= 0L) return 0f;
        return 1_000f / this.currentDelayMs;
    }

    @Override public boolean live() { return false; }
    @Override public boolean canSeek() { return this.playable && this.animated; }
    @Override public boolean canPlay() { return this.playable; }

    @Override
    public long duration() {
        return Math.max(0L, this.knownDuration);
    }

    @Override
    public boolean speed(final float speed) {
        // RESOLVE THE CALL BEFORE TAKING THE CLOCK: THE RENDER THREAD TAKES THIS SAME LOCK ON EVERY DRAW TO READ THE PASSIVE CLOCK
        final float old = this.speed();
        if (!super.speed(speed)) return false;
        if (this.host() == null) this.changed(old); // THE ONE OF A HOST IS ADOPTED WHEN IT IS READ AGAIN
        return true;
    }

    // INTERNAL API
    @Override
    boolean reversible() { return !this.loaded || this.canSeek(); }

    @Override
    boolean adopt(final float speed) {
        final float old = this.speed();
        if (!super.adopt(speed)) return false;
        if (old != speed) this.changed(old);
        return true;
    }

    // GOES ON FROM WHERE THE CLOCK IS WITH THE NEW SPEED
    private void changed(final float old) {
        synchronized (this.clock) {
            // CLOSE THE CLOCK SEGMENT AT THE OUTGOING RATE: THE ELAPSED TIME RAN AT
            // `old`, SO SCALING IT BY THE NEW RATE WOULD JUMP THE MEDIA TIME
            if (this.status == Status.PLAYING) {
                final long now = nowMs();
                this.clockBase = this.within(this.clockBase + (long) ((now - this.wallBase) * old));
                this.wallBase = now;
            }
        }
        // WAKE THE STREAMING LOOP SO A LIVE SPEED CHANGE RESCALES THE CURRENT FRAME DELAY (MODE 3)
        this.wake();
    }

    // LAUNCHES A PREPARE PASS, TEARING DOWN THE ONE IN FLIGHT. THE PAUSE INTENT AND THE INITIAL SEEK
    // ARE SEEDED HERE ONLY, NEVER FROM A LEFTOVER TRIGGER OF A PRIOR SESSION
    @Override
    boolean launch(final boolean initialPause, final long seekMs) {
        if (this.released) return false;
        final Future<?> oldTask = this.lifecycleTask;
        if ((this.lifecycleThread != null && this.lifecycleThread.isAlive()) || (oldTask != null && !oldTask.isDone())) this.teardown(true);
        final Thread old = this.lifecycleThread;
        final int serial;
        // MINT THE SERIAL UNDER signals: TWO CONCURRENT start() CALLS (GAME THREAD + NETWORK HANDLER) MUST NOT
        // READ-MODIFY-WRITE THE SAME lifecycleSerial AND LET BOTH PREPARE PASSES BELIEVE THEY ARE CURRENT
        synchronized (this.signals) {
            if (this.released) return false;
            serial = this.lifecycleSerial + 1;
            this.lifecycleSerial = serial;
            this.warnings.clear();
            this.exception = null; // A FAILING PASS RECORDS UNDER signals AGAINST ITS SERIAL, SO AN OLDER ONE NEVER LANDS HERE
            final Status prev = this.status;
            this.resetForStart(initialPause);
            this.startSeekMs = seekMs;
            this.queueStatus(prev, Status.WAITING);
        }
        // HEARD BEFORE THE PASS IS HANDED OFF, SO WAITING ALWAYS PRECEDES ITS OWN LOADING
        this.deliverStatus();
        synchronized (this.signals) {
            // A NEWER start()/stop() SUPERSEDED THIS ONE WHILE THE LISTENER RAN: IT OWNS THE PIPELINE NOW
            if (this.released || serial != this.lifecycleSerial) return !this.released;
            this.lifecycleTask = SINGLE_FRAME_POOL.submit(() -> {
                synchronized (this.signals) {
                    if (this.released || this.triggerStop || serial != this.lifecycleSerial || Thread.currentThread().isInterrupted()) return;
                    this.prepareActive++;
                    this.prepareThread = Thread.currentThread();
                }
                try {
                    if (old != null) ThreadTool.join(old);
                    if (oldTask != null && !oldTask.isDone()) oldTask.cancel(true);
                    if (this.released || this.triggerStop || serial != this.lifecycleSerial || Thread.currentThread().isInterrupted()) return;
                    this.prepare(serial);
                } finally {
                    synchronized (this.signals) {
                        this.prepareThread = null;
                        this.prepareActive--;
                        this.signals.notifyAll();
                    }
                }
            });
        }
        return true;
    }

    @Override
    boolean holdStatus() { return this.releasing; }

    // THE TIME GOES ON FROM THE LAST ANSWER OF THE CLOCK THAT LEFT
    @Override
    void clockChanged() {
        synchronized (this.clock) {
            this.outside = false;
            // THE DISPLAY TIME OF A STILL NEVER WAS THE ONE OF THAT CLOCK
            if (!this.staticTimed) this.wallBase = nowMs();
        }
        this.wake();
    }

    // READS THE CLOCK OF THE HOST FOR THE MODES WITHOUT A THREAD, ON WHATEVER THREAD ASKS FOR THE PICTURE OR THE STATE
    private void poll() {
        final Host host = this.host();
        if (host == null || !this.loaded || this.animated && this.texTimeline == null) return;
        final Reading reading = host.read();
        if (reading == null) return;
        final boolean held = reading.speed() == 0f;
        if (held != this.paused) this.hold(held);
        // WHAT CANNOT SEEK ONLY TAKES THE PAUSE
        final long duration = this.knownDuration;
        if (!this.animated || duration <= 0L) return;
        synchronized (this.clock) {
            this.outside = reading.outside(duration, this.repeat());
            this.clockBase = reading.at(0L, duration, this.repeat());
            this.wallBase = nowMs();
        }
    }

    // LIFECYCLE
    // CANCELS THE PIPELINE, DROPS THE TIMELINE AND REWINDS TO 0; SHARED BY stop() AND THE RESTART IN launch().
    // ANSWERS WHETHER A TRANSITION TO STOPPED HAPPENED
    private boolean teardown(final boolean restart) {
        final Status prev;
        final boolean quiet;
        synchronized (this.signals) {
            // A NEW SERIAL ORPHANS THE PREPARE PASS IN FLIGHT: ITS LATE STATUS WRITES ARE REJECTED.
            // A PLAYER THAT NEVER RAN STAYS WAITING: THERE IS NOTHING TO STOP
            this.lifecycleSerial++;
            this.triggerStop = true;
            prev = this.status;
            // A RESTART OF A RUN THAT ALREADY ENDED OR FAILED PUBLISHES NO STOPPED: ITS LISTENERS JUST MOVED ON
            quiet = restart && (prev == Status.ENDED || prev == Status.ERROR);
            if (prev != Status.WAITING && !quiet) {
                this.status = Status.STOPPED;
                this.queueStatus(prev, Status.STOPPED);
            }
        }
        // A RESTART GOES ON WITH THE COPY BEING MADE
        if (!restart) this.making(null);
        this.texTimeline = null;
        this.texDelays = null;
        final Future<?> task = this.lifecycleTask;
        if (task != null) task.cancel(true);
        final Thread t = this.lifecycleThread;
        if (t != null) t.interrupt();
        this.paused = false;
        this.loaded = false;
        this.time = 0L;
        synchronized (this.clock) {
            this.clockBase = 0L;
            this.wallBase = nowMs();
        }
        this.deliverStatus();
        return prev != Status.STOPPED && prev != Status.WAITING;
    }

    // PUBLISHES A STATUS FROM A PIPELINE PASS, REJECTED WHEN A LATER start()/stop() ORPHANED THAT PASS; QUEUED WITH THE
    // SERIAL CHECK, SO AN ORPHANED PASS CAN NEVER BE HEARD AFTER THE TRANSITION THAT ORPHANED IT
    private void publish(final Status next, final int serial) {
        synchronized (this.signals) {
            if (serial != this.lifecycleSerial) return;
            this.queueStatus(this.status, next);
            this.status = next;
        }
        this.deliverStatus();
    }

    // ENDS THE PASS OF serial IN ERROR. THE SERIAL CHECK, THE RECORD AND THE STATUS SHARE ONE signals SECTION WITH launch(), SO A
    // PASS A NEWER RUN ALREADY RETIRED CAN NEITHER LEAVE ITS FAILURE ON THAT RUN NOR FAIL IT
    private void fail(final Exception failure, final int serial) {
        synchronized (this.signals) {
            if (serial != this.lifecycleSerial) return;
            this.exception(failure);
            this.playable = false;
            this.loaded = false;
            this.queueStatus(this.status, Status.ERROR);
            this.status = Status.ERROR;
        }
        this.deliverStatus();
    }

    // MODE DISPATCH
    // OPENS THE SOURCE ONCE, READS METADATA AND DISPATCHES TO EXACTLY ONE OF THE THREE PLAYBACK MODES BELOW. MODE 3 HANDS
    // THE READER OFF TO A LIFECYCLE THREAD, OTHERWISE THE FINALLY BLOCK CLOSES IT (handedOff GUARDS A DOUBLE CLOSE)
    private void prepare(final int serial) {
        Demuxer demuxer = null;
        boolean handedOff = false, back = false;
        // A RESTART FROM ENDED/STOPPED RESUMES AT THE SCRUBBED POSITION ONCE THE FRAMES ARE LIVE
        final long startAt = this.startSeekMs;
        this.startSeekMs = -1L;
        try {
            this.publish(Status.LOADING, serial);

            final URI uri = this.source.uri(this.quality);
            final int maxWidth = this.scaleWidth, maxHeight = this.scaleHeight;
            final boolean largest = this.lod == LodLevel.MAX;
            final TextureCache.Textures kept = largest && !this.original ? TextureCache.open(uri, this.source.headers(), IMAGE_ACCEPT, maxWidth, maxHeight, this.gfx) : null;
            this.kept = kept;
            this.shrunk = kept != null;
            demuxer = kept;
            if (kept != null) super.quality(this.source.qualityOf(uri));
            final ByteBuffer source = kept != null ? null : this.fetch();
            // THE BLOCKS OF A DDS GO TO THE GPU AS THEY ARE, SO NOTHING DEMUXES NOR SCALES THEM
            final ImageData blocks = kept == null && DataTool.startsWith(source, 0, DDS_MAGIC) ? CodecsAPI.decode(source) : null;
            if (kept == null && blocks == null) demuxer = this.open(source);
            if (this.cancelled(serial)) return;

            final MediaInfo.Track track = blocks != null ? null : demuxer.info().video();
            if (blocks == null && track == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_NO_PICTURE) + "Failed to load the image due to no picture: " + this.source);
            this.sourceWidth = blocks != null ? blocks.width() : kept != null ? kept.sourceWidth() : track.width();
            this.sourceHeight = blocks != null ? blocks.height() : kept != null ? kept.sourceHeight() : track.height();
            if (this.sourceWidth <= 0 || this.sourceHeight <= 0)
                throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_DIMENSIONS) + "Failed to load the image due to invalid dimensions: " + this.sourceWidth + "x" + this.sourceHeight);
            this.resolveQuality(this.sourceWidth, this.sourceHeight);
            // A DDS WITHOUT DELAYS IS A SET OF TEXTURES, NOT AN ANIMATION. A REGISTERED FORMAT MAY NOT SAY HOW MANY FRAMES IT HAS
            int frames = blocks == null ? track.frameCount() : blocks.durationMs() > 0L ? blocks.frames().size() : 1;
            this.pixelFormat = blocks != null ? blocks.format() : kept != null || this.direct(track) ? track.format() : PixelFormat.BGRA;
            this.knownDuration = blocks != null ? blocks.durationMs() : demuxer.info().durationMs();
            this.applyTarget();
            Frame first = null;
            if (frames <= 0) {
                first = this.next(demuxer);
                final Frame second = first == null ? null : this.next(demuxer);
                frames = second == null ? 1 : Integer.MAX_VALUE;
                if (second != null) {
                    this.recycle(first);
                    this.recycle(second);
                    first = null;
                    demuxer = this.rewind(demuxer);
                }
            }
            this.animated = frames > 1;

            if (!this.gfx.format(this.pixelFormat, this.outWidth, this.outHeight))
                throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_TEXTURE_REFUSED) + "Failed to create the frame texture due to graphics engine refusal: " + this.pixelFormat + " " + this.outWidth + "x" + this.outHeight);
            this.uploadWidth = this.outWidth;
            this.uploadHeight = this.outHeight;

            if (this.triggerStop || Thread.currentThread().isInterrupted()) {
                this.publish(Status.STOPPED, serial);
                return;
            }
            // THE NEXT TIME IT OPENS AS TEXTURES. ONE THAT A NEWER RUN OR A stop() RETIRED WANTS NOTHING
            if (kept == null) {
                final Closeable making = blocks == null && largest ? TextureCache.make(uri, this.source.headers(), IMAGE_ACCEPT, maxWidth, maxHeight, this.gfx, source, demuxer.info()) : null;
                final boolean retired;
                synchronized (this.signals) {
                    retired = serial != this.lifecycleSerial || this.released;
                    if (!retired) this.making(making);
                }
                if (retired) IOTool.closeQuietly(making);
            } else this.making(null);

            // MODE 2: PRE-UPLOADED FRAME TEXTURES WHEN THEY FIT THE VRAM BUDGET ON A CAPABLE ENGINE.
            if (this.animated && this.shouldUseFrameTextures(frames)) {
                this.prepareTextures(demuxer, blocks, serial, startAt);
                return;
            }

            // MODE 1: STATIC IMAGE, UPLOAD AND DONE, NO LIFECYCLE THREAD. SO IS THE FIRST FRAME OF BLOCKS NO ENGINE KEEPS AS TEXTURES
            if (!this.animated || blocks != null) {
                this.animated = false;
                this.publish(Status.BUFFERING, serial);
                if (blocks != null) first = blocks.frames().get(0);
                else if (first == null) first = this.next(demuxer);
                this.showStatic(first, serial);
                return;
            }

            // MODE 3: STREAMING DECODE, HANDING THE SOURCE OFF TO THE LIFECYCLE THREAD; THE LOOP CONSUMES
            // THE RESTART POSITION AS ITS FIRST SEEK
            if (startAt >= 0) this.seekTarget = startAt;
            else if (this.speed() < 0f && this.host() == null && this.knownDuration > 0L) this.seekTarget = this.knownDuration - 1L;
            final boolean anywhere = startAt < 0L;
            final Demuxer streaming = demuxer;
            demuxer = null;
            handedOff = true;
            this.lifecycleThread = STREAM_THREADS.newThread(() -> this.playStreaming(streaming, anywhere, serial));
            this.lifecycleThread.start();
        } catch (final Exception e) {
            if (this.triggerStop || Thread.currentThread().isInterrupted()) {
                this.publish(Status.STOPPED, serial);
            } else if (this.kept != null) {
                LOGGER.warn(IT, "The kept textures do not play, showing the original: {}", this.source, e);
                back = true;
            } else {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_TXPLAYER_LIFECYCLE_LOG) + "Failed to run the image lifecycle: {}", this.source, e);
                this.fail(e, serial);
            }
        } finally {
            if (!handedOff) {
                if (this.lifecycleSerial == serial) this.clearBuffers();
                IOTool.closeQuietly(demuxer);
            }
            if (this.lifecycleSerial == serial && !back) this.lifecycleTask = null;
        }
        if (back) this.leave(startAt, true, serial);
    }

    // PREPARES AGAIN WITHOUT THE KEPT TEXTURES, FROM startAt (-1 = FROM WHERE A RUN STARTS) AND HELD IF THE PLAYER IS. THE ONES OF ANOTHER SIZE MAY BE
    // KEPT TOO, BUT AFTER A FAILURE ONLY THE ORIGINAL PLAYS
    private void leave(final long startAt, final boolean failed, final int serial) {
        synchronized (this.signals) {
            if (serial != this.lifecycleSerial || this.released) return;
            this.triggerPause |= this.paused && !this.triggerResume;
            this.triggerResume = this.triggerNextFrame = this.triggerPrevFrame = false;
            this.paused = this.loaded = false;
            this.governed = this.outside = false;
            this.startSeekMs = startAt;
            this.seekTarget = -1L;
        }
        this.original = failed;
        this.outWidth = this.outHeight = 0;
        this.prepare(serial);
    }

    // WANTS THIS COPY, OR NONE, INSTEAD OF THE ONE BEFORE, WHOSE WORK STOPS WHEN NOBODY ELSE WANTS IT
    private void making(final Closeable next) {
        synchronized (this.signals) {
            final Closeable old = this.making;
            this.making = next;
            IOTool.closeQuietly(old);
        }
    }

    private boolean cancelled(final int serial) {
        return this.released || this.triggerStop || serial != this.lifecycleSerial || Thread.currentThread().isInterrupted();
    }

    // FRAME STEPPING IS A PAUSED-ONLY CONTROL ON EVERY PLAYER: THE PASSIVE CLOCK STEPS IN PLACE, THE
    // STREAMING LOOP TAKES A TRIGGER, AND A STILL HAS NO OTHER FRAME TO SHOW
    private boolean stepFrame(final int direction) {
        if (!this.paused() || !this.animated || !this.loaded) return false;
        // A CLOCK OF THE HOST HAS TO MOVE WITH THE STEP, SO IT IS A SEEK TO THE FRAME BESIDE
        if (this.host() != null) {
            final long[] timeline = this.texTimeline;
            final long now = this.time();
            final int frame = timeline == null ? 0 : frameAt(timeline, now);
            final long start = timeline == null ? this.time : timeline[frame];
            final long target = direction < 0 ? start - 1L : timeline == null ? start + Math.max(1L, this.currentDelayMs) : frame + 1 < timeline.length ? timeline[frame + 1] : this.knownDuration;
            return target >= 0L && target < this.knownDuration && this.seek(target);
        }
        if (this.texTimeline != null) return this.stepTexture(direction);
        final Thread lifecycle = this.lifecycleThread;
        if (lifecycle == null || !lifecycle.isAlive() || (direction < 0 && this.time <= 0L)) return false;
        if (direction > 0) this.triggerNextFrame = true;
        else this.triggerPrevFrame = true;
        this.wake();
        return true;
    }

    // MODE 1: STATIC IMAGE
    // ONE FRAME IS UPLOADED ONCE. NO LIFECYCLE THREAD IS NEEDED: THE GFX HANDLE REMAINS LIVE UNTIL STOP/RELEASE.
    private void showStatic(final Frame frame, final int serial) throws IOException {
        if (frame == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_NO_FRAMES) + "Failed to decode the image due to no frames: " + this.source);
        this.upload(frame);
        this.currentFrameIndex = 0;
        this.currentDelayMs = 0L;
        this.time = 0L;
        // ARM THE DISPLAY CLOCK BEFORE loaded IS SET, SO knownDuration/staticTimed ARE
        // ALREADY CORRECT THE INSTANT A CALLER OBSERVES IT (NO WINDOW REPORTING THE DURATION OF THE SOURCE).
        this.armStaticClock();
        this.loaded = true;
        this.playable = true;
        // IT DOES NOT PLAY BACKWARDS. FROM HERE ON speed(float) REFUSES IT
        if (this.ownSpeed() < 0f) this.unreverse();
        this.resolveInitialStatus(serial);
        LOGGER.debug(IT, "Loaded: {} ({}x{}, static, cache/threadless{})",
                this.source, this.sourceWidth, this.sourceHeight,
                this.staticTimed ? ", displayTime=" + this.displayTimeMs + "ms" : "");
    }

    // ARMS THE STATIC DISPLAY CLOCK WHEN displayTime(ms>0) WAS SET: THE STILL IMAGE RIDES THE
    // PASSIVE clock (knownDuration = displayTimeMs) AND texTime() TRANSITIONS IT TO ENDED.
    private void armStaticClock() {
        final long display = this.displayTimeMs;
        this.staticTimed = display > 0L;
        if (!this.staticTimed) {
            this.knownDuration = 0L; // UNLIMITED STATIC REPORTS NO DURATION
            return;
        }
        this.knownDuration = display;
        synchronized (this.clock) {
            this.clockBase = 0L;
            this.wallBase = nowMs();
        }
    }

    // MODE 2: PRE-UPLOADED FRAME TEXTURES + PASSIVE CLOCK
    // ALL FRAMES ARE DECODED UP FRONT AND UPLOADED AS PER-FRAME TEXTURES. NO THREAD EXISTS:
    // texture() RESOLVES THE DISPLAYED FRAME FROM ELAPSED TIME ON EVERY CALL, SO PLAYBACK COSTS
    // ZERO UPLOADS, ZERO WAKEUPS, AND HAS NO SLEEP DRIFT.

    // ELIGIBLE WHEN THE FRAME SET AT THE UPLOAD TARGET FITS THE CONFIGURED VRAM BUDGET, THE FRAME
    // COUNT IS KNOWN AND SANE, AND THE GFX BACKEND SUPPORTS THE PATH.
    private boolean shouldUseFrameTextures(final int frames) {
        if (frames <= 1 || frames > MAX_FRAME_TEXTURES || !this.gfx.preload()) return false;
        final long budget = DataTool.megabytes(Math.max(0L, WaterMediaConfig.player.tx.texturesBudget));
        // RGBA8 PER FRAME AT THE UPLOAD TARGET REGARDLESS OF THE SOURCE LAYOUT, BUT BLOCKS TAKE WHAT THEY WEIGH; THE FRAMES ARE SHRUNK AS THEY
        // DECODE, SO THE MEMORY PEAK FOLLOWS THE SAME TARGET AND ONE CHECK COVERS VRAM AND DECODE ALIKE.
        final long bytes = this.pixelFormat.compressed() ? this.pixelFormat.frameBytes(this.outWidth, this.outHeight, 8) : (long) this.outWidth * this.outHeight * 4L;
        return bytes <= budget / frames;
    }

    private void prepareTextures(final Demuxer demuxer, final ImageData blocks, final int serial, final long startAt) throws IOException {
        this.publish(Status.BUFFERING, serial);
        // SHRUNK WHILE DECODING: THE RETAINED SET, ITS PEAK MEMORY AND THE BULK UPLOAD FOLLOW THE TARGET SIZE. A SOURCE WITH MORE FRAMES THAN IT
        // SAYS STOPS AT WHAT THE BUDGET WAS CHECKED FOR
        final List<Frame> frames = new ArrayList<>();
        if (blocks == null && !this.shrunk && (this.outWidth != this.sourceWidth || this.outHeight != this.sourceHeight)) {
            demuxer.resample(Resampler.frames(this.pixelFormat, this.outWidth, this.outHeight));
            this.shrunk = true;
        }
        if (blocks != null) frames.addAll(blocks.frames());
        else for (Frame frame; frames.size() < MAX_FRAME_TEXTURES && !this.cancelled(serial) && (frame = this.next(demuxer)) != null;) frames.add(frame);
        if (this.cancelled(serial)) {
            this.publish(Status.STOPPED, serial);
            return;
        }
        // ONE FRAME (E.G. APNG WITH A SINGLE FCTL) FALLS BACK TO STATIC SEMANTICS RATHER THAN BUILDING A CLOCK FOR NOTHING, AND A
        // TRUNCATED ANIMATION WITHOUT ANY FAILS THERE
        if (frames.size() <= 1) {
            this.animated = false;
            this.showStatic(frames.isEmpty() ? null : frames.get(0), serial);
            return;
        }

        if (!this.gfx.preload(frames.stream().map(Frame::pixels).toArray(ByteBuffer[]::new)))
            throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_PRELOAD_REFUSED) + "Failed to create the preloaded frame textures due to GFXEngine refusal: " + this.source);
        this.gfx.frame(0);

        // BUILD THE CUMULATIVE TIMELINE THAT DRIVES THE PASSIVE CLOCK
        final long[] delays = new long[frames.size()];
        final long[] timeline = new long[frames.size()];
        long total = 0L;
        for (int i = 0; i < timeline.length; i++) {
            delays[i] = frames.get(i).durationMs();
            timeline[i] = total;
            total += Math.max(1L, delays[i]);
        }
        this.knownDuration = total;
        this.currentFrameIndex = 0;
        this.currentDelayMs = delays[0];
        synchronized (this.clock) {
            this.clockBase = startAt >= 0 ? Math.min(startAt, total - 1L) : this.speed() < 0f ? total : 0L;
            this.wallBase = nowMs();
        }
        this.texDelays = delays;
        this.texTimeline = timeline;
        this.loaded = true;
        this.playable = true;
        this.resolveInitialStatus(serial);

        LOGGER.debug(IT, "Loaded: {} ({}x{}, {} frame textures, passive clock, duration={}ms)",
                this.source, this.sourceWidth, this.sourceHeight, timeline.length, this.knownDuration);
    }

    // RESOLVES THE PASSIVE-CLOCK MEDIA TIME, FOLDING LOOP WRAPS AND THE ENDED TRANSITION.
    // SHARED BY MODE 2 FRAME TEXTURES AND THE TIMED-STATIC DISPLAY CLOCK.
    private long texTime() {
        final long result;
        synchronized (this.clock) {
            final long duration = Math.max(1L, this.knownDuration);
            long t = this.clockBase;
            final float speed = this.pace();
            if (this.status == Status.PLAYING && !this.outside) t += (long) ((nowMs() - this.wallBase) * speed);
            // BACKWARDS THE END IS WHERE IT STARTS FROM AND 0 WHERE IT ENDS
            final boolean backwards = speed < 0f;
            if (backwards ? t >= 0L : t < duration) return Math.min(t, duration);
            // A TIMED STILL NEVER LOOPS: ITS WINDOW ENDS THE DISPLAY REGARDLESS OF repeat()
            if (this.repeat() && !this.staticTimed) {
                t = Math.floorMod(t, duration);
                this.clockBase = t;
                this.wallBase = nowMs();
                return t;
            }
            // A CLOCK OF THE HOST NEVER ENDS THE DISPLAY: THE LAST FRAME STAYS UNTIL IT GOES BACK
            final long end = backwards ? 0L : duration;
            if (this.host() != null && !this.staticTimed) return end;
            this.clockBase = end;
            this.wallBase = nowMs();
            synchronized (this.signals) {
                if (this.status == Status.PLAYING) {
                    this.status = Status.ENDED;
                    this.queueStatus(Status.PLAYING, Status.ENDED);
                }
            }
            result = end;
        }
        // HEARD OUTSIDE THE clock LOCK SO A LISTENER RE-ENTERING THE PLAYER CANNOT DEADLOCK
        this.deliverStatus();
        return result;
    }

    // HOW FAST THE PASSIVE CLOCK RUNS: A STILL TAKES NO SPEED FROM THE CLOCK OF THE HOST
    private float pace() { return this.staticTimed ? this.ownSpeed() : this.speed(); }

    // A TIME OF THE PASSIVE CLOCK WITHOUT THE LAPS NOBODY LOOKED AT, OR AT THE END IT RAN PAST. THE STREAM COUNTS ITS OWN
    private long within(final long timeMs) {
        if (this.animated && this.texTimeline == null) return timeMs;
        return fold(timeMs, Math.max(1L, this.knownDuration), this.repeat() && !this.staticTimed, this.speed() < 0f);
    }

    private boolean stepTexture(final int direction) {
        final long[] timeline = this.texTimeline;
        if (timeline == null) return false;
        synchronized (this.clock) {
            final int idx = frameAt(timeline, Math.min(this.clockBase, this.knownDuration - 1L));
            final int target = MathUtil.clamp(idx + direction, 0, timeline.length - 1);
            if (target == idx) return false; // ALREADY AT THE FIRST/LAST FRAME, NOTHING TO STEP TO
            this.clockBase = timeline[target];
            this.wallBase = nowMs();
            this.currentFrameIndex = target;
            this.currentDelayMs = delayAt(this.texDelays, target);
        }
        return true;
    }

    // MODE 3: STREAMING DECODE WITH PREFETCH
    // WHILE A FRAME IS DISPLAYED THE LOOP DECODES AHEAD INTO A BOUNDED QUEUE, AND AN EMPTY QUEUE ENTERS BUFFERING, REFILLS A SMALL BATCH AND
    // RESUMES. SEEK, LOOP AND STEP-BACKWARDS REWIND THE SOURCE AND DECODE FORWARD, BECAUSE ANIMATED FRAMES DEPEND ON PRIOR ONES

    // WRAPS playStream(...) WITH FIRST-FRAME PUBLISH AND SOURCE LIFECYCLE.
    // anywhere SAYS THAT NOBODY ASKED FOR A PLACE, SO IT STARTS FROM THE END ITS DIRECTION STARTS FROM
    private void playStreaming(final Demuxer demuxer, final boolean anywhere, final int serial) {
        final Demuxer[] open = { demuxer };
        final long startAt = this.seekTarget;
        boolean back = false, failed = false;
        try {
            this.publish(Status.BUFFERING, serial);
            this.clearBuffers();
            // A RUN THAT STARTS BACKWARDS SHOWS ITS FIRST FRAME ONLY WHEN IT GETS THERE
            final long startMs = this.speed() < 0f && this.host() == null ? this.seekTarget : -1L;
            final Frame first = startMs >= 0L ? null : this.next(demuxer);
            if (startMs >= 0L) {
                this.seekTarget = -1L;
                this.showBack(open, startMs);
                if (this.rewind.shown == 0L) throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_BACK_NO_FRAMES) + "Failed to decode the image backwards due to no frames: " + this.source);
            } else if (first == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_STREAM_NO_FRAMES) + "Failed to decode the image due to no frames: " + this.source);
            if (first != null) this.show(first, 0L);
            this.loaded = true;
            this.playable = true;
            this.readerExhausted = false;
            this.aligned = false;
            // IT TURNED WHILE IT LOADED, AND WITHOUT A KNOWN END IT CANNOT START BACKWARDS
            if (anywhere && this.host() == null && startAt >= 0L != this.speed() < 0f) {
                if (this.knownDuration > 0L) this.seekTarget = startAt >= 0L ? 0L : this.knownDuration - 1L;
                else this.unreverse();
            }
            this.resolveInitialStatus(serial);
            LOGGER.debug(IT, "Loaded: {} ({}x{}, animated, duration={}ms, prefetch<={})",
                    this.source, this.sourceWidth, this.sourceHeight, this.knownDuration, this.prefetchMax);
            back = this.playStream(open, serial);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            if (this.triggerStop) this.publish(Status.STOPPED, serial);
        } catch (final Exception e) {
            if (this.triggerStop || Thread.currentThread().isInterrupted()) {
                this.publish(Status.STOPPED, serial);
            } else if (this.kept != null) {
                LOGGER.warn(IT, "The kept textures stopped playing, going on with the original: {}", this.source, e);
                back = failed = true;
            } else {
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_TXPLAYER_STREAM_LIFECYCLE_LOG) + "Failed to run the image lifecycle: {}", this.source, e);
                this.fail(e, serial);
            }
        } finally {
            this.turnForward(open);
            if (this.lifecycleSerial == serial) this.clearBuffers();
            IOTool.closeQuietly(open[0]);
        }
        if (back) this.leave(this.seekTarget >= 0L ? this.seekTarget : this.loaded ? this.time : startAt, failed, serial);
    }

    // STREAMING PLAYBACK LOOP. DRIVES THE ANIMATION CLOCK, PREFETCHES AHEAD, AND ABSORBS PAUSE / SEEK / STEP TRIGGERS WITHOUT LEAKING DECODE WORK. A
    // SOURCE THAT CANNOT GO BACK IS OPENED AGAIN, WHICH REPLACES THE ONE IN open. TRUE WHEN THE KEPT TEXTURES ARE NO LONGER OF THE SIZE WANTED
    private boolean playStream(final Demuxer[] open, final int serial) throws InterruptedException, IOException {
        while (!Thread.currentThread().isInterrupted()) {
            // HOT scale/LOD CHANGES: FRAMES DECODED FROM NOW ON SCALE TO THE NEW TARGET, FRAMES ALREADY QUEUED KEEP
            // THEIR SIZE AND DRAIN FIRST (upload RECONFIGURES THE ENGINE WHEN THE SIZE FLIPS)
            if (this.rewind == null) this.applyTarget();

            // STOP
            if (this.triggerStop) {
                this.triggerStop = false;
                this.publish(Status.STOPPED, serial);
                return false;
            }
            // BLOCKS DO NOT SCALE
            if (this.kept != null && (this.outWidth != scaled(this.sourceWidth, this.scaleWidth, this.lod.percent()) || this.outHeight != scaled(this.sourceHeight, this.scaleHeight, this.lod.percent()))) return true;
            this.followHost();

            // PAUSE / RESUME. STRAY TRIGGERS ARE CLEARED SO SIGNAL WAITS NEVER SPIN.
            if (this.triggerPause && !this.paused) {
                this.moveClock(this.streamTime());
                this.paused = true;
                this.triggerPause = false;
                this.publish(Status.PAUSED, serial);
                // TRIM SPARE FRAMES WHILE PAUSED, WHILE THE QUEUE AND THE IN-FLIGHT ONES STAY
                synchronized (this.spares) {
                    this.spares.clear();
                }
            }
            if (this.triggerResume) {
                this.triggerResume = false;
                // A PAUSE TAKEN BACK BEFORE THIS LOOP SAW IT MAY HAVE LEFT IT BUFFERING
                if (this.paused || this.status == Status.BUFFERING) {
                    this.moveClock(this.streamTime());
                    this.paused = false;
                    this.publish(Status.PLAYING, serial);
                }
            }
            if (this.triggerPause && this.paused) this.triggerPause = false;
            if (!this.paused) {
                this.triggerNextFrame = false;
                this.triggerPrevFrame = false;
            }

            // A CHANGE OF DIRECTION STAYS ON THE FRAME SHOWN, WHICH IS THE ONE OF THE CLOCK
            final boolean backwards = this.rate() < 0f;
            if (backwards != (this.rewind != null) && this.seekTarget < 0L) {
                final long at = MathUtil.clamp(this.streamTime(), 0L, this.knownDuration > 0L ? this.knownDuration : Long.MAX_VALUE);
                if (backwards) this.showBack(open, at);
                else {
                    this.turnForward(open);
                    this.goTo(open, at);
                }
                this.moveClock(at);
            }

            // SEEK BY DECODING FORWARD TO THE TARGET, FROM THE FIRST FRAME WHEN IT IS BEHIND
            final long target = this.seekTarget;
            if (target >= 0) {
                this.seekTarget = -1L;
                try {
                    if (backwards) this.showBack(open, target);
                    else {
                        this.turnForward(open);
                        this.goTo(open, target);
                    }
                } catch (final IOException | RuntimeException e) {
                    // THE ORIGINAL OF KEPT TEXTURES THAT DO NOT READ STILL GOES THERE
                    if (this.seekTarget < 0L) this.seekTarget = target;
                    throw e;
                }
                if (this.governed) this.moveClock(target);
                if (this.paused) { this.awaitSignal(this.pauseWaitMs()); continue; }
            }

            // PAUSED FRAME STEPPING: THE CLOCK IS STOPPED AND PREFETCH IS INACTIVE.
            if (this.paused) {
                if (this.triggerNextFrame) {
                    this.triggerNextFrame = false;
                    final long after = this.time + Math.max(1L, this.currentDelayMs);
                    if (this.rewind != null && (this.knownDuration <= 0L || after < this.knownDuration)) this.showBack(open, after);
                    final Frame next = this.rewind != null ? null : this.pop(open[0]);
                    if (next != null) this.show(next, this.time + this.currentDelayMs);
                }
                if (this.triggerPrevFrame) {
                    this.triggerPrevFrame = false;
                    if (this.time > 0L && this.rewind != null) this.showBack(open, this.time - 1L);
                    else if (this.time > 0L) this.goTo(open, this.time - 1L);
                }
                this.awaitSignal(this.pauseWaitMs());
                continue;
            }

            if (this.rewind != null) {
                if (this.playBack(open, serial)) return false;
                continue;
            }

            // DISPLAY WINDOW: DECODE AHEAD, THEN WAIT OUT THE REMAINDER. IT IS READ FROM THE CLOCK EACH TIME, SO A speed(float) CHANGE (WHICH CALLS
            // wake()) RESCALES THIS FRAME INSTEAD OF ONLY TAKING EFFECT NEXT FRAME. SEEK/PAUSE/STOP ALSO SIGNAL THE WAIT.
            final long advanced = this.time + Math.max(1L, this.currentDelayMs);
            this.fillQueueUntil(open[0], nowMs() + Math.max(1L, this.waitMs(advanced)));
            for (long remaining; !Thread.currentThread().isInterrupted() && !this.signaled() && this.rate() > 0f && (remaining = this.waitMs(advanced)) > 0L;) {
                this.awaitSignal(this.host() != null ? Math.min(remaining, HOST_POLL_MS) : remaining);
                this.followHost();
            }
            if (this.signaled() || this.rate() < 0f) continue; // RE-ENTER WITHOUT ADVANCING

            // ADVANCE BY POPPING A QUEUED FRAME OR STALLING TO BUFFERING AND REFILLING
            Frame next = this.prefetchQueue.pollFirst();
            if (next == null && !this.readerExhausted) {
                // DECODING FELL BEHIND, SO SWITCH TO BUFFERING, REFILL, THEN RESUME. THE CLOCK OF THE PLAYER WAITS, THE ONE OF THE HOST DOES NOT
                final long at = this.streamTime();
                this.publish(Status.BUFFERING, serial);
                this.moveClock(at);
                if (ThreadTool.tryAcquire(DECODE_PERMITS, REFILL_PERMIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    try {
                        while (this.prefetchQueue.size() < this.prefetchRefill && !this.readerExhausted) {
                            if (!this.queueNextFrame(open[0])) break;
                        }
                    } finally {
                        DECODE_PERMITS.release();
                    }
                }
                if (!this.governed) this.moveClock(advanced);
                this.buffered(serial);
                this.followHost();
                if (this.signaled() || this.rate() < 0f) continue;
                next = this.prefetchQueue.pollFirst();
            }

            if (next != null) {
                // A FRAME WHOSE WINDOW ALREADY PASSED IS DROPPED WHILE A LATER ONE IS READY
                long start = advanced;
                while (!this.prefetchQueue.isEmpty() && this.streamTime() >= start + Math.max(1L, next.durationMs())) {
                    start += Math.max(1L, next.durationMs());
                    this.recycle(next);
                    next = this.prefetchQueue.pollFirst();
                }
                this.show(next, start);
                continue;
            }

            // NO FRAME AVAILABLE MEANS THE END, WHERE THE NEXT ROUND KEEPS WHAT THE CLOCK RAN PAST IT
            if (this.knownDuration <= 0L) this.knownDuration = advanced;
            if (this.repeat()) {
                final long over = Math.floorMod(this.streamTime() - advanced, advanced);
                open[0] = this.rewind(open[0]);
                final Frame first = this.next(open[0]);
                if (first != null) {
                    this.show(first, 0L);
                    this.moveClock(over);
                    continue;
                }
            } else if (this.governed) {
                // A CLOCK OF THE HOST NEVER ENDS THE ANIMATION: THE LAST FRAME STAYS UNTIL IT GOES BACK (SEE followHost)
                this.awaitSignal(HOST_POLL_MS);
                continue;
            }
            this.time = advanced;
            this.publish(Status.ENDED, serial);
            return false;
        }
        if (this.triggerStop) {
            this.triggerStop = false;
            this.publish(Status.STOPPED, serial);
        }
        return false;
    }

    // ONE STEP OF THE STREAM BACKWARDS: THE FRAME BEFORE THE ONE SHOWN AS SOON AS THE CLOCK LEAVES THAT ONE. RETURNS WHETHER THE RUN ENDED
    private boolean playBack(final Demuxer[] open, final int serial) throws InterruptedException, IOException {
        final Rewind rewind = this.rewind;
        FrameQueue.Slot<Frame> slot = rewind.peek();
        if (slot == null && !rewind.over()) {
            // DECODING FELL BEHIND: THE CLOCK OF THE PLAYER WAITS, THE ONE OF THE HOST DOES NOT
            final long at = this.streamTime();
            this.publish(Status.BUFFERING, serial);
            this.moveClock(at);
            while ((slot = rewind.peek()) == null && !rewind.over() && !this.signaled() && !Thread.currentThread().isInterrupted()) {
                this.awaitSignal(HOST_POLL_MS);
                this.followHost();
            }
            if (!this.governed) this.moveClock(at);
            this.buffered(serial);
            if (this.signaled() || this.rate() > 0f) return false;
        }
        if (slot == null) {
            rewind.check();
            // THE FIRST FRAME IS SHOWN: IT STAYS UNTIL THE CLOCK PASSES 0
            for (long left; (left = this.streamTime()) > 0L && !this.signaled() && this.rate() < 0f && !Thread.currentThread().isInterrupted();) {
                this.awaitSignal(Math.min((long) Math.ceil(left / (double) -this.rate()), this.host() != null ? HOST_POLL_MS : PAUSE_WAIT_MS));
                this.followHost();
            }
            if (this.signaled() || this.rate() > 0f || Thread.currentThread().isInterrupted()) return false;
            // WITHOUT A KNOWN END THERE IS NOWHERE TO JUMP TO
            if (this.repeat() && this.knownDuration > 0L) {
                final long at = Math.floorMod(this.streamTime(), this.knownDuration);
                this.showBack(open, this.governed && at > 0L ? at : this.knownDuration - 1L);
                this.moveClock(at == 0L ? this.knownDuration : at);
                return false;
            }
            if (this.governed) {
                // A CLOCK OF THE HOST NEVER ENDS THE ANIMATION: THE FIRST FRAME STAYS UNTIL IT GOES BACK (SEE followHost)
                this.awaitSignal(HOST_POLL_MS);
                return false;
            }
            this.time = 0L;
            this.publish(Status.ENDED, serial);
            return true;
        }

        // ITS LAST INSTANT IS THE FIRST ONE OF THE FRAME SHOWN, WHOSE TIME THE CLOCK HAS TO LEAVE
        final long last = -slot.ptsMs();
        for (long left; (left = this.streamTime() - last) > 0L && !this.signaled() && this.rate() < 0f && !Thread.currentThread().isInterrupted();) {
            this.awaitSignal(Math.min((long) Math.ceil(left / (double) -this.rate()), this.host() != null ? HOST_POLL_MS : PAUSE_WAIT_MS));
            this.followHost();
        }
        if (this.signaled() || this.rate() > 0f || Thread.currentThread().isInterrupted()) return false;
        // A FRAME WHOSE WINDOW ALREADY PASSED IS DROPPED WHILE A LATER ONE IS READY
        rewind.pass(this.streamTime());
        for (FrameQueue.Slot<Frame> next; (next = rewind.peekNext()) != null && this.streamTime() <= -next.ptsMs(); slot = next) this.recycle(rewind.take().frame());
        rewind.take();
        this.show(slot.frame(), 1L - slot.ptsMs() - slot.durationMs());
        rewind.shown++;
        return false;
    }

    // LEAVES BUFFERING, UNLESS A PAUSE OR A STOP IS ABOUT TO SAY WHERE TO
    private void buffered(final int serial) {
        if (!this.triggerPause && !this.triggerStop) this.publish(this.paused ? Status.PAUSED : Status.PLAYING, serial);
    }

    // SHOWS THE FRAME OF A TIME AND GOES ON BACKWARDS FROM IT, OR FROM THE LAST ONE WHEN THAT TIME IS PAST IT
    private void showBack(final Demuxer[] open, final long timeMs) throws IOException {
        if (this.rewind == null) {
            for (final Frame queued: this.prefetchQueue) this.recycle(queued);
            this.prefetchQueue.clear();
            this.rewind = new Rewind(open[0]);
            this.rewind.thread.start();
        }
        final Rewind rewind = this.rewind;
        rewind.go(timeMs);
        FrameQueue.Slot<Frame> slot;
        while ((slot = rewind.peek()) == null && !rewind.over() && !this.triggerStop && !Thread.currentThread().isInterrupted()) this.awaitWake();
        rewind.check();
        if (slot != null) {
            rewind.take();
            this.show(slot.frame(), 1L - slot.ptsMs() - slot.durationMs());
            rewind.shown++;
        }
        if (!this.governed) this.moveClock(slot == null ? timeMs : Math.min(timeMs, 1L - slot.ptsMs()));
    }

    // ENDS THE THREAD THAT DECODES BACKWARDS AND TAKES THE SOURCE BACK, WHICH IS LEFT NOBODY KNOWS WHERE: ONLY A SEEK GOES ON WITH IT
    private void turnForward(final Demuxer[] open) {
        final Rewind rewind = this.rewind;
        if (rewind == null) return;
        rewind.close();
        open[0] = rewind.demuxer;
        this.rewind = null;
        this.spareMax = this.prefetchMax + POOL_SPARE;
        this.readerExhausted = true;
    }

    // KEEPS THE STREAM WHERE THE CLOCK OF THE HOST IS, WITHOUT ANY LOCK: IT DECIDES THE PAUSE, A JUMP PAST THE TOLERANCE IS A SEEK AND A SMALLER ONE
    // MOVES THE CLOCK OF THE PLAYER
    private void followHost() {
        final Host host = this.host();
        if (host != this.followed) {
            this.followed = host;
            this.correction = new Correction();
            this.aligned = false;
            this.governed = this.outside = false;
        }
        if (host == null) return;
        final Reading reading = host.read();
        if (reading == null) return;
        final boolean held = reading.speed() == 0f;
        this.hold(held);
        final long duration = this.knownDuration;
        final boolean governs = duration > 0L && this.canSeek();
        if (governs && !this.governed) this.moveClock(this.streamTime());
        this.governed = governs;
        this.outside = governs && reading.outside(duration, this.repeat());
        if (!governs || this.seekTarget >= 0L) return;

        final boolean repeat = this.repeat();
        final long loop = repeat ? duration : 0L;
        final long local = this.streamTime();
        final long away = circular(reading.at(0L, duration, repeat) - local, loop);
        if (!this.aligned) {
            this.aligned = true;
            if (Math.abs(away) > this.tolerance()) {
                this.seekTo(reading.at(0L, duration, repeat));
                return;
            }
        }
        // PAST ITS LAST FRAME, WHICH BACKWARDS IS THE FIRST, ONLY A SEEK HAS PICTURES AGAIN
        final boolean lost = !repeat && (this.rewind == null ? this.readerExhausted && this.prefetchQueue.isEmpty() && local + away < this.time
                : this.rewind.over() && this.rewind.peek() == null && local + away >= this.time + Math.max(1L, this.currentDelayMs));
        if (this.correction.correct(ahead -> reading.at(ahead, duration, repeat), loop, !held, lost, !held ? 0L : this.outside ? 1L : Math.max(1L, this.currentDelayMs)) && !held) this.moveClock(local + away);
    }

    // THE MEDIA TIME OF THE STREAM
    private long streamTime() {
        synchronized (this.clock) {
            return this.mediaTime();
        }
    }

    // THE TIME OF THE RUNNING SEGMENT. CALL IT UNDER clock
    private long mediaTime() { return this.status == Status.PLAYING && !this.outside ? this.clockBase + (long) ((nowMs() - this.wallBase) * (double) this.rate()) : this.clockBase; }

    // HOW FAST THE STREAM RUNS: A CLOCK OF THE HOST THAT GOES BACK SAYS NOTHING TO AN ANIMATION WHOSE LENGTH NOBODY KNOWS YET, WHICH PLAYS FORWARD
    private float rate() {
        final float speed = this.speed();
        return speed < 0f && this.host() != null && !this.governed ? 1.0f : speed;
    }

    private void moveClock(final long timeMs) {
        synchronized (this.clock) {
            this.clockBase = timeMs;
            this.wallBase = nowMs();
        }
    }

    // THE WALL TIME UNTIL THE CLOCK REACHES mediaMs, 0 ONCE THERE. ONE THAT RUNS BACKWARDS NEVER DOES AND IS ASKED AGAIN SOON
    private long waitMs(final long mediaMs) {
        final long left = mediaMs - this.streamTime();
        final float speed = this.rate();
        return left <= 0L ? 0L : speed <= 0f ? HOST_POLL_MS : (long) Math.ceil(left / (double) speed);
    }

    private long pauseWaitMs() { return this.host() != null ? HOST_POLL_MS : PAUSE_WAIT_MS; }

    // UPLOADS A FRAME THAT STARTS AT startMs. A CLOCK THAT IS NOT OF THE HOST STOPS THERE WHILE NOTHING PLAYS
    private void show(final Frame frame, final long startMs) {
        this.currentDelayMs = frame.durationMs();
        this.time = startMs;
        this.upload(frame);
        if (!this.governed && this.status != Status.PLAYING) this.moveClock(startMs);
    }

    // SHOWS THE FRAME OF A TIME: AHEAD OF THE CURRENT ONE IT ONLY DECODES FORWARD, OTHERWISE FROM THE FIRST FRAME
    private void goTo(final Demuxer[] open, final long targetMs) throws IOException {
        Frame frame = null;
        long start = 0L;
        if (targetMs >= this.time && !this.readerExhausted) {
            start = this.time;
            long delay = Math.max(1L, this.currentDelayMs);
            while (start + delay <= targetMs) {
                final Frame next = this.pop(open[0]);
                if (next == null) break;
                if (frame != null) this.recycle(frame);
                frame = next;
                start += delay;
                delay = Math.max(1L, next.durationMs());
            }
        } else {
            for (final Frame queued: this.prefetchQueue) this.recycle(queued);
            this.prefetchQueue.clear();
            this.readerExhausted = false;
            if (!open[0].seek(targetMs)) open[0] = this.reopen(open[0]);
            frame = this.next(open[0]);
            start = frame == null || frame.timeMs() == Frame.NO_TIME ? 0L : frame.timeMs();
            // A SOURCE THAT DOES NOT SEEK STARTS OVER, AND ONE SOUGHT PAST ITS LAST FRAME HAS NONE LEFT
            if (frame == null) {
                open[0] = this.rewind(open[0]);
                frame = this.next(open[0]);
            }
            for (Frame next; frame != null && start + Math.max(1L, frame.durationMs()) <= targetMs && (next = this.pop(open[0])) != null;) {
                start += Math.max(1L, frame.durationMs());
                this.recycle(frame);
                frame = next;
            }
        }
        if (frame != null) this.show(frame, start);
        if (!this.governed) this.moveClock(this.time);
    }

    // DECODES AHEAD UNTIL THE DEADLINE OR QUEUE LIMIT, LEAVING A SMALL SAFETY MARGIN.
    // THE SHARED PERMIT POOL BOUNDS HOW MANY PLAYERS DECODE CONCURRENTLY.
    private void fillQueueUntil(final Demuxer demuxer, final long deadlineMs) throws IOException {
        if (this.readerExhausted || this.prefetchQueue.size() >= this.prefetchMax) return;
        final long budget = deadlineMs - nowMs() - PREFETCH_SAFETY_MARGIN_MS;
        if (budget <= 0L) return;
        if (!ThreadTool.tryAcquire(DECODE_PERMITS, budget, TimeUnit.MILLISECONDS)) return;
        try {
            while (this.prefetchQueue.size() < this.prefetchMax && !this.readerExhausted) {
                if (deadlineMs - nowMs() <= PREFETCH_SAFETY_MARGIN_MS) break;
                if (!this.queueNextFrame(demuxer)) break;
            }
        } finally {
            DECODE_PERMITS.release();
        }
    }

    // DECODES ONE FRAME INTO THE PREFETCH QUEUE AND RETURNS FALSE AT THE END.
    private boolean queueNextFrame(final Demuxer demuxer) throws IOException {
        final Frame frame = this.readerExhausted ? null : this.next(demuxer);
        if (frame != null) this.prefetchQueue.offerLast(frame);
        else this.readerExhausted = true;
        return frame != null;
    }

    // THE NEXT FRAME, QUEUED OR DECODED NOW, OR NULL AT THE END
    private Frame pop(final Demuxer demuxer) throws IOException {
        final Frame queued = this.prefetchQueue.pollFirst();
        if (queued != null) return queued;
        final Frame frame = this.readerExhausted ? null : this.next(demuxer);
        if (frame == null) this.readerExhausted = true;
        return frame;
    }

    // SHARED: SOURCE LIFECYCLE
    // THE WHOLE SOURCE, FROM THE CACHE WHEN IT IS THERE
    private ByteBuffer fetch() throws IOException {
        final URI uri = this.source.uri(this.quality);
        super.quality(this.source.qualityOf(uri));
        final long maxBytes = DataTool.megabytes(Math.max(1L, WaterMediaConfig.codecs.maxImageSourceSize));
        try {
            final NetworkCache.CachedBytes bytes = NetworkCache.read(uri, this.source.headers(), IMAGE_ACCEPT, maxBytes,
                    WaterMediaConfig.player.tx.cache);
            if (this.released || this.triggerStop || Thread.currentThread().isInterrupted())
                throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_CANCELLED) + "Failed to load the image due to cancellation");
            return ByteBuffer.wrap(bytes.bytes());
        } catch (final Throwable t) {
            if (t instanceof final IOException io) throw io;
            if (t instanceof final RuntimeException re) throw re;
            throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_OPEN_SOURCE) + "Failed to open the image source: " + uri, t);
        }
    }

    // MRL ALREADY TYPED THE SOURCE (CONTENT-TYPE OR, FOR AMBIGUOUS MIMES, A BYTE SNIFF) AND THE DECODER VALIDATES THE
    // BYTES, SO THE SERVER'S CONTENT-TYPE IS IGNORED: IT WOULD REJECT IMAGES SERVED AS application/octet-stream OR text/xml
    private Demuxer open(final ByteBuffer source) throws IOException {
        final Demuxer demuxer = CodecsAPI.demuxer(source);
        final MediaInfo.Track track = demuxer.info().video();
        // DECODERS DELIVER BGRA EXCEPT GRAYSCALE JPEG, WHICH STAYS ONE LUMA BYTE PER PIXEL FOR THE GPU ENGINES. WHAT THE ENGINE DECLINES (GRAY ON
        // AWT/JavaFX) OR THE FORMAT DOES NOT SAY COMES CONVERTED, LIKE FFMediaPlayer'S sws FALLBACK
        if (track != null && !this.direct(track)) demuxer.resample(Resampler.frames(PixelFormat.BGRA));
        return demuxer;
    }

    // WHETHER THE ENGINE TAKES THE FRAMES OF A TRACK AS ITS DECODER DELIVERS THEM, IN ONE PLANE OF 8-BIT SAMPLES THE TARGET SIZE CAN SCALE
    private boolean direct(final MediaInfo.Track track) {
        final PixelFormat format = track.format();
        return format != null && track.bits() == 8 && format.planes() == 1 && DataTool.scalable(format) && this.gfx.supports(format);
    }

    private Demuxer reopen(final Demuxer demuxer) throws IOException {
        demuxer.close();
        return this.open(this.fetch());
    }

    // GOES BACK TO THE FIRST FRAME IN PLACE WHEN THE SOURCE CAN, WHICH AVOIDS READING IT AGAIN ON EVERY LOOP; OTHERWISE OPENS IT AGAIN.
    private Demuxer rewind(final Demuxer demuxer) throws IOException {
        for (final Frame queued: this.prefetchQueue) this.recycle(queued);
        this.prefetchQueue.clear();
        this.readerExhausted = false;
        return demuxer.seek(0L) ? demuxer : this.reopen(demuxer);
    }

    // DECODES THE NEXT FRAME AT THE UPLOAD SIZE INTO A SPARE OF THE POOL, OR RETURNS NULL AT THE END
    private Frame next(final Demuxer demuxer) throws IOException {
        // THE LATEST SPARE HOLDS THE MOST RECENT FRAME, SO IT HAS THE LEAST TO TAKE
        Frame spare = null;
        synchronized (this.spares) {
            while (spare == null && !this.spares.isEmpty()) {
                final Frame candidate = this.spares.pollLast();
                if (candidate.pixels().remaining() == this.bufferByteSize) spare = candidate;
            }
        }
        if (this.shrunk || this.outWidth == this.sourceWidth && this.outHeight == this.sourceHeight) {
            this.full = null;
            final Frame frame = spare == null ? demuxer.frame() : demuxer.frame(spare);
            if (frame == null && spare != null) this.recycle(spare);
            if (frame == null || frame.pixels().isDirect()) return frame;
            // THE ENGINES TAKE DIRECT MEMORY AND A REGISTERED DECODER MAY NOT DELIVER IT
            final ByteBuffer pixels = ByteBuffer.allocateDirect(frame.pixels().remaining()).order(frame.pixels().order()).put(frame.pixels().duplicate()).flip();
            return new Frame(pixels, frame.width(), frame.height(), frame.format(), frame.bits(), frame.color(), frame.timeMs(), frame.durationMs());
        }

        final Frame frame = this.full == null ? demuxer.frame() : demuxer.frame(this.full);
        if (frame != null) {
            this.full = frame;
            if (this.scaler == null || this.scalerWidth != this.outWidth || this.scalerHeight != this.outHeight) {
                if (this.scaler != null) this.scaler.close();
                this.scaler = Resampler.frames(this.pixelFormat, this.outWidth, this.outHeight);
                this.scalerWidth = this.outWidth;
                this.scalerHeight = this.outHeight;
            }
            return this.scaler.frame(frame, spare == null ? null : spare.pixels());
        }
        if (spare != null) this.recycle(spare);
        return null;
    }

    // RESOLVES THE PLAYBACK STATUS AFTER THE FIRST FRAME GOES LIVE, RESPECTING
    // A PENDING PAUSE TRIGGER LEFT BY startPaused().
    private void resolveInitialStatus(final int serial) {
        if (this.triggerPause || this.paused) {
            this.paused = true;
            this.triggerPause = false;
            this.publish(Status.PAUSED, serial);
        } else {
            this.publish(Status.PLAYING, serial);
        }
    }

    // SHARED: SIGNALS (CALLER TO LIFECYCLE THREAD)
    private boolean signaled() {
        return this.triggerStop || this.triggerPause || this.triggerResume
                || this.triggerNextFrame || this.triggerPrevFrame || this.seekTarget >= 0L;
    }

    // WAITS UP TO timeoutMs UNLESS A TRIGGER IS ALREADY PENDING. wake() INTERRUPTS THE WAIT
    // SO CONTROLS REACT IMMEDIATELY EVEN DURING LONG FRAME DELAYS.
    private void awaitSignal(final long timeoutMs) {
        synchronized (this.signals) {
            if (this.signaled()) return;
            try {
                this.signals.wait(Math.max(1L, timeoutMs));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // WAITS FOR THE THREAD THAT DECODES BACKWARDS, WHATEVER TRIGGER IS PENDING
    private void awaitWake() {
        synchronized (this.signals) {
            try {
                this.signals.wait(HOST_POLL_MS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void wake() {
        synchronized (this.signals) {
            this.signals.notifyAll();
        }
    }

    // SHARED: FRAME POOL & GPU UPLOAD
    // RETURNS A FRAME TO THE POOL WITHOUT KEEPING MORE SPARES THAN THE PREFETCH BUDGET NEEDS.
    private void recycle(final Frame frame) {
        synchronized (this.spares) {
            if (frame.pixels().remaining() == this.bufferByteSize && this.spares.size() < this.spareMax) this.spares.offerLast(frame);
        }
    }

    // PUSHES A FRAME TO THE GPU AND HOLDS BACK THE LAST IN_FLIGHT_KEEP SUBMISSIONS. IMAGE DECODERS
    // DELIVER ONE TIGHTLY PACKED PLANE, SO THE UPLOAD IS ALWAYS A SINGLE-PLANE SET
    private void upload(final Frame frame) {
        // SIZE FLIP (HOT scale/LOD CHANGE): RECONFIGURE THE ENGINE FOR THIS FRAME; A REFUSED SIZE DROPS THE FRAME
        if (this.uploadWidth != frame.width() || this.uploadHeight != frame.height()) {
            if (!this.gfx.format(this.pixelFormat, frame.width(), frame.height())) {
                if (!this.refusedWarned) LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_TXPLAYER_FRAME_REFUSED_LOG) + "Failed to upload the frame due to graphics engine refusal, frame dropped: {} {}x{}", this.pixelFormat, frame.width(), frame.height());
                this.refusedWarned = true;
                this.recycle(frame);
                return;
            }
            this.uploadWidth = frame.width();
            this.uploadHeight = frame.height();
        }
        this.gfx.upload(new ByteBuffer[] { frame.pixels() }, new int[] { 0 });
        this.inFlight.offerLast(frame);
        while (this.inFlight.size() > IN_FLIGHT_KEEP) this.recycle(this.inFlight.pollFirst());
    }

    // RESOLVES THE UPLOAD TARGET FROM scale/LOD AND REBUILDS THE BUFFER BUDGET ON CHANGE; UNSCALABLE FORMATS UPLOAD AT
    // SOURCE SIZE. CALLED ONLY FROM THE PREPARE/LIFECYCLE THREAD SO outWidth/outHeight NEVER TEAR AGAINST A DECODE
    private void applyTarget() throws IOException {
        int w = this.sourceWidth;
        int h = this.sourceHeight;
        if (DataTool.scalable(this.pixelFormat)) {
            w = scaled(this.sourceWidth, this.scaleWidth, this.lod.percent());
            h = scaled(this.sourceHeight, this.scaleHeight, this.lod.percent());
        } else if (this.kept != null) {
            w = this.kept.info().video().width();
            h = this.kept.info().video().height();
        }
        if (w == this.outWidth && h == this.outHeight) return;
        final long byteSize = this.pixelFormat.frameBytes(w, h, 8);
        if (byteSize > Integer.MAX_VALUE) throw new IOException(DataTool.errCode(WaterMedia.ERR_TXPLAYER_BUFFER_LIMIT) + "Failed to upload the image due to dimensions exceeding the buffer limit: " + w + "x" + h);
        this.outWidth = w;
        this.outHeight = h;
        this.bufferByteSize = (int) byteSize;
        // CAP THE PREFETCH QUEUE SO DIRECT BUFFER MEMORY STAYS UNDER THE BUDGET
        final long bytesPerFrame = Math.max(1L, this.bufferByteSize);
        final int cap = (int) MathUtil.clamp(PREFETCH_BUDGET_BYTES / bytesPerFrame, 1L, PREFETCH_MAX);
        this.prefetchMax = cap;
        this.prefetchRefill = Math.min(PREFETCH_REFILL, cap);
        if (this.rewind == null) this.spareMax = cap + POOL_SPARE;
    }

    // SHARED: STATE RESET
    private void resetForStart(final boolean initialPause) {
        this.triggerStop = false;
        this.triggerPause = initialPause;
        this.triggerResume = false;
        this.triggerNextFrame = false;
        this.triggerPrevFrame = false;
        this.seekTarget = -1L;
        this.paused = false;
        this.loaded = false;
        this.animated = false;
        this.status = Status.WAITING;
        this.time = 0L;
        this.knownDuration = 0L;
        this.currentDelayMs = 0L;
        this.currentFrameIndex = -1;
        this.readerExhausted = false;
        // FORCE A TARGET RECOMPUTE: THE NEW SOURCE MAY REUSE DIMENSIONS WITH A
        // DIFFERENT PIXEL FORMAT, WHICH CHANGES THE BUFFER BYTE SIZE
        this.outWidth = 0;
        this.outHeight = 0;
        this.texTimeline = null;
        this.texDelays = null;
        // staticTimed IS RE-DERIVED AT LOAD (showStatic); displayTimeMs IS USER CONFIG AND PERSISTS
        this.staticTimed = false;
        this.lifecycleThread = null;
        this.governed = this.outside = false;
        this.shrunk = false;
        this.original = false;
    }

    // DRAINS THE PREFETCH QUEUE, THE SPARE POOL, AND THE IN-FLIGHT BUFFERS: EVERYTHING IS DISCARDED.
    private void clearBuffers() {
        this.prefetchQueue.clear();
        this.spares.clear();
        this.inFlight.clear();
        this.full = null;
        if (this.scaler != null) this.scaler.close();
        this.scaler = null;
    }

    // NESTED TYPES
    // DECODES AN ANIMATION BACKWARDS ON A THREAD OF ITS OWN: THE FRAMES BEFORE A TIME, FORWARD FROM THE KEYFRAME BEFORE THEM, OF WHICH THE LAST ONES THAT FIT STAY
    // AND GO OUT FROM THE LAST TO THE FIRST, WITH THEIR TIME NEGATED AS IN Pipeline, AND THEN THE ONES BEFORE THOSE WHILE THEY SHOW
    private final class Rewind {
        private final FrameQueue<Frame> frames = new FrameQueue<>(1);
        private final Thread thread = STREAM_THREADS.newThread(this::run);
        private Demuxer demuxer; // ANOTHER ONE WHEN THE SOURCE CANNOT SEEK
        // WRITTEN UNDER this
        private volatile int generation;
        private volatile boolean closed;
        private long fromMs;
        private long averageMs = 40L;       // WHAT A FRAME LASTS, FOR HOW FAR BACK A PART STARTS
        private volatile int done;          // THE GENERATION WHOSE FIRST FRAME IS OUT. THE FIRST ONE TO DECODE IS 1
        private volatile long passedMs;     // WHERE THE CLOCK IS: WHAT COMES AFTER IT IS NOT KEPT
        private volatile Throwable failure;
        private long shown;                 // FRAMES SHOWN, OF THE LIFECYCLE THREAD ONLY

        private Rewind(final Demuxer demuxer) { this.demuxer = demuxer; }

        // FROM THE LIFECYCLE THREAD
        // STARTS OVER WITH THE FRAME OF timeMs
        private void go(final long timeMs) {
            synchronized (this) {
                this.generation++;
                this.fromMs = timeMs;
                this.passedMs = timeMs;
                this.notifyAll();
            }
            for (FrameQueue.Slot<Frame> slot; (slot = this.frames.peek()) != null;) {
                if (slot.generation() == this.generation) return;
                this.frames.next();
                TxMediaPlayer.this.recycle(slot.frame());
            }
        }

        private FrameQueue.Slot<Frame> peek() {
            FrameQueue.Slot<Frame> slot;
            while ((slot = this.frames.peek()) != null && slot.generation() != this.generation) this.frames.next();
            return slot;
        }

        private FrameQueue.Slot<Frame> peekNext() { return this.frames.peekNext(); }

        private FrameQueue.Slot<Frame> take() {
            final FrameQueue.Slot<Frame> slot = this.frames.peek();
            this.frames.next();
            return slot;
        }

        private void pass(final long timeMs) { this.passedMs = timeMs; }

        // WHETHER NOTHING COMES BEHIND WHAT IS QUEUED
        private boolean over() { return this.done == this.generation || this.failure != null; }

        private void check() throws IOException {
            if (this.failure instanceof final IOException io) throw io;
            if (this.failure instanceof final RuntimeException runtime) throw runtime;
        }

        // ENDS THE THREAD AND WAITS FOR IT
        private void close() {
            synchronized (this) {
                this.closed = true;
                this.notifyAll();
            }
            this.frames.abort();
            this.thread.interrupt();
            final boolean interrupted = Thread.interrupted();
            ThreadTool.join(this.thread);
            if (interrupted) Thread.currentThread().interrupt();
        }

        private void run() {
            try {
                while (true) {
                    final int generation;
                    long untilMs;
                    synchronized (this) {
                        while (!this.closed && this.done == this.generation) this.wait();
                        if (this.closed) return;
                        generation = this.generation;
                        untilMs = Math.min(this.fromMs, Long.MAX_VALUE - 1L) + 1L;
                    }
                    long shownMs = -1L; // WHERE THE FRAME GIVEN LAST STARTS
                    while (untilMs > 0L && generation == this.generation && !this.closed) {
                        TxMediaPlayer.this.applyTarget();
                        final int room = (int) MathUtil.clamp(REWIND_BUDGET_BYTES / Math.max(1, TxMediaPlayer.this.bufferByteSize), 2L, REWIND_MAX);
                        TxMediaPlayer.this.spareMax = room + POOL_SPARE;
                        final ArrayDeque<FrameQueue.Slot<Frame>> held = this.decode(untilMs, room, generation);
                        if (held.isEmpty()) break;
                        untilMs = held.peekFirst().ptsMs();
                        for (FrameQueue.Slot<Frame> slot; (slot = held.pollLast()) != null;) {
                            final long lengthMs = shownMs > slot.ptsMs() ? shownMs - slot.ptsMs() : slot.durationMs();
                            shownMs = slot.ptsMs();
                            if (!this.frames.put(slot.frame(), 1L - slot.ptsMs() - lengthMs, lengthMs, generation, room)) return;
                            TxMediaPlayer.this.wake();
                        }
                    }
                    this.done = generation;
                    TxMediaPlayer.this.wake();
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (final IOException | RuntimeException e) {
                if (!this.closed) this.failure = e;
                TxMediaPlayer.this.wake();
            }
        }

        // THE LAST room FRAMES THAT START BEFORE untilMs, IN ORDER
        private ArrayDeque<FrameQueue.Slot<Frame>> decode(final long untilMs, final int room, final int generation) throws IOException, InterruptedException {
            final ArrayDeque<FrameQueue.Slot<Frame>> held = new ArrayDeque<>();
            // A SEEK DROPS WHAT COMES BEFORE ITS TARGET, SO IT GOES TO WHERE THE PART SHOULD START, OR FURTHER BACK WHEN THE LENGTH OF THE SOURCE WAS WRONG
            for (long back = room * this.averageMs; held.isEmpty() && generation == this.generation && !this.closed; back = back > Long.MAX_VALUE / 4L ? Long.MAX_VALUE : back * 4L) {
                final long sinceMs = Math.max(0L, untilMs - back);
                final boolean sought = this.demuxer.seek(sinceMs);
                if (!sought) this.demuxer = TxMediaPlayer.this.reopen(this.demuxer);
                this.collect(held, untilMs, room, generation);
                if (sinceMs == 0L || !sought) break;
            }
            if (!held.isEmpty()) this.averageMs = Math.max(1L, (held.peekLast().ptsMs() + held.peekLast().durationMs() - held.peekFirst().ptsMs()) / held.size());
            // WHAT A CLOCK OF THE HOST LEFT BEHIND MEANWHILE IS NOT WORTH A PLACE
            while (held.size() > 1 && held.peekLast().ptsMs() > this.passedMs) TxMediaPlayer.this.recycle(held.pollLast().frame());
            return held;
        }

        private void collect(final ArrayDeque<FrameQueue.Slot<Frame>> held, final long untilMs, final int room, final int generation) throws IOException, InterruptedException {
            long startMs = -1L;
            while (generation == this.generation && !this.closed) {
                final Frame frame;
                DECODE_PERMITS.acquire();
                try {
                    frame = TxMediaPlayer.this.next(this.demuxer);
                } finally {
                    DECODE_PERMITS.release();
                }
                if (frame == null) break;
                if (startMs < 0L) startMs = frame.timeMs() == Frame.NO_TIME ? 0L : frame.timeMs();
                final long lengthMs = Math.max(1L, frame.durationMs());
                if (startMs >= untilMs) {
                    TxMediaPlayer.this.recycle(frame);
                    break;
                }
                held.addLast(new FrameQueue.Slot<>(frame, startMs, lengthMs, generation));
                if (held.size() > room) TxMediaPlayer.this.recycle(held.pollFirst().frame());
                startMs += lengthMs;
            }
        }
    }

    // UTILITY
    // FINDS THE FRAME WHOSE DISPLAY WINDOW CONTAINS time IN A CUMULATIVE TIMELINE.
    private static int frameAt(final long[] timeline, final long time) {
        int idx = Arrays.binarySearch(timeline, time);
        if (idx < 0) idx = -idx - 2;
        return MathUtil.clamp(idx, 0, timeline.length - 1);
    }

    // DELAY OF FRAME index, CLAMPED TO THE LAST KNOWN DELAY; 0 WITHOUT DELAYS
    private static long delayAt(final long[] delays, final int index) {
        if (delays == null || delays.length == 0) return 0L;
        if (index < delays.length) return delays[Math.max(0, index)];
        return delays[delays.length - 1];
    }
}
