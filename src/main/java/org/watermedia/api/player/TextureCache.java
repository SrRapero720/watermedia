package org.watermedia.api.player;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.dds.DdsHeader;
import org.watermedia.api.codecs.dds.DdsMuxer;
import org.watermedia.api.codecs.dds.Ispc;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;
import org.watermedia.tools.ThreadTool;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.watermedia.WaterMedia.LOGGER;

// IMAGES KEPT ON DISK AS THE BCn BLOCKS A GPU SAMPLES, SO OPENING ONE AGAIN DECODES NOTHING. THEY LIVE IN NetworkCache, WHOSE BUDGET COUNTS
// AND EVICTS THEM. A FILE IS THE DDS OF DdsMuxer PLUS A TRAILER: "WMTX", VERSION, WIDTH AND HEIGHT OF THE SOURCE
final class TextureCache {
    private static final Marker IT = MarkerManager.getMarker(TextureCache.class.getSimpleName());

    private static final int VERSION = 1;                   // OF WHAT IS WRITTEN: ANOTHER ONE FORGETS EVERY OLDER FILE
    private static final long MAX_BYTES = 128L << 20;
    private static final int MAX_FRAMES = 4_096;            // OF A DDS
    // A PICTURE THAT TAKES LESS THAN THIS IN BGRA (A STILL OF 1024x1024) DECODES IN A FEW MS AND SAVES LITTLE MEMORY, SO IT KEEPS ITS EXACT PIXELS
    private static final long MIN_PICTURE_BYTES = 4L << 20;
    private static final long LOCAL_TTL_MS = TimeUnit.DAYS.toMillis(7);
    private static final int FAILED_LIMIT = 64;             // SOURCES THAT COULD NOT BE ENCODED, NOT TRIED AGAIN
    private static final long MAX_WAITING_BYTES = 64L << 20; // FILES HELD BY THE WORK THAT WAITS. WHAT PASSES IT IS LEFT FOR ANOTHER TIME
    private static final long SHUTDOWN_WAIT_MS = 1_000L;
    private static final int TRAILER_MAGIC = 0x58544D57;    // "WMTX"
    private static final int TRAILER_BYTES = 16;
    private static final int FOOTER_HEAD_BYTES = 12;        // OF THE DELAYS, SEE DdsHeader

    // ONE DAEMON THREAD OF THE LOWEST PRIORITY, GONE AFTER A MINUTE WITHOUT WORK
    private static final ThreadPoolExecutor ENCODER = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            ThreadTool.workerFactory("TextureCache", Thread.MIN_PRIORITY));
    static { ENCODER.allowCoreThreadTimeOut(true); }

    // GUARDED BY JOBS
    private static final Map<URI, Job> JOBS = new HashMap<>();
    private static final Set<URI> FAILED = new LinkedHashSet<>();
    private static boolean hooked;

    private TextureCache() {}

    // INTERNAL API
    // THE KEPT TEXTURES OF A SOURCE AT ITS MAXIMUM LOD WITHIN maxWidth x maxHeight (0 = NO LIMIT), OR NULL. ONE THAT CANNOT BE READ IS DELETED, SO IT
    // IS MADE AGAIN
    static Textures open(final URI uri, final HttpHeaders headers, final String accept, final int maxWidth, final int maxHeight, final GFXEngine gfx) {
        URI address = null;
        try {
            final Key key = key(uri, headers, accept, maxWidth, maxHeight, gfx);
            if (key == null) return null;
            address = key.address();
            final Path file = NetworkCache.madeFile(address);
            return file == null ? null : new Textures(file, key);
        } catch (final NoSuchFileException evicted) {
            return null;
        } catch (final IOException | RuntimeException broken) {
            LOGGER.warn(IT, "Dropping the unreadable textures of {}", uri, broken);
            if (address != null) NetworkCache.drop(address);
            return null;
        }
    }

    // ASKS FOR THE TEXTURES OF AN IMAGE BEING SHOWN, MADE IN THE BACKGROUND FROM ITS WHOLE FILE. CLOSE WHAT IT RETURNS ONCE THE IMAGE IS NOT WANTED: THE
    // WORK STOPS WITH ITS LAST ONE. NULL WHEN THEY ARE NOT WORTH IT, DO NOT FIT OR CANNOT BE MADE
    static Closeable make(final URI uri, final HttpHeaders headers, final String accept, final int maxWidth, final int maxHeight, final GFXEngine gfx, final ByteBuffer source, final MediaInfo info) {
        final MediaInfo.Track track = info.video();
        if (track == null || track.frameCount() <= 0 || track.frameCount() > MAX_FRAMES || info.muldex().equals(Muldex.DDS)) return null;
        final int width = MediaPlayer.scaled(track.width(), maxWidth, 100), height = MediaPlayer.scaled(track.height(), maxHeight, 100);
        if (!Limits.fits(width, height) || (long) width * height * 4L * track.frameCount() < MIN_PICTURE_BYTES) return null;
        final Job job;
        try {
            final Key key = key(uri, headers, accept, maxWidth, maxHeight, gfx);
            // ANOTHER SIZE MEANS THE SOURCE CHANGED AFTER THE PLAYER READ IT
            if (key == null || key.stamp().size() != source.remaining() || !fits(key.codecs()[0], width, height, track.frameCount())) return null;
            synchronized (JOBS) {
                if (FAILED.contains(key.address())) return null;
                final Job running = JOBS.get(key.address());
                if (running == null && (NetworkCache.madeFile(key.address()) != null || !Ispc.available())) return null;
                if (running == null && !JOBS.isEmpty() && source.remaining() + JOBS.values().stream().mapToLong(waiting -> waiting.key.stamp().size()).sum() > MAX_WAITING_BYTES) return null;
                job = running != null ? running : new Job(uri, key, source.slice(), track, width, height);
                job.wanted++;
                if (running == null) {
                    JOBS.put(key.address(), job);
                    if (!hooked) Runtime.getRuntime().addShutdownHook(new Thread(TextureCache::shutdown, "TextureCache-Shutdown"));
                    hooked = true;
                    ENCODER.execute(job);
                }
            }
        } catch (final IOException | RuntimeException failure) {
            LOGGER.debug(IT, "The textures of {} are not kept", uri, failure);
            return null;
        }
        return new Making(job);
    }

    // PRIVATE HELPERS
    // WHERE THE TEXTURES OF A SOURCE GO, OR NULL FOR ONE THAT IS NOT KEPT: A CACHE THAT IS OFF, A SOURCE THAT IS NEITHER A LOCAL FILE NOR STORED (no-store,
    // EXPIRED, virtual) OR AN ENGINE WITHOUT BLOCKS, WHICH OPENGL IS UNTIL ITS RENDER THREAD ANSWERS
    private static Key key(final URI uri, final HttpHeaders headers, final String accept, final int maxWidth, final int maxHeight, final GFXEngine gfx) throws IOException {
        if (!WaterMediaConfig.player.tx.cache) return null;
        // S3TC FIRST, SEE GLEngine.probe
        final boolean s3tc = gfx.supports(PixelFormat.BC1) && gfx.supports(PixelFormat.BC3);
        final String[] codecs = switch (WaterMediaConfig.player.tx.cacheCodec) {
            case BC7 -> gfx.supports(PixelFormat.BC7) ? new String[] { Codec.BC7 } : s3tc ? new String[] { Codec.BC1, Codec.BC3 } : null;
            case BC3 -> s3tc ? new String[] { Codec.BC3 } : null;
            case BC1 -> s3tc ? new String[] { Codec.BC1, Codec.BC3 } : null;
        };
        if (codecs == null) return null;

        final NetworkCache.Stamp stamp;
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            final Path file = Path.of(uri);
            stamp = new NetworkCache.Stamp(uri + ":" + Files.getLastModifiedTime(file).toMillis(), Files.size(file), System.currentTimeMillis() + LOCAL_TTL_MS);
        } else stamp = NetworkCache.stamp(uri, headers, accept);
        if (stamp == null) return null;
        // THE SETTINGS THAT CHANGE WHAT A DECODER GIVES COUNT TOO
        final String identity = String.join("\n", String.valueOf(VERSION), stamp.name(), String.valueOf(stamp.size()), maxWidth + "x" + maxHeight, String.join("/", codecs),
                WaterMediaConfig.codecs.svg.maxSize + "," + WaterMediaConfig.codecs.png.useBKGDChunk + "," + WaterMediaConfig.codecs.vp8.brokenTokens);
        return new Key(URI.create("water://textures/" + HexFormat.of().formatHex(DataTool.sha256(identity.getBytes(StandardCharsets.UTF_8)))), stamp, codecs);
    }

    private static boolean fits(final String codec, final int width, final int height, final int frames) {
        final long bytes = DdsHeader.BYTES + PixelFormat.valueOf(codec).frameBytes(width, height, 8) * frames + FOOTER_HEAD_BYTES + (long) Long.BYTES * frames + TRAILER_BYTES;
        return bytes <= Math.min(MAX_BYTES, DataTool.megabytes(Math.max(1L, WaterMediaConfig.player.cacheBudget)));
    }

    // STOPS THE WORK BEFORE THE PROCESS ENDS, SO ITS UNFINISHED FILE IS DELETED
    private static void shutdown() {
        synchronized (JOBS) { for (final Job job: JOBS.values()) job.cancelled = true; }
        ENCODER.shutdown();
        try { ENCODER.awaitTermination(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS); }
        catch (final InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static boolean transparent(final Frame rgba) {
        final IntBuffer pixels = rgba.pixels().duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 0; i < pixels.limit(); i++) if (pixels.get(i) >>> 24 != 0xFF) return true;
        return false;
    }

    // NESTED TYPES
    // WHERE TEXTURES GO, THE BODY THEY ARE MADE FROM AND THE CODECS TO TRY: THE SECOND ONE WHEN THE FIRST CANNOT HOLD THE TRANSPARENCY OF THE IMAGE
    private record Key(URI address, NetworkCache.Stamp stamp, String[] codecs) {}

    // ONE IMAGE BEING ENCODED FOR EVERYONE WHO SHOWS IT. IT DECODES THE FILE AGAIN: THE FRAMES OF A PLAYER COME LATE, SKIPPED OR SCALED BY ITS LOD, AND
    // KEEPING THEM ALL WOULD TAKE THEIR SIZE IN BGRA, WHILE THIS HOLDS ONE FRAME NEXT TO THE FILE
    private static final class Job implements Runnable {
        private final URI uri;
        private final Key key;
        private ByteBuffer source; // null ONCE IT ENDED, AS THE PLAYERS HOLD THE JOB FOR LONGER
        private final MediaInfo.Track track;
        private final int width, height;
        private int wanted; // GUARDED BY JOBS
        private volatile boolean cancelled;

        private Job(final URI uri, final Key key, final ByteBuffer source, final MediaInfo.Track track, final int width, final int height) {
            this.uri = uri;
            this.key = key;
            this.source = source;
            this.track = track;
            this.width = width;
            this.height = height;
        }

        @Override
        public void run() {
            final long started = System.nanoTime();
            boolean kept = false;
            try {
                for (final String codec: this.key.codecs()) {
                    if (kept || this.cancelled || !fits(codec, this.width, this.height, this.track.frameCount())) break;
                    kept = this.encode(codec);
                    if (kept) LOGGER.debug(IT, "Kept {} as {} {}x{} in {} ms", this.uri, codec, this.width, this.height, (System.nanoTime() - started) / 1_000_000L);
                }
            } catch (final IOException | RuntimeException | LinkageError failure) {
                LOGGER.warn(IT, "The textures of {} could not be kept", this.uri, failure);
            }
            this.source = null;
            synchronized (JOBS) {
                JOBS.remove(this.key.address(), this);
                if (kept || this.cancelled) return;
                FAILED.add(this.key.address());
                if (FAILED.size() > FAILED_LIMIT) FAILED.remove(FAILED.iterator().next());
            }
        }

        // FALSE WHEN IT WAS CANCELLED, NOT STORED, OR THE CODEC CANNOT HOLD THE IMAGE
        private boolean encode(final String codec) throws IOException {
            final Path part = NetworkCache.part();
            if (part == null) return false;
            // THE NEXT EFFORT GAINS 0.6 dB OVER 51 AND TAKES 7 TIMES AS LONG
            final Encoding encoding = Encoding.DEFAULT.effort(Encoding.Effort.ULTRAFAST);
            try (final Demuxer demuxer = CodecsAPI.demuxer(this.source.duplicate())) {
                demuxer.resample(Resampler.frames(PixelFormat.RGBA));
                final DdsMuxer muxer = new DdsMuxer(FileChannel.open(part, StandardOpenOption.WRITE), encoding);
                try {
                    muxer.video(this.width, this.height, this.track.fps() > 0f ? Math.min(1_000f, this.track.fps()) : 1f, codec);
                    for (Frame frame = demuxer.frame(); frame != null; frame = demuxer.frame(frame)) {
                        if (this.cancelled || codec.equals(Codec.BC1) && transparent(frame)) return false;
                        muxer.frame(frame);
                    }
                    if (this.cancelled) return false;
                    muxer.close();
                } finally {
                    muxer.abort();
                }
                Files.write(part, ByteBuffer.allocate(TRAILER_BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(TRAILER_MAGIC).putInt(VERSION).putInt(this.track.width()).putInt(this.track.height()).array(),
                        StandardOpenOption.APPEND);
                return NetworkCache.make(this.key.address(), part, this.key.stamp().expiresAt());
            } finally {
                Files.deleteIfExists(part);
            }
        }
    }

    // ONE WHO WANTS THE TEXTURES OF A JOB
    private static final class Making implements Closeable {
        private final Job job;
        private boolean closed; // GUARDED BY JOBS

        private Making(final Job job) { this.job = job; }

        @Override
        public void close() {
            synchronized (JOBS) {
                if (this.closed) return;
                this.closed = true;
                if (--this.job.wanted > 0) return;
                this.job.cancelled = true;
                JOBS.remove(this.job.key.address(), this.job);
                ENCODER.remove(this.job);
            }
        }
    }

    // THE KEPT TEXTURES AS A SOURCE: ITS FRAMES ARE BLOCKS, READ ONE BY ONE INTO DIRECT MEMORY, AND IT SEEKS TO ANY OF THEM. IT READS THROUGH A CHANNEL, NOT A
    // MAPPING, SO WINDOWS STILL LETS THE CACHE EVICT THE FILE
    static final class Textures extends Demuxer {
        private final Path path;
        private final URI address;
        private FileChannel file;
        private boolean broken; // A FRAME DID NOT READ, SO THE FILE GOES
        private final MediaInfo info;
        private final int sourceWidth, sourceHeight;
        private final int frameBytes;
        private final long[] times, delays;
        private int next;

        private Textures(final Path path, final Key key) throws IOException {
            this.path = path;
            this.address = key.address();
            this.file = FileChannel.open(path, StandardOpenOption.READ);
            try {
                final long size = this.file.size();
                final DdsHeader.Info header = DdsHeader.read(this.bytes(0L, (int) Math.min(size, DdsHeader.BYTES)));
                final int count = header.arraySize();
                this.frameBytes = (int) header.frameBytes();
                final long end = DdsHeader.BYTES + (long) this.frameBytes * count;
                final int footer = count > 1 ? FOOTER_HEAD_BYTES + count * Long.BYTES : 0;
                if (size != end + footer + TRAILER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_TEXTURECACHE_SIZE) + "Failed to read the textures due to truncated data: " + size + " of " + (end + footer + TRAILER_BYTES) + " bytes");
                final ByteBuffer trailer = this.bytes(end + footer, TRAILER_BYTES);
                if (trailer.getInt() != TRAILER_MAGIC || trailer.getInt() != VERSION || !List.of(key.codecs()).contains(header.format().name()))
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_TEXTURECACHE_TRAILER) + "Failed to read the textures due to a broken trailer or another codec: " + header.format());
                this.sourceWidth = trailer.getInt();
                this.sourceHeight = trailer.getInt();

                this.delays = footer == 0 ? new long[1] : DdsHeader.readFooter(this.bytes(end, footer), count);
                this.times = new long[count];
                long total = 0L;
                for (int i = 0; i < count; i++) {
                    this.times[i] = total;
                    if (this.delays[i] < 0L || this.delays[i] > Integer.MAX_VALUE) throw new CodecException(DataTool.errCode(WaterMedia.ERR_TEXTURECACHE_DELAYS) + "Failed to read the textures due to invalid delays");
                    total += this.delays[i];
                }
                // A BROKEN FOOTER READS AS NO DELAYS, WHICH AN ANIMATION ALWAYS HAS
                if (count > 1 && total == 0L) throw new CodecException(DataTool.errCode(WaterMedia.ERR_TEXTURECACHE_TIMELESS) + "Failed to read the textures due to missing delays");
                this.info = new MediaInfo(Muldex.DDS, total, List.of(new MediaInfo.Track(0, header.format().name(), MediaType.IMAGE, header.width(), header.height(), header.format(), 8, Colorimetry.SRGB,
                        header.format() != PixelFormat.BC1, false, total > 0L ? count * 1_000f / total : 0f, count, count > 1 ? ImageData.REPEAT_FOREVER : 1, 0, 0, 0L, null, null)), MediaMetadata.EMPTY);
            } catch (final IOException | RuntimeException failure) {
                IOTool.closeQuietly(this.file);
                throw failure;
            }
        }

        // INTERNAL API
        int sourceWidth() { return this.sourceWidth; }
        int sourceHeight() { return this.sourceHeight; }

        @Override
        public MediaInfo info() { return this.info; }

        // PROTECTED HOOKS
        @Override
        protected Packet read() {
            if (this.next == this.times.length) return null;
            final int index = this.next++;
            return new Place(this.info.video(), index, this.times[index], this.delays[index]);
        }

        @Override
        protected boolean move(final long timeMs) {
            this.next = 0;
            while (this.next + 1 < this.times.length && this.times[this.next + 1] <= timeMs) this.next++;
            return true;
        }

        @Override
        protected Decoder open(final MediaInfo.Track track) { return new Blocks(track); }

        @Override
        protected void free() {
            IOTool.closeQuietly(this.file);
            if (this.broken) NetworkCache.drop(this.address);
        }

        // PRIVATE HELPERS
        private ByteBuffer bytes(final long at, final int length) throws IOException { return this.fill(ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN), at); }

        private ByteBuffer fill(final ByteBuffer into, final long at) throws IOException {
            // AN INTERRUPT CLOSES THE CHANNEL OF WHOEVER READS, AND A PLAYER INTERRUPTS THE THREAD THAT DECODES EACH TIME IT TURNS
            boolean interrupted = Thread.interrupted();
            try {
                while (into.hasRemaining()) try {
                    if (this.file.read(into, at + into.position()) < 0) throw new EOFException(DataTool.errCode(WaterMedia.ERR_TEXTURECACHE_READ) + "Failed to read the textures due to a file shorter than before");
                } catch (final ClosedByInterruptException e) {
                    this.file = FileChannel.open(this.path, StandardOpenOption.READ);
                    interrupted |= Thread.interrupted();
                }
                return into.flip();
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        // NESTED TYPES
        // READS THE BLOCKS OF A PACKET FROM THE FILE INTO THE ONE BUFFER Demuxer COPIES EACH FRAME FROM
        private final class Blocks extends CanvasDecoder {
            private ByteBuffer blocks;
            private Packet pending;

            private Blocks(final MediaInfo.Track track) { super(track); }

            @Override
            public void packet(final Packet packet) { this.pending = packet; }

            @Override
            public void flush() { this.pending = null; }

            @Override
            protected ByteBuffer compose() throws IOException {
                final Packet packet = this.pending;
                if (packet == null) return null;
                this.pending = null;
                if (this.blocks == null) this.blocks = ByteBuffer.allocateDirect(Textures.this.frameBytes).order(ByteOrder.LITTLE_ENDIAN);
                this.shown(packet.timeMs(), packet.durationMs());
                Textures.this.broken = true;
                final ByteBuffer read = Textures.this.fill(this.blocks.clear(), DdsHeader.BYTES + (long) ((Place) packet).index * Textures.this.frameBytes);
                Textures.this.broken = false;
                return read;
            }
        }

        // A FRAME BY ITS PLACE IN THE FILE, READ ONLY WHEN IT IS SHOWN
        private static final class Place extends Packet {
            private final int index;

            private Place(final MediaInfo.Track track, final int index, final long timeMs, final long durationMs) {
                super(track, ByteBuffer.allocate(0), timeMs, durationMs, true);
                this.index = index;
            }
        }
    }
}
