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
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.codecs.ffmpeg.FFAbort;
import org.watermedia.api.codecs.ffmpeg.FFCodecs;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.codecs.ffmpeg.FFDemuxer;
import org.watermedia.api.codecs.ffmpeg.FFSource;
import org.watermedia.api.codecs.png.PngMuxer;
import org.watermedia.api.network.NetworkAPI;
import org.watermedia.api.platform.internal.WaterPlatform;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.NetRequest;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.ThreadTool;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.watermedia.WaterMedia.LOGGER;

// THE PICTURES BEHIND water://virtual/<sha256 of the MRL address>-<source index>-thumbnail: THEIR ADDRESSES, HOW THEY ARE TAKEN OUT OF
// THE MEDIA AND WHERE THEY ARE KEPT. MRL DECIDES WHEN
final class Thumbnails {
    private static final Marker IT = MarkerManager.getMarker(Thumbnails.class.getSimpleName());

    static final int THREADS = 2;
    static final long LIMIT_MS = 15_000L;                 // WHOLE TIME ONE PICTURE MAY TAKE
    private static final int REQUEST_TIMEOUT_MS = 5_000;
    private static final int MAX_WIDTH = 640;
    private static final int MAX_HEIGHT = 360;
    private static final int MEMORY_LIMIT = 64;           // PICTURES THAT MAY NOT TOUCH THE DISK, A FEW HUNDRED KB EACH
    private static final long DEFAULT_TTL_MS = TimeUnit.DAYS.toMillis(7);
    private static final long LIVE_TTL_MS = TimeUnit.MINUTES.toMillis(10);
    private static final Pattern SHARE = Pattern.compile("[/\\\\]{2,}([^/\\\\]*)");
    private static final String DISGUISED = "%3F";        // A HOST THE SITE LISTS NEVER TRUST
    private static final Pattern PATH = Pattern.compile("/([0-9a-f]{64})-(\\d{1,9})-thumbnail");

    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, ThreadTool.workerFactory("Thumbnails-Timer", Thread.NORM_PRIORITY));
    static { TIMER.setRemoveOnCancelPolicy(true); }

    // GUARDED BY ITSELF, THE LEAST USED GOES FIRST
    private static final Map<URI, Image> MEMORY = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<URI, Image> eldest) { return this.size() > MEMORY_LIMIT; }
    };

    private Thumbnails() {}

    // ADDRESSES
    static boolean virtual(final URI uri) {
        return NetworkAPI.PROTOCOL_WATER.equalsIgnoreCase(uri.getScheme()) && WaterPlatform.HOST_VIRTUAL.equalsIgnoreCase(uri.getHost());
    }

    static String hash(final URI uri) {
        return HexFormat.of().formatHex(DataTool.sha256(uri.toString().getBytes(StandardCharsets.UTF_8)));
    }

    static URI address(final String hash, final int index) {
        return URI.create(NetworkAPI.PROTOCOL_WATER + "://" + WaterPlatform.HOST_VIRTUAL + "/" + hash + "-" + index + "-thumbnail");
    }

    static Address parse(final URI uri) {
        final Matcher path = PATH.matcher(uri.getPath() == null ? "" : uri.getPath());
        if (!path.matches()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_ADDRESS) + "Failed to read the thumbnail address: " + uri);
        return new Address(path.group(1), Integer.parseInt(path.group(2)));
    }

    // WHO SERVES A LINK, WHICH IS ALL THE SITE LISTS JUDGE AND ALL THAT IS KEPT OF IT: THE REST MAY CARRY A TOKEN OR A PASSWORD
    static URI site(final URI address) {
        URI link = address;
        while ("jar".equalsIgnoreCase(link.getScheme())) {
            final String inner = link.getRawSchemeSpecificPart();
            final int entry = inner.indexOf("!/");
            link = URI.create(entry < 0 ? inner : inner.substring(0, entry));
        }
        String host = link.getHost();
        if (host == null && link.getRawAuthority() != null) {
            host = link.getRawAuthority();
            host = host.substring(host.indexOf('@') + 1);
            final int port = host.lastIndexOf(':');
            if (port >= 0 && !host.endsWith("]")) host = host.substring(0, port);
            if (host.isEmpty() || host.indexOf('@') >= 0 || host.indexOf('%') >= 0) host = DISGUISED;
        }
        if ("file".equalsIgnoreCase(link.getScheme()) && (host == null || host.equalsIgnoreCase("localhost") || host.equals("~"))) {
            // A PATH THAT STARTS WITH TWO SEPARATORS IS A WINDOWS SHARE, SERVED BY ITS FIRST NAME
            final String path = link.isOpaque() ? link.getSchemeSpecificPart() : link.getPath();
            final Matcher share = SHARE.matcher(path == null ? "" : path);
            if (share.lookingAt()) host = share.group(1).isBlank() ? DISGUISED : share.group(1);
        }
        try { return URI.create(link.getScheme() + "://" + (host == null ? "" : host) + "/"); }
        catch (final IllegalArgumentException unreadable) { return URI.create(link.getScheme() + "://" + DISGUISED + "/"); }
    }

    // STORAGE
    // THE KEPT PICTURE, OR NULL WITHOUT ONE THAT STILL SHOWS source. WITHOUT A SOURCE (NULL) THE FILE OF A LOCAL ONE CANNOT BE CHECKED, SO IT DOES
    // NOT COUNT. THE SITE LISTS JUDGE THE SITE STORED WITH IT BEFORE ITS MEDIA IS LOOKED AT
    static Image cached(final URI address, final MRL.Source source) throws IOException {
        final Image image = kept(address);
        if (image == null) return null;
        MediaPlayer.checkSite(image.site());
        final boolean alive = image.expiresAt() > System.currentTimeMillis();
        if (alive && source == null) return image.stamp().isEmpty() ? image : null;
        if (alive && image.stamp().equals(stamp(media(source)))) return image;
        drop(address);
        return null;
    }

    // THE PICTURE AS IT WAS KEPT, WHICH COUNTS AS USED, OR NULL
    static Image kept(final URI address) throws IOException {
        Image image;
        synchronized (MEMORY) { image = MEMORY.get(address); }
        if (image == null && WaterMediaConfig.player.tx.cache) {
            final NetworkCache.CachedBytes stored = NetworkCache.made(address);
            if (stored != null) try {
                image = Image.read(stored.bytes(), stored.expiresAt());
            } catch (final IOException | IllegalArgumentException broken) {
                LOGGER.debug(IT, "Dropping the unreadable thumbnail {}", address, broken);
                drop(address);
            }
        }
        return image;
    }

    static void keep(final URI address, final Image image) throws IOException {
        drop(address);
        if (image.expiresAt() <= System.currentTimeMillis()) return; // THE ORIGIN EXPIRED MEANWHILE
        if (image.storable() && WaterMediaConfig.player.tx.cache && NetworkCache.make(address, image.write(), image.expiresAt())) return;
        synchronized (MEMORY) { MEMORY.put(address, image); }
    }

    static void drop(final URI address) {
        synchronized (MEMORY) { MEMORY.remove(address); }
        NetworkCache.drop(address);
    }

    // GENERATION
    // TAKES THE PICTURE OF ONE SOURCE WITHIN LIMIT_MS, ON THE CALLING THREAD. expires IS THE END OF THE ORIGIN, OR NULL
    static Image generate(final URI origin, final MRL.Source source, final Instant expires) throws IOException {
        final URI media = media(source);
        final String stamp = stamp(media);
        final Limit limit = new Limit();
        final ScheduledFuture<?> timer = TIMER.schedule(limit, LIMIT_MS, TimeUnit.MILLISECONDS);
        try {
            final Head head = head(media, source);
            final boolean own = Registry.registered() && registered(head.bytes());
            final ByteBuffer whole = own ? ByteBuffer.wrap(NetworkCache.read(media, source.headers(), NetRequest.ACCEPT_MEDIA,
                    DataTool.megabytes(Math.max(1L, WaterMediaConfig.codecs.maxRegisteredSourceSize)), head.storable() && WaterMediaConfig.player.tx.cache).bytes()) : null;
            limit.free();

            try (final Demuxer demuxer = own ? CodecsAPI.demuxer(whole) : new FFDemuxer(FFSource.open(media, source.headers(), limit.abort))) {
                final MediaInfo info = demuxer.info();
                MediaInfo.Track cover = null;
                for (final MediaInfo.Track track: info.tracks()) if (cover == null && track.cover()) cover = track;
                final MediaInfo.Track first = source.type() == MediaType.AUDIO ? cover : info.video();
                final MediaInfo.Track track = first != null ? first : cover != null ? cover : info.video();
                if (track == null) throw new NoPicture("The media has no picture: " + origin);

                final boolean live = demuxer instanceof final FFDemuxer ffmpeg && ffmpeg.live();
                final Frame picture = picture(demuxer, track, live ? 0L : info.durationMs() / 10L, live, track.cover() ? 0 : info.metadata().rotation(), limit);
                final ByteArrayOutputStream png = new ByteArrayOutputStream();
                try (final PngMuxer muxer = new PngMuxer(png, null)) {
                    muxer.video(picture.width(), picture.height(), 1f);
                    muxer.frame(picture);
                }
                final long end = expires != null ? expires.toEpochMilli() : System.currentTimeMillis() + (live ? LIVE_TTL_MS : DEFAULT_TTL_MS);
                return new Image(png.toByteArray(), picture.width(), picture.height(), site(origin), stamp, end, head.storable());
            }
        } catch (final IOException | RuntimeException failure) {
            // THE DEMUXER ABORTS TOO WHEN IT CLOSES, SO ONLY THE TIMER TELLS
            if (limit.passed) throw new IOException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_LIMIT) + "Failed to take the thumbnail within " + LIMIT_MS + " ms: " + media, failure);
            throw failure;
        } finally {
            timer.cancel(false);
            limit.free();
        }
    }

    // THE FIRST PICTURE FROM timeMs ON, UPRIGHT AND SCALED. A KEYFRAME ALONE IS ENOUGH FOR ALMOST EVERY CODEC AND SAVES READING ITS GROUP, AND
    // ONE THAT GIVES NOTHING THAT WAY IS DECODED IN ORDER. A SOURCE THAT CANNOT GO BACK TO IT IS DECODED IN ORDER FROM THE START
    private static Frame picture(final Demuxer demuxer, final MediaInfo.Track track, final long timeMs, final boolean live, final int rotation, final Limit limit) throws IOException {
        demuxer.select(track);
        // ONE THREAD OF THE CPU, SO A THUMBNAIL NEVER COMPETES WITH WHAT PLAYS
        try (final Decoder decoder = demuxer instanceof final FFDemuxer ffmpeg && !track.cover() && FFCodecs.decodes(track.codec())
                ? ffmpeg.decoder(track, new FFDecoder.Target(true, false, 1, null)) : demuxer.decoder(track)) {
            for (final boolean alone: new boolean[] { true, false }) {
                if (alone && live || !demuxer.seek(timeMs) && alone) continue;
                boolean started = false;
                for (Packet packet; (packet = demuxer.packet()) != null;) {
                    if (limit.passed) {
                        packet.close();
                        throw new IOException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_ABORTED) + "Failed to decode the thumbnail, it was aborted");
                    }
                    started |= packet.key();
                    if (!started) {
                        packet.close();
                        continue;
                    }
                    decoder.packet(packet);
                    if (alone) decoder.packet(null);
                    final Frame picture = upright(decoder.frame(), rotation);
                    if (picture != null) return picture;
                    if (alone) break;
                }
                if (!alone) {
                    decoder.packet(null);
                    final Frame picture = upright(decoder.frame(), rotation);
                    if (picture != null) return picture;
                }
                decoder.flush();
            }
        }
        throw new NoPicture("No picture of the media decodes: " + track);
    }

    private static Frame upright(final IFrame frame, final int rotation) throws IOException {
        if (frame == null) return null;
        final boolean turned = rotation == 90 || rotation == 270;
        final int width = turned ? frame.height() : frame.width();
        final int height = turned ? frame.width() : frame.height();
        final double scale = Math.min(1.0, Math.min((double) MAX_WIDTH / width, (double) MAX_HEIGHT / height));
        final int w = Math.max(1, (int) Math.round(width * scale));
        final int h = Math.max(1, (int) Math.round(height * scale));
        final Frame small;
        try (final Resampler resampler = Resampler.frames(PixelFormat.BGRA, turned ? h : w, turned ? w : h)) {
            small = resampler.frame(frame);
        } finally {
            if (frame instanceof final VirtualFrame virtual) virtual.close();
        }
        if (rotation == 0) return small;
        final ByteBuffer pixels = ByteBuffer.allocateDirect(w * h * 4).order(small.pixels().order());
        // THE EXIF ORIENTATION OF A CLOCKWISE TURN
        DataTool.orient(small.pixels().slice().order(small.pixels().order()), pixels, small.width(), small.height(), 4, rotation == 90 ? 6 : rotation == 180 ? 3 : 8);
        return Frame.of(pixels, w, h, PixelFormat.BGRA);
    }

    // UTILITY
    // THE QUALITY THAT ALREADY HAS ABOUT THE SIZE OF THE THUMBNAIL
    private static URI media(final MRL.Source source) { return source.uri(MediaQuality.LOW); }

    // WHAT FFMPEG DOES NOT TELL: WHETHER THE SERVER LETS THE MEDIA BE STORED, AND THE FIRST BYTES WHEN A MOD REGISTERED A FORMAT
    private static Head head(final URI media, final MRL.Source source) throws IOException {
        final boolean web = IOTool.web(media);
        if (!web && !(Registry.registered() && "file".equalsIgnoreCase(media.getScheme()))) return new Head(true, new byte[0]);
        // NO MORE THAN THE LONGEST SIGNATURE: A LIVE SOURCE MAY SEND LITTLE ELSE
        final int signature = Registry.signature();
        try (final NetRequest request = new NetRequest(media).headers(source.headers()).header("Range", "bytes=0-" + Math.max(0, signature - 1))
                .connectTimeout(REQUEST_TIMEOUT_MS).readTimeout(REQUEST_TIMEOUT_MS).send()) {
            final String control = request.header("Cache-Control");
            final boolean storable = control == null || !control.toLowerCase(Locale.ROOT).contains("no-store");
            if (signature == 0 || request.statusCode() >= 400) return new Head(storable, new byte[0]);
            try (final InputStream in = request.inputStream()) {
                // A SOCKET IGNORES THE INTERRUPT OF THE LIMIT, SO ONE THAT TRICKLES IS ASKED BETWEEN READS
                final byte[] bytes = new byte[signature];
                int length = 0;
                for (int read; length < signature && !Thread.currentThread().isInterrupted() && (read = in.read(bytes, length, signature - length)) > 0;) length += read;
                return new Head(storable, Arrays.copyOf(bytes, length));
            }
        }
    }

    static boolean registered(final byte[] head) {
        final Registry.Format format = Registry.format(ByteBuffer.wrap(head), 0);
        return format != null && format.demuxer() != null;
    }

    // SIZE AND DATE OF A LOCAL FILE, SO ANOTHER ONE UNDER ITS NAME GETS ANOTHER THUMBNAIL; EMPTY FOR A REMOTE ONE
    private static String stamp(final URI media) {
        if (!"file".equalsIgnoreCase(media.getScheme())) return "";
        try {
            final Path file = Path.of(media);
            return Files.size(file) + "@" + Files.getLastModifiedTime(file).toMillis();
        } catch (final IOException | RuntimeException missing) {
            return "missing";
        }
    }

    // NESTED TYPES
    // ENDS THE WORK OF ITS THREAD: IT IS INTERRUPTED WHILE IT WAITS OUTSIDE THE DEMUXER, AND FFMPEG IS CUT WHERE IT IS LOADED
    private static final class Limit implements Runnable {
        private final FFAbort abort = CodecsAPI.ffmpegLoaded() ? new FFAbort() : null;
        private Thread waiter = Thread.currentThread(); // GUARDED BY this
        private volatile boolean passed;

        @Override
        public void run() {
            synchronized (this) {
                this.passed = true;
                if (this.waiter != null) this.waiter.interrupt();
            }
            if (this.abort != null) this.abort.abort();
        }

        // NO INTERRUPT COMES FROM HERE ON, AND THE POOL THREAD GOES ON WITHOUT THE ONE THAT CAME. ON THE THREAD THAT WAITS
        private synchronized void free() {
            if (this.waiter != null && this.passed) Thread.interrupted();
            this.waiter = null;
        }
    }

    record Address(String hash, int index) {}

    private record Head(boolean storable, byte[] bytes) {}

    // A PNG, WHO SERVES THE MRL IT CAME FROM, WHICH THE SITE LISTS JUDGE, AND THE STAMP OF ITS FILE WHEN IT IS LOCAL
    record Image(byte[] png, int width, int height, URI site, String stamp, long expiresAt, boolean storable) {
        private byte[] write() throws IOException {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream(this.png.length + 512);
            try (final DataOutputStream out = new DataOutputStream(bytes)) {
                for (final String text: new String[] { this.site.toString(), this.stamp }) {
                    final byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(encoded.length);
                    out.write(encoded);
                }
                out.writeInt(this.width);
                out.writeInt(this.height);
                out.write(this.png);
            }
            return bytes.toByteArray();
        }

        private static Image read(final byte[] stored, final long expiresAt) throws IOException {
            try (final DataInputStream in = new DataInputStream(new ByteArrayInputStream(stored))) {
                final String[] texts = new String[2];
                for (int i = 0; i < texts.length; i++) {
                    final int length = in.readInt();
                    if (length < 0 || length > in.available()) throw new IOException(DataTool.errCode(WaterMedia.ERR_THUMBNAIL_STORED) + "Failed to read the stored thumbnail due to a broken header");
                    texts[i] = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                }
                final int width = in.readInt();
                final int height = in.readInt();
                return new Image(in.readAllBytes(), width, height, URI.create(texts[0]), texts[1], expiresAt, true);
            }
        }
    }

    // THE MEDIA IS FINE BUT SHOWS NOTHING, LIKE A SONG WITHOUT A COVER, WHICH IS NO FAILURE TO REPORT
    static final class NoPicture extends IOException {
        NoPicture(final String message) { super(message); }
    }
}
