package org.watermedia.api.player;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.platform.*;
import org.watermedia.api.util.*;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.M3UTool;
import org.watermedia.tools.ThreadTool;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Media Resource Locator - Container for URIs and their various qualities.
 * <p>
 * An MRL represents a "gallery" of sources that can contain multiple videos, images,
 * or combinations thereof. Each source can have multiple qualities and optional
 * secondary tracks (audio, subtitles).
 * <p>
 * Thread-safe and cached to avoid duplicate requests from Platform implementations.
 */
public final class MRL {
    private static final Marker IT = MarkerManager.getMarker(MRL.class.getSimpleName());
    private static volatile Session session;

    // CONSTANTS
    private static final Duration MASTER_TTL = Duration.ofMinutes(30); // THE VARIANTS READ FROM AN HLS MASTER LINK
    private static final int SNIFF_BYTES = 4_096; // WHAT CodecsAPI.sniff LOOKS AT

    // INSTANCE FIELDS
    private final URI uri;
    private final Session owner;
    private volatile Source[] sources;
    private volatile Instant expiresAt;
    private final List<Consumer<MRL>> listeners = new CopyOnWriteArrayList<>();
    private volatile Status status = Status.FETCHING;
    private volatile Throwable exception;
    // LOAD SERIALIZATION: ONLY ONE load() RUNS PER MRL AT A TIME. reloadPending DEFERS A reload()
    // REQUESTED WHILE A LOAD IS IN FLIGHT SO IT DOESN'T WIPE STATE UNDER THE RUNNING FETCH'S FEET.
    // BOTH FIELDS ARE ACCESSED ONLY UNDER loadLock.
    private final Object loadLock = new Object();
    private boolean loading;
    private boolean reloadPending;

    // THUMBNAILS. A VIRTUAL MRL IS THE GENERATED THUMBNAIL OF ANOTHER ONE, ITS ORIGIN
    private final boolean virtual;
    private volatile String hash;    // NAMES THIS MRL IN THE ADDRESSES OF ITS THUMBNAILS
    private volatile URI site;       // THE LINK OF THE ORIGIN, WHICH THE SITE LISTS JUDGE
    private volatile boolean orphan; // ITS ORIGIN WAS NOT LOADED, SO IT TRIES AGAIN ONCE IT IS
    private boolean renewed;         // THIS LOAD ALREADY RELOADED AN ORIGIN, WHICH MAY COME BACK EXPIRED. ONLY THE LOADER TOUCHES IT
    private volatile int revision;   // COUNTS THE RELOADS, SO A THUMBNAIL OF WHAT WAS THERE BEFORE IS NOT KEPT
    private final List<URI> outdated = new ArrayList<>(); // GUARDED BY loadLock: THE THUMBNAILS THE NEXT LOAD DROPS

    private MRL(final URI uri, final Session owner) {
        if (uri == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MRL_CREATE_NULL_URI) + "Failed to create the MRL due to null URI");
        this.uri = uri;
        this.owner = owner;
        this.virtual = owner != null && Thumbnails.virtual(uri);
    }

    // PUBLIC API

    /** Restarts the async lookup (deferred while a load runs) and returns the active handle: a fresh one when forgotten, itself when born unparseable. */
    public MRL reload() {
        if (this.owner == null) return this; // BORN IN ERROR FROM UNPARSEABLE INPUT: THERE IS NOTHING TO REFETCH
        synchronized (this.owner) {
            if (this.status == Status.FORGOTTEN) {
                final MRL current = get(this.uri);
                return current.status == Status.FETCHING ? current : current.reload();
            }
            synchronized (this.loadLock) {
                if (this.loading) {
                    this.reloadPending = true;
                    return this;
                }
                this.reset();
            }
            this.enqueue();
            return this;
        }
    }

    /** Blocks until loading ends in any terminal state (true, inspect {@link #status()}) or times out fetching (false); tick loops poll instead. */
    public boolean await(final long timeoutMs) {
        final long started = System.nanoTime();
        final long budget = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        while (this.status == Status.FETCHING) {
            final long remaining = budget - (System.nanoTime() - started);
            if (remaining <= 0) return false;
            if (!ThreadTool.sleep(MathUtil.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 1L, 50L))) return false;
        }
        return true;
    }

    /** Registers a one-shot listener fired on the loader thread when loading completes or fails, at once when already terminal; tick loops poll instead. */
    public void subscribe(final Consumer<MRL> listener) {
        if (this.status == Status.FETCHING) {
            this.listeners.add(listener);
            // A TERMINAL STATE MAY LAND WHILE ADDING: WHEN THE FIRE PASS DID NOT TAKE THIS LISTENER, FIRE IT HERE
            if (this.status == Status.FETCHING || !this.listeners.remove(listener)) return;
        }
        // ANY NON-FETCHING STATE IS TERMINAL: fireListeners() ALREADY RAN, SO FIRE ON THE CALLING THREAD
        try { listener.accept(this); }
        catch (final Throwable t) { LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_MRL_SUBSCRIBE_LISTENER) + "Failed to run the MRL listener for {}", this.uri, t); }
    }

    /** Returns the link this MRL stands for: the caller's URI, the file URI a relative path resolved to, or an {@code mrl-error:} marker around input that never resolved. */
    public URI uri() { return this.uri; }

    /** Returns the current state, marking expired loaded sources as EXPIRED. */
    public Status status() {
        synchronized (this.loadLock) {
            if (this.status == Status.LOADED && this.expiresAt != null && this.expiresAt.isBefore(Instant.now())) this.status = Status.EXPIRED;
            return this.status;
        }
    }

    /** Returns the load failure, cleared on {@link #reload()}: a {@link MatureContentException}, {@link WhitelistException} or {@link BlacklistException} when blocked, a {@link PlatformException} for platform or I/O failures, else the raw error. */
    public Throwable exception() {
        return this.exception;
    }

    /** Returns all {@link Source} instances, or an empty list when none are available. */
    public List<Source> sources() {
        final Source[] s = this.sources;
        return s != null ? List.of(s) : List.of();
    }

    /** Returns the available number of {@link Source} instances. */
    public int sourceCount() {
        final Source[] s = this.sources;
        return s != null ? s.length : 0;
    }

    /** Returns the {@link Source} at {@code index}, or null when the index is invalid or the MRL is not ready. */
    public Source source(final int index) {
        final Source[] s = this.sources;
        if (s == null || index < 0 || index >= s.length) return null;
        return s[index];
    }

    /** Returns the first {@link Source} of {@code type}, or null when none matches. */
    public Source sourceByType(final MediaType type) {
        final Source[] s = this.sources;
        if (s == null) return null;

        for (final Source src: s) {
            if (src.type == type) return src;
        }
        return null;
    }

    /** Returns every {@link Source} of {@code type}, never null. */
    public List<Source> sourcesByType(final MediaType type) {
        final Source[] s = this.sources;
        if (s == null) return List.of();

        return Arrays.stream(s)
                .filter(src -> src.type == type)
                .toList();
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof final MRL mrl)) return false;
        return this.uri.equals(mrl.uri());
    }

    @Override
    public int hashCode() {
        return this.uri.hashCode();
    }

    @Override
    public String toString() {
        return "MRL{uri=" + this.uri + ", status=" + this.status + ", error=" + this.exception + ", sources=" + this.sourceCount() + "}";
    }

    // INTERNAL API

    static synchronized void start() {
        if (session != null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MRL_ALREADY_STARTED) + "Failed to start the player module, it has already started");
        session = new Session();
    }

    // CACHE LOOKUPS RETURN IMMEDIATELY; NEW SOURCES START PLATFORM DISCOVERY ASYNCHRONOUSLY.
    static MRL get(final URI uri) {
        if (uri == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MRL_GET_NULL_URI) + "Failed to get the MRL due to null URI");
        final Session current = session;
        if (current == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MRL_NOT_LOADED) + "Failed to get the MRL, the player module is not loaded");
        // A RELATIVE URI CAN NEVER RESOLVE: BORN IN ERROR INSTEAD OF CACHED AND FAILING LATE
        if (!uri.isAbsolute()) return error(uri.toString(), new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MRL_RELATIVE_URI) + "Failed to get the MRL due to a relative URI: " + uri));
        synchronized (current) {
            return current.loaded.compute(uri, (key, existing) -> {
                if (existing != null) {
                    if (existing.status() == Status.EXPIRED || existing.unblocked() || existing.adopted()) existing.reload();
                    return existing;
                }
                final MRL mrl = new MRL(key, current);
                mrl.enqueue();
                return mrl;
            });
        }
    }

    static MRL[] preload(final URI... uris) {
        final MRL[] result = new MRL[uris.length];
        for (int i = 0; i < uris.length; i++) result[i] = get(uris[i]); // STARTS AN ASYNC LOAD WHEN NOT CACHED
        return result;
    }

    // CREATES AN MRL BORN IN ERROR FOR INPUT THAT NEVER REACHED THE LOADER (e.g. A MALFORMED URI STRING).
    // NOT CACHED: THE INPUT HAS NO PARSEABLE URI KEY, AND EACH BAD INPUT IS INDEPENDENT. THE RAW STRING IS
    // PRESERVED AS A PERCENT-ENCODED OPAQUE URI FOR DIAGNOSTICS; THE PARSE FAILURE IS THE exception().
    static MRL error(final String rawUri, final Throwable cause) {
        URI key;
        try { key = new URI("mrl-error", rawUri, null); }
        catch (final URISyntaxException e) { key = URI.create("mrl-error:unparseable"); }
        final MRL mrl = new MRL(key, null);
        mrl.exception = cause;
        mrl.status = Status.ERROR;
        return mrl;
    }

    // A LINK THE SITE LISTS REFUSE AFTER IT RESOLVED LOSES ITS SOURCES AND GOES BLOCKED, SO ITS HOLDERS STOP ASKING FOR PLAYERS
    void block(final IOException refusal) {
        synchronized (this.loadLock) {
            if (this.sources == null) return; // NOTHING RESOLVED TO TAKE BACK, OR A RELOAD IS ALREADY JUDGING IT AGAIN
            this.sources = null;
            this.expiresAt = null;
            this.exception = refusal;
            this.status = Status.BLOCKED;
        }
        LOGGER.warn(IT, "Blocked {}: {}", this.uri, refusal.getMessage());
    }

    // WHETHER THE SETTING THAT BLOCKED THIS LINK LETS IT THROUGH NOW
    private boolean unblocked() {
        if (this.status != Status.BLOCKED) return false;
        if (this.exception instanceof MatureContentException) return WaterMediaConfig.platforms.allowMatureContent;
        try {
            MediaPlayer.checkSite(this.site());
            return true;
        } catch (final BlacklistException | WhitelistException refusal) {
            return false;
        }
    }

    // THE LINK THE SITE LISTS JUDGE: ITS OWN, OR THE ONE OF THE MEDIA A THUMBNAIL SHOWS
    URI site() {
        final URI origin = this.site;
        return origin == null ? this.uri : origin;
    }

    // THE BYTES OF A GENERATED THUMBNAIL, TAKEN AGAIN WHEN THEY ARE GONE. BLOCKS THE PLAYER THAT READS THEM, AND AN INTERRUPT ENDS THE WAIT
    static NetworkCache.CachedBytes thumbnail(final URI uri) throws IOException {
        MRL mrl = get(uri);
        Thumbnails.Image image = mrl.kept();
        if (image == null) {
            if (mrl.status() != Status.FETCHING) mrl = mrl.reload();
            final boolean done = mrl.await(2 * Thumbnails.LIMIT_MS);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_INTERRUPTED) + "Failed to wait for the thumbnail due to interruption");
            image = done ? mrl.kept() : null;
            if (image == null) throw new IOException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_GONE) + "Failed to read the thumbnail: " + uri, mrl.exception());
        }
        return new NetworkCache.CachedBytes(image.png(), "image/png", true, image.expiresAt());
    }

    // RELABELS THE UNKNOWN QUALITY OF SOURCE sourceIndex AS to ONCE A PLAYER DECODED THE REAL SIZE OF uri; TRUE ALSO WHEN AN EARLIER
    // RUN OR ANOTHER PLAYER ALREADY DID. COPY-ON-WRITE UNDER loadLock; FALSE WHEN uri LEFT UNKNOWN (A RELOAD) OR to IS TAKEN
    boolean moveQuality(final int sourceIndex, final URI uri, final MediaQuality to) {
        synchronized (this.loadLock) {
            final Source[] s = this.sources;
            if (s == null || sourceIndex < 0 || sourceIndex >= s.length) return false;
            final Source src = s[sourceIndex];
            if (uri.equals(src.qualities().get(to))) return true;
            if (!uri.equals(src.qualities().get(MediaQuality.UNKNOWN)) || src.qualities().containsKey(to)) return false;
            final EnumMap<MediaQuality, URI> qualities = new EnumMap<>(src.qualities());
            qualities.remove(MediaQuality.UNKNOWN);
            qualities.put(to, uri);
            final Source[] next = s.clone();
            next[sourceIndex] = new Source(src.type(), src.thumbnail(), src.metadata(), src.headers(), qualities, src.audioTracks(), src.subtitleTracks());
            this.sources = next;
            return true;
        }
    }

    // HELPERS

    // A THUMBNAIL TAKES SECONDS, SO IT NEVER HOLDS A LOADER
    private void enqueue() { (this.virtual ? this.owner.thumbnails : this.owner.executor).execute(this::load); }

    // BACK TO THE START, UNDER loadLock
    private void reset() {
        if (this.sources != null && !this.virtual) for (final Source source: this.sources) if (source.thumbnail() != null && Thumbnails.virtual(source.thumbnail())) this.outdated.add(source.thumbnail());
        this.sources = null;
        this.expiresAt = null;
        this.status = Status.FETCHING;
        this.exception = null;
        this.orphan = false;
        this.revision++;
    }

    private String hash() {
        String known = this.hash;
        if (known == null) this.hash = known = Thumbnails.hash(this.uri);
        return known;
    }

    // THE MRL A THUMBNAIL SHOWS, OR NULL WHEN THIS SESSION DOES NOT HOLD IT
    private MRL origin() {
        final String wanted = Thumbnails.parse(this.uri).hash();
        for (final MRL mrl: this.owner.loaded.values()) if (!mrl.virtual && mrl.hash().equals(wanted)) return mrl;
        return null;
    }

    // THE KEPT PICTURE OF THIS THUMBNAIL, OR NULL
    private Thumbnails.Image kept() throws IOException {
        final MRL origin = this.origin();
        return Thumbnails.cached(this.uri, origin == null ? null : origin.source(Thumbnails.parse(this.uri).index()));
    }

    // WHETHER A THUMBNAIL THAT FAILED WITHOUT ITS ORIGIN HAS IT NOW
    private boolean adopted() {
        if (!this.orphan || this.status != Status.ERROR) return false;
        final MRL origin = this.origin();
        return origin != null && origin.status() == Status.LOADED;
    }

    // THE THUMBNAILS OF THIS MRL SOMEBODY HOLDS
    private List<MRL> dependents() {
        final List<MRL> found = new ArrayList<>();
        for (final MRL mrl: this.owner.loaded.values()) if (mrl.virtual && mrl.uri.getPath().startsWith("/" + this.hash() + "-")) found.add(mrl);
        return found;
    }

    private void load() {
        // CLAIM THE SINGLE IN-FLIGHT SLOT; LOSERS (STALE OR DUPLICATE QUEUED LOADS) BAIL OUT
        synchronized (this.loadLock) {
            if (this.status != Status.FETCHING || this.loading) return;
            this.loading = true;
        }
        MRL awaited = null;
        try {
            awaited = this.doLoad();
        } finally {
            boolean requeue = false;
            synchronized (this.loadLock) {
                this.loading = false;
                // A reload() ARRIVED MID-FETCH: RESET STATE NOW AND RE-QUEUE EXACTLY ONE FRESH LOAD
                if (this.reloadPending) {
                    this.reloadPending = false;
                    this.reset();
                    requeue = true;
                }
            }
            if (requeue) this.enqueue();
            // A THUMBNAIL GOES ON WHEN ITS ORIGIN ENDS, WITHOUT A THREAD WAITING FOR IT
            else if (awaited != null) awaited.subscribe(origin -> this.enqueue());
        }
    }

    // RETURNS THE ORIGIN A THUMBNAIL STILL WAITS FOR, OR NULL ONCE THE LOAD ENDED
    private MRL doLoad() {
        try {
            if (this.owner.nextClean <= System.currentTimeMillis()) {
                synchronized (this.owner) {
                    // RE-CHECK UNDER LOCK: ONLY THE FIRST RACER RUNS CLEANUP, LOSERS STILL FALL THROUGH TO THE FETCH BELOW
                    if (this.owner.nextClean <= System.currentTimeMillis()) {
                        // ATOMIC PER-KEY CHECK-AND-REMOVE: computeIfPresent RUNS UNDER THE BIN LOCK, SO A
                        // CONCURRENT get()/reload() CAN'T RESURRECT AN ENTRY WE THEN CLOBBER TO FORGOTTEN.
                        this.owner.loaded.forEach((uri, mrl) -> this.owner.loaded.computeIfPresent(uri, (key, cur) -> {
                            synchronized (cur.loadLock) {
                                if (cur.loading || !cur.status().disposable()) return cur;
                                cur.sources = null;
                                cur.expiresAt = null;
                                cur.listeners.clear();
                                cur.status = Status.FORGOTTEN;
                                return null;
                            }
                        }));
                        this.owner.nextClean = System.currentTimeMillis() + MathUtil.minutesToMs(WaterMediaConfig.player.mrlCleanupInterval);
                    }
                }
            }
        } catch (final Throwable ex) {
            // CLEANUP OF UNRELATED, EXPIRED MRLs FAILED: NON-FATAL FOR THIS LOAD, KEEP GOING.
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_MRL_DISPOSE_FORGOTTEN) + "Failed to dispose forgotten MRLs", ex);
        }
        // WHAT THE LAST RELOAD LEFT BEHIND
        final List<URI> old;
        synchronized (this.loadLock) {
            old = List.copyOf(this.outdated);
            this.outdated.clear();
        }
        if (!old.isEmpty()) {
            old.forEach(Thumbnails::drop);
            for (final MRL thumbnail: this.dependents()) {
                synchronized (thumbnail.loadLock) {
                    if (thumbnail.status == Status.LOADED || thumbnail.status == Status.ERROR && !thumbnail.orphan) thumbnail.status = Status.EXPIRED;
                }
            }
        }

        try {
            if (this.virtual) return this.loadThumbnail();

            // THE SITE LISTS JUDGE THE LINK BEFORE ANY PLATFORM OR REQUEST TOUCHES IT
            MediaPlayer.checkSite(this.uri);
            boolean registered = false; // ITS FIRST BYTES NAME A FORMAT A MOD REGISTERED, WHICH OPENS WITHOUT FFMPEG

            // NO HANDLER CLAIMS A DIRECT LINK; THE PROBE BELOW RESOLVES IT FROM ITS CONTENT TYPE
            Platform.Resolution data = PlatformAPI.fetch(this.uri);
            if (data == null) {
                try (final NetRequest req = new NetRequest(this.uri).accept(NetRequest.ACCEPT_MEDIA).send()) {
                    LOGGER.debug(IT, "Connected to {} with content type {}", this.uri, req.contentType());

                    // FAIL FAST ON HTTP ERRORS
                    if (req.statusCode() >= 400) throw new IOException(DataTool.errCode(WaterMedia.ERR_MRL_PROBE_HTTP) + "Failed to probe the source due to HTTP " + req.statusCode() + ": " + this.uri);

                    // ONLY DOCUMENT TYPES (HTML, JSON, SCRIPTS) ARE REJECTED, WHATEVER THEIR CASING OR PARAMETERS; text/plain
                    // AND XML PASS BECAUSE MISCONFIGURED HOSTS SERVE MEDIA UNDER THEM AND THE BYTE SNIFF SETTLES THE TYPE
                    final String contentType = req.contentType();
                    final String mime = contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
                    if (mime.equals("text/html") || mime.equals("text/css") || mime.equals("text/javascript")
                            || mime.equals("application/xhtml+xml") || mime.equals("application/javascript")
                            || mime.equals("application/x-javascript") || mime.equals("application/ecmascript")
                            || mime.equals("application/json") || mime.endsWith("+json"))
                        throw new IOException(DataTool.errCode(WaterMedia.ERR_MRL_PROBE_CONTENT_TYPE) + "Failed to probe the source due to non multimedia content (received content-type '" + contentType + "'): " + this.uri);

                    // DETECT HLS/IPTV AND PARSE IT
                    final String pathLower = this.uri.getPath() == null ? "" : this.uri.getPath().toLowerCase(Locale.ROOT);
                    final boolean m3uShape = mime.contains("mpegurl") || pathLower.endsWith(".m3u") || pathLower.endsWith(".m3u8");

                    if (m3uShape) {
                        final String body = req.text();
                        // IPTV LISTS EXPAND INTO N CHANNELS AND AN HLS MASTER INTO ITS QUALITIES; A MEDIA PLAYLIST (AND ANYTHING
                        // THAT FAILS TO PARSE) IS A SINGLE VIDEO SOURCE THE PLAYER DRIVES ITSELF.
                        M3UTool.Playlist parsed;
                        try {
                            parsed = M3UTool.parse(body, this.uri);
                        } catch (final IOException badPlaylist) {
                            // NOT A RECOGNIZABLE PLAYLIST: HAND THE RAW URL TO FFmpeg BELOW
                            LOGGER.debug(IT, "Body from {} is not a recognizable playlist ({}); using the raw URL", this.uri, badPlaylist.getMessage());
                            parsed = null;
                        }
                        if (parsed instanceof final M3UTool.Iptv iptv) {
                            final List<M3UTool.Channel> channels = iptv.channels();
                            if (channels.isEmpty())
                                throw new IOException(DataTool.errCode(WaterMedia.ERR_MRL_IPTV_EMPTY) + "Failed to read the IPTV playlist due to no entries: " + this.uri);
                            final List<Platform.Source> sources = new ArrayList<>(channels.size());
                            for (final M3UTool.Channel e: channels) {
                                // CHANNEL URLS ARE ALREADY ABSOLUTE AND VALIDATED BY M3UTool (MALFORMED ONES WERE DROPPED DURING PARSE)
                                final URI childUri = e.uri();
                                // THE LOGO IS BEST-EFFORT AND MUST STAY ON THE WEB: A BAD OR LOCAL ONE LEAVES THE CHANNEL UNILLUSTRATED
                                final URI logoUri = DataTool.uri(e.tvgLogo());
                                // THE IPTV GROUP IS A CATEGORY ("Sports"), NOT WHO PUBLISHED THE CHANNEL
                                final Metadata md = new Metadata(e.title(), e.tvgGroup(), null, 0, null);
                                sources.add(new Platform.Source(MediaType.UNKNOWN, logoUri, md,
                                        HttpHeaders.defaults(childUri),
                                        List.of(new Platform.Quality(childUri, 0, 0)),
                                        null, null));
                            }
                            data = new Platform.Resolution(null, sources);
                        } else if (parsed instanceof final M3UTool.Master master && !master.ladder().isEmpty()) {
                            // THE MASTER MAY SIGN ITS VARIANTS FOR A WHILE, SO THEY EXPIRE AND THE NEXT LOOKUP READS IT AGAIN
                            data = new Platform.Resolution(Instant.now().plus(MASTER_TTL), new Platform.Source(MediaType.VIDEO, null, null, HttpHeaders.defaults(this.uri),
                                    master.ladder().stream().map(v -> new Platform.Quality(v.uri(), v.width(), v.height(), (float) v.fps())).toList(),
                                    master.audioTracks(), null));
                        } else {
                            data = new Platform.Resolution(null, List.of(new Platform.Source(MediaType.VIDEO, null, null, HttpHeaders.defaults(this.uri),
                                    List.of(new Platform.Quality(this.uri, 0, 0)),
                                    null, null)));
                        }
                    } else {
                        final Sniffed sniffed = sniff(req, this.uri);
                        registered = sniffed.registered();
                        data = new Platform.Resolution(null, List.of(new Platform.Source(sniffed.type(), null, null,
                                HttpHeaders.defaults(this.uri),
                                List.of(new Platform.Quality(this.uri, 0, 0)),
                                null, null)));
                    }
                }
            } else if (data.sourceCount() == 1 && data.sources().get(0).type() == MediaType.UNKNOWN) {
                // PLATFORMS THAT CANNOT KNOW THE PAYLOAD TYPE (water://, MEDIAFIRE) DELIVER UNKNOWN, WHICH
                // DISPATCHES TO FFMPEG REGARDLESS OF CONTENT; CLASSIFY THE RESOLVED URL LIKE A DIRECT ONE.
                // MULTI-SOURCE DATA (IPTV LISTS) IS EXEMPT: PROBING EVERY CHANNEL IS A REQUEST STORM.
                final Platform.Source entry = data.sources().get(0);
                final URI target = entry.qualities().get(0).uri();
                try (final NetRequest req = new NetRequest(target).headers(entry.headers()).accept(NetRequest.ACCEPT_MEDIA).send()) {
                    final Sniffed sniffed = req.statusCode() >= 400 ? new Sniffed(MediaType.UNKNOWN, false) : sniff(req, target);
                    final MediaType type = sniffed.type();
                    registered = sniffed.registered();
                    if (type != MediaType.UNKNOWN)
                        data = new Platform.Resolution(data.expires(), new Platform.Source(type, entry.thumbnail(), entry.metadata(),
                                entry.headers(), entry.qualities(), entry.audioTracks(), entry.subtitleTracks()));
                } catch (final IOException e) {
                    LOGGER.warn(IT, "Failed to classify {} resolved from {}: {}", target, this.uri, e.getMessage());
                }
            }

            if (data.sourceCount() <= 0) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MRL_PLATFORM_NO_SOURCES) + "Failed to resolve the platform due to no sources: " + this.uri);
            final List<Platform.Source> entries = data.sources();
            final Source[] sources = new Source[entries.size()];
            for (int i = 0; i < entries.size(); i++) {
                final Platform.Source entry = entries.get(i);
                if (entry == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MRL_PLATFORM_NULL_ENTRY) + "Failed to resolve the platform due to a null entry");
                // ONE URL PER BUCKET: THE WIDEST RENDITION WINS, THEN THE TALLEST, THEN THE HIGHER FRAME RATE, THEN THE FIRST
                final EnumMap<MediaQuality, Platform.Quality> best = new EnumMap<>(MediaQuality.class);
                for (final Platform.Quality v: entry.qualities()) {
                    best.merge(MediaQuality.of(v.width(), v.height()), v, (kept, next) -> next.width() > kept.width()
                            || next.width() == kept.width() && (next.height() > kept.height()
                            || next.height() == kept.height() && next.fps() > kept.fps()) ? next : kept);
                }
                final EnumMap<MediaQuality, URI> qualities = new EnumMap<>(MediaQuality.class);
                best.forEach((bucket, v) -> qualities.put(bucket, v.uri()));

                // WITHOUT ONE OF THE PLATFORM, THE ADDRESS OF A PICTURE TAKEN FROM THE MEDIA WHEN SOMEBODY ASKS FOR IT. OPENING EVERY CHANNEL OF AN
                // IPTV LIST (UNKNOWN) WOULD SPEND THE CONNECTIONS OF ITS PROVIDER
                final boolean generated = entry.thumbnail() == null && (entry.type() == MediaType.VIDEO || entry.type() == MediaType.AUDIO) && (registered || CodecsAPI.ffmpegLoaded());
                sources[i] = new Source(entry.type(), generated ? Thumbnails.address(this.hash(), i) : entry.thumbnail(), entry.metadata(),
                        entry.headers(), qualities, entry.audioTracks(), entry.subtitleTracks());
            }

            this.publish(sources, data.expires());
            for (final MRL thumbnail: this.dependents()) if (thumbnail.adopted()) thumbnail.reload();
        } catch (final Throwable t) {
            // STORE THE FAILURE VERBATIM SO exception() EXPOSES THE REAL MESSAGE, CAUSE AND STACK TO DEVS.
            final boolean blocked = t instanceof MatureContentException || t instanceof BlacklistException || t instanceof WhitelistException;
            synchronized (this.loadLock) {
                this.exception = t;
                this.status = blocked ? Status.BLOCKED : Status.ERROR;
            }

            // A BLOCK IS EXPECTED AND SELF-DESCRIBING (WARN WITHOUT TRACE); EVERY OTHER FAILURE TRAVELS WITH ITS THROWABLE
            if (blocked)
                LOGGER.warn(IT, "Blocked {}: {}", this.uri, t.getMessage());
            else if (t instanceof Thumbnails.NoPicture)
                LOGGER.debug(IT, "No thumbnail for {}: {}", this.site(), t.getMessage());
            else
                LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_MRL_RESOLVE) + "Failed to resolve {}", this.uri, t);

            this.fireListeners();
            if (this.adopted()) this.reload(); // ITS ORIGIN LOADED WHILE THIS ONE WAS FAILING WITHOUT IT
        }
        return null;
    }

    // THE LOAD OF A GENERATED THUMBNAIL: JUDGES THE LINK OF ITS ORIGIN AND PUBLISHES THE KEPT PICTURE OR A NEW ONE. RETURNS AN ORIGIN THAT IS STILL
    // LOADING, WHICH LEAVES THIS MRL FETCHING
    private MRL loadThumbnail() throws Throwable {
        final int index = Thumbnails.parse(this.uri).index();
        final MRL origin = this.origin();
        final Status state = origin == null ? Status.FORGOTTEN : origin.status();
        if (state == Status.FETCHING) return origin;
        if (origin != null) {
            this.site = origin.uri;
            MediaPlayer.checkSite(origin.uri);
        } else {
            // KNOWN BEFORE IT IS JUDGED, SO A BLOCKED ONE STAYS BLOCKED UNTIL THE LISTS CHANGE
            final Thumbnails.Image kept = Thumbnails.kept(this.uri);
            this.site = kept == null ? null : kept.site();
        }
        if (!this.renewed && (state == Status.EXPIRED || state == Status.BLOCKED && origin.unblocked())) {
            this.renewed = true;
            return origin.reload();
        }
        this.renewed = false;
        if (state == Status.BLOCKED && origin.exception != null) throw origin.exception;

        Thumbnails.Image image = this.kept();
        if (image == null) {
            final int revision = origin == null ? 0 : origin.revision;
            final Source source = origin == null ? null : origin.source(index);
            if (origin == null || origin.sources == null) {
                this.orphan = true;
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_ORPHAN) + "Failed to take the thumbnail due to its media not being loaded, load it and ask its source again");
            }
            if (source == null || source.type() != MediaType.VIDEO && source.type() != MediaType.AUDIO)
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_SOURCE) + "Failed to take the thumbnail due to no video or audio at source " + index + " of " + origin.uri);
            image = Thumbnails.generate(origin.uri, source, origin.expiresAt);
            // THE ORIGIN WAS RELOADED MEANWHILE: THIS PICTURE IS OF WHAT IT WAS
            if (origin.revision != revision) return origin;
            Thumbnails.keep(this.uri, image);
        }
        this.publish(new Source[] { new Source(MediaType.IMAGE, null, null, new HttpHeaders(), Map.of(MediaQuality.of(image.width(), image.height()), this.uri), null, null) },
                Instant.ofEpochMilli(image.expiresAt()));
        return null;
    }

    private void publish(final Source[] sources, final Instant expiresAt) {
        synchronized (this.loadLock) {
            this.sources = sources;
            this.expiresAt = expiresAt;
            this.status = Status.LOADED;
        }
        this.fireListeners();
        LOGGER.info(IT, "Loaded {} uri(s) for: {}", sources.length, this.uri);
    }

    // RUNS OUTSIDE ANY MONITOR: A LISTENER MAY WAIT ON A THREAD THAT IS SUBSCRIBING TO THIS SAME MRL. EACH LISTENER IS
    // CLAIMED (REMOVED) BEFORE IT FIRES, SO A RACING subscribe EITHER CLAIMS IT ITSELF OR LEAVES IT TO THIS PASS, NEVER BOTH
    private void fireListeners() {
        for (final Consumer<MRL> c: this.listeners) {
            if (!this.listeners.remove(c)) continue;
            try { c.accept(this); }
            catch (final Throwable t) { LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_MRL_FIRE_LISTENER) + "Failed to run the MRL listener for {}", this.uri, t); }
        }
    }

    // UTILITY

    // RESOLVES THE MEDIA TYPE OF AN OPEN REQUEST: CONTENT-TYPE FIRST, THEN LEADING-BYTE SNIFF
    // (AUTHORITATIVE FOR AMBIGUOUS MIMES LIKE application/octet-stream), THEN THE URL EXTENSION.
    private static Sniffed sniff(final NetRequest req, final URI uri) {
        MediaType type = MediaType.of(req.contentType());
        boolean registered = false;
        // A KNOWN TYPE SAVES THE READ, UNLESS ONLY A REGISTERED FORMAT COULD GIVE IT A THUMBNAIL
        if (type != MediaType.UNKNOWN && (CodecsAPI.ffmpegLoaded() || !Registry.registered())) return new Sniffed(type, false);
        try (final InputStream in = req.inputStream()) {
            final byte[] head = in.readNBytes(type == MediaType.UNKNOWN ? SNIFF_BYTES : Registry.signature());
            registered = Thumbnails.registered(head);
            if (type == MediaType.UNKNOWN) type = CodecsAPI.sniff(ByteBuffer.wrap(head));
        } catch (final IOException e) {
            LOGGER.warn(IT, "Failed to sniff media type for {}", uri, e);
        }
        return new Sniffed(type != MediaType.UNKNOWN ? type : MediaType.ofExtension(uri.getPath()), registered);
    }

    // NESTED TYPES

    // THE TYPE OF A LINK AND WHETHER A MOD REGISTERED ITS FORMAT
    private record Sniffed(MediaType type, boolean registered) {}

    /**
     * A URI Source container with multiple quality support and optional secondary tracks. Each
     * {@link MediaQuality} bucket keeps one URL: the widest rendition the platform listed, then the
     * tallest, then the one with the highest frame rate, then the first listed. The headers are frozen.
     * The {@code thumbnail} opens like any link: the platform's own, or a {@code water://virtual} address for a
     * {@code VIDEO} or {@code AUDIO} source without one, whose picture is taken from the media on request. It is
     * null for the rest and without FFmpeg, and a generated one is never worth saving: ask the source each time.
     * The {@code audioTracks} are separate audio inputs played instead of the qualities' own audio, the
     * original (or default) one first (see {@link MediaPlayer#audioTracks()}).
     */
    public record Source(MediaType type, URI thumbnail, Metadata metadata, HttpHeaders headers,
                         Map<MediaQuality, URI> qualities, List<Track> audioTracks,
                         List<Track> subtitleTracks) {

        public Source {
            if (qualities.isEmpty())
                throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_MRL_SOURCE_NO_QUALITIES) + "Failed to create the Source due to no qualities");

            // DEFENSIVE UNMODIFIABLE COPY: Source IS CACHED AND SHARED ACROSS DECODE THREADS, THE MAP MUST NOT LEAK MUTABLE
            // ENUMMAP KEPT INTERNALLY FOR ORDERING/PERF; keySet() OF AN UNMODIFIABLE MAP IS ALSO SAFE TO EXPOSE
            qualities = Collections.unmodifiableMap(new EnumMap<>(qualities));
            audioTracks = audioTracks == null ? List.of() : List.copyOf(audioTracks);
            subtitleTracks = subtitleTracks == null ? List.of() : List.copyOf(subtitleTracks);
            // SHARED ACROSS PLAYER THREADS: NEVER MUTABLE
            headers = new HttpHeaders(headers).freeze();
        }

        /** Returns the URI of {@code quality}, falling back to the closest available one. */
        public URI uri(final MediaQuality quality) {
            if (this.qualities.containsKey(quality)) return this.qualities.get(quality);
            final MediaQuality closest = MediaQuality.closest(this.qualities.keySet(), quality);

            if (closest == null)
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_MRL_SOURCE_NO_QUALITY) + "Failed to resolve the Source URI due to no quality found");

            return this.qualities.get(closest);
        }

        /** Returns the first quality, in enum order, whose URI equals {@code uri}, or null when none does. */
        public MediaQuality qualityOf(final URI uri) {
            if (uri == null) return null;
            for (final var q: this.qualities.entrySet()) {
                if (uri.equals(q.getValue())) return q.getKey();
            }
            return null;
        }
    }

    /** Resolution states of an MRL; see {@link MRL#status()}. */
    public enum Status {
        FETCHING,
        LOADED,
        EXPIRED,
        ERROR,
        BLOCKED,
        FORGOTTEN;

        /** Sources are loaded and usable. */
        public boolean loaded() { return this == LOADED; }
        /** Loading failed: either a plain error or a block (mature content or the site lists). */
        public boolean failed() { return this == ERROR || this == BLOCKED; }
        /** A terminal, non-loaded state the user must regenerate from: load failures (ERROR/BLOCKED) plus stale instances (EXPIRED/FORGOTTEN). */
        public boolean regenerable() { return this == ERROR || this == BLOCKED || this == EXPIRED || this == FORGOTTEN; }

        /** A terminal state the cleanup pass may evict from the cache: every failure (ERROR/BLOCKED) plus stale successes (EXPIRED). */
        public boolean disposable() {
            // WITHOUT BLOCKED, BLOCKED ENTRIES WOULD PILE UP IN THE CACHE FOR THE JVM LIFETIME
            return this == ERROR || this == BLOCKED || this == EXPIRED;
        }
    }

    // THE CACHE AND ITS LOADERS, CREATED WHEN THE PLAYER MODULE LOADS AND KEPT FOR THE LIFE OF THE PROCESS; THE
    // SESSION MONITOR ORDERS THE CACHE SWEEP AGAINST get() AND reload()
    private static final class Session {
        final Map<URI, MRL> loaded = new ConcurrentHashMap<>(1_024);
        final ExecutorService executor = Executors.newFixedThreadPool(Math.min(4, Runtime.getRuntime().availableProcessors()), ThreadTool.workerFactory("MRL-Loader", Thread.NORM_PRIORITY - 1));
        final ExecutorService thumbnails = Executors.newFixedThreadPool(Thumbnails.THREADS, ThreadTool.workerFactory("Thumbnails", Thread.NORM_PRIORITY - 1));
        volatile long nextClean = System.currentTimeMillis() + MathUtil.minutesToMs(WaterMediaConfig.player.mrlCleanupInterval);
    }
}
