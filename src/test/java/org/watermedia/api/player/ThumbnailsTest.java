package org.watermedia.api.player;

import me.srrapero720.waterconfig.WaterConfig;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.png.PngDemuxer;
import org.watermedia.api.platform.Platform;
import org.watermedia.api.platform.Platform.Quality;
import org.watermedia.api.platform.Platform.Source;
import org.watermedia.api.platform.PlatformAPI;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.Origin;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.RegisteredFormats;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies the generated thumbnails: which sources give an address, the picture taken from videos, songs and registered formats,
 * the origin they need and wait for without holding a loader, the site lists that judge it, and how long and where they are kept.
 */
@DisplayName("Thumbnails")
public class ThumbnailsTest {
    private static final long TIMEOUT_MS = 20_000L;
    private static final int FPS = 5;
    private static byte[] clip; // 20 s OF 1280x720 VP9, BLACK FOR ITS FIRST SECOND AND WHITE AFTER IT

    private boolean cache;
    private boolean blacklistEnable;
    private String[] blacklistSites;
    private boolean whitelistEnable;
    private boolean whitelistTrust;
    private String[] whitelistSites;

    // INTERNAL API
    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
        this.cache = WaterMediaConfig.player.tx.cache;
        this.blacklistEnable = WaterMediaConfig.player.blacklist.enable;
        this.blacklistSites = WaterMediaConfig.player.blacklist.sites;
        this.whitelistEnable = WaterMediaConfig.player.whitelist.enable;
        this.whitelistTrust = WaterMediaConfig.player.whitelist.trustLocal;
        this.whitelistSites = WaterMediaConfig.player.whitelist.sites;
        if (clip != null) return;
        final Path file = file(".webm");
        try (final Muxer writer = CodecsAPI.muxer(Muldex.WEBM, file)) {
            writer.video(1_280, 720, FPS, Codec.VP9);
            for (int f = 0; f < 20 * FPS; f++) {
                final ByteBuffer frame = ByteBuffer.allocateDirect(1_280 * 720 * 4);
                while (frame.hasRemaining()) frame.putInt(f < FPS ? 0x000000FF : 0xFFFFFFFF);
                writer.frame(Frame.of(frame.flip(), 1_280, 720, PixelFormat.BGRA));
            }
        }
        clip = Files.readAllBytes(file);
    }

    @AfterEach
    void restore() {
        WaterMediaConfig.player.tx.cache = this.cache;
        WaterMediaConfig.player.blacklist.enable = this.blacklistEnable;
        WaterMediaConfig.player.blacklist.sites = this.blacklistSites;
        WaterMediaConfig.player.whitelist.enable = this.whitelistEnable;
        WaterMediaConfig.player.whitelist.trustLocal = this.whitelistTrust;
        WaterMediaConfig.player.whitelist.sites = this.whitelistSites;
    }

    // UTILITY
    // A FRESH NAME UNDER build/ PER CALL, AS THE MRL CACHE LIVES AS LONG AS THE JVM
    private static Path file(final String extension) throws IOException {
        final Path folder = Files.createDirectories(WaterMedia.cwd().resolve("build/thumbnails"));
        final Path file = folder.resolve("media-" + System.nanoTime() + extension);
        file.toFile().deleteOnExit();
        return file;
    }

    private static MRL settled(final MRL mrl) {
        assertTrue(mrl.await(TIMEOUT_MS), () -> mrl.uri() + " is still fetching");
        return mrl;
    }

    private static MRL loaded(final URI uri) {
        final MRL mrl = settled(PlayerAPI.mrl(uri));
        assertSame(MRL.Status.LOADED, mrl.status(), () -> uri + " did not load: " + mrl.exception());
        return mrl;
    }

    private static MRL local(final byte[] media, final String extension) throws IOException { return loaded(Files.write(file(extension), media).toUri()); }

    private static URI address(final URI origin, final int index) throws Exception {
        final byte[] hash = MessageDigest.getInstance("SHA-256").digest(origin.toString().getBytes(StandardCharsets.UTF_8));
        return URI.create("water://virtual/" + HexFormat.of().formatHex(hash) + "-" + index + "-thumbnail");
    }

    // THE PICTURE A PLAYER WOULD SHOW
    private static Frame picture(final URI thumbnail) throws IOException {
        return CodecsAPI.decode(NetworkCache.read(thumbnail, null, "image/*", 1L << 20, true).bytes()).frames().get(0);
    }

    private static int gray(final Frame frame) {
        final ByteBuffer pixels = frame.pixels();
        return pixels.get(pixels.position() + (frame.height() / 2 * frame.width() + frame.width() / 2) * 4) & 0xFF;
    }

    // A HANDLER OF ONE ADDRESS, WHICH ANSWERS WHAT resolution GIVES EACH TIME
    private static Platform platform(final URI claimed, final Supplier<Platform.Resolution> resolution) {
        final Platform platform = new Platform() {
            @Override
            public String name() { return "Thumbnails Test"; }

            @Override
            public Resolution resolve(final URI uri) { return claimed.equals(uri) ? resolution.get() : null; }
        };
        PlatformAPI.register(platform);
        return platform;
    }

    private static Source source(final MediaType type, final URI media, final URI thumbnail) {
        return new Source(type, thumbnail, null, new HttpHeaders(), List.of(new Quality(media, 0, 0)), null, null);
    }

    private static URI claimed() { return URI.create("watertest://thumbnails/" + System.nanoTime()); }

    // NESTED TYPES
    @Nested
    @DisplayName("Addresses")
    class Addresses {
        @Test
        @DisplayName("Only a video or a sound without a platform thumbnail gives one, made of the hash of the MRL and its index")
        void whoGetsOne() throws Exception {
            final URI claimed = claimed();
            final URI own = URI.create("https://example.org/own.png");
            final URI media = URI.create("https://example.org/media");
            final Platform platform = platform(claimed, () -> new Platform.Resolution(null, List.of(source(MediaType.VIDEO, media, own), source(MediaType.VIDEO, media, null),
                    source(MediaType.AUDIO, media, null), source(MediaType.IMAGE, media, null), source(MediaType.UNKNOWN, media, null))));
            try {
                final MRL mrl = loaded(claimed);
                assertEquals(own, mrl.source(0).thumbnail(), "the platform goes first");
                assertEquals(address(claimed, 1), mrl.source(1).thumbnail());
                assertEquals(address(claimed, 2), mrl.source(2).thumbnail());
                assertNull(mrl.source(3).thumbnail(), "an image shows itself");
                assertNull(mrl.source(4).thumbnail(), "a channel of a list is not opened");
            } finally {
                PlatformAPI.unregister(platform);
            }
        }

        @Test
        @DisplayName("A thumbnail is one IMAGE read from its own address, and has no thumbnail")
        void isAnImage() throws Exception {
            final URI thumbnail = local(clip, ".webm").source(0).thumbnail();
            final MRL mrl = loaded(thumbnail);
            assertEquals(1, mrl.sourceCount());
            assertSame(MediaType.IMAGE, mrl.source(0).type());
            assertEquals(List.of(thumbnail), List.copyOf(mrl.source(0).qualities().values()));
            assertNull(mrl.source(0).thumbnail());
        }

        @Test
        @DisplayName("A malformed address, an index out of range and a source that is no media end in ERROR")
        void refused() throws Exception {
            final MRL image = local(Fixtures.readAll(Fixtures.PNG_STATIC), ".png");
            for (final URI address: new URI[] { URI.create("water://virtual/x-0-thumbnail"), address(image.uri(), 0), address(image.uri(), 7) }) {
                final MRL mrl = settled(PlayerAPI.mrl(address));
                assertSame(MRL.Status.ERROR, mrl.status(), address::toString);
                assertInstanceOf(IllegalArgumentException.class, mrl.exception(), address::toString);
            }
        }
    }

    @Nested
    @DisplayName("Pictures")
    class Pictures {
        @Test
        @DisplayName("A video shows the keyframe at 10%, within 640x360, and a player displays it")
        void video() throws Exception {
            final URI thumbnail = local(clip, ".webm").source(0).thumbnail();
            final Frame frame = picture(thumbnail);
            assertEquals("640x360", frame.width() + "x" + frame.height());
            assertTrue(gray(frame) > 200, "the black start shows: " + gray(frame));

            final HeadlessGFXEngine engine = PlayerAPI.headlessEngine();
            final MediaPlayer player = PlayerAPI.player(loaded(thumbnail), () -> engine, () -> null);
            assertNotNull(player);
            try {
                player.start();
                assertTrue(PlayerWait.awaitCondition(() -> player.width() == 640 && player.height() == 360, TIMEOUT_MS), "the player shows no picture: " + player.status());
            } finally {
                player.release();
            }
        }

        @Test
        @DisplayName("A video recorded on its side comes upright")
        void rotated() throws Exception {
            final Path plain = file(".mp4");
            Fixtures.clip(plain, Muldex.MP4, Codec.H264, null, 320, 160, 10, 1);
            final Frame upright = picture(loaded(plain.toUri()).source(0).thumbnail());
            assertEquals("320x160", upright.width() + "x" + upright.height(), "a small one is not enlarged");
            // FFMPEG WRITES 90 AS THE MATRIX OF A CLOCKWISE QUARTER, WHICH TAKES THE PIXEL (x, y) TO (159 - y, x). THE OTHER WAY IT GOES TO (y, 319 - x)
            for (final int degrees: new int[] { 90, -90 }) {
                final Path turned = file(".mp4");
                Fixtures.rotated(plain, turned, degrees);
                final Frame frame = picture(loaded(turned.toUri()).source(0).thumbnail());
                assertEquals("160x320", frame.width() + "x" + frame.height());
                final int moved = degrees == 90 ? red(frame, 159 - 20, 40) : red(frame, 20, 319 - 40);
                assertEquals(red(upright, 40, 20), moved, 24.0, "turned " + degrees);
            }
        }

        @Test
        @DisplayName("A video wider than 16:9 fits by its width")
        void wide() throws Exception {
            final Path file = file(".mp4");
            Fixtures.clip(file, Muldex.MP4, Codec.H264, null, 1_280, 320, 10, 1);
            final Frame frame = picture(loaded(file.toUri()).source(0).thumbnail());
            assertEquals("640x160", frame.width() + "x" + frame.height());
        }

        private int red(final Frame frame, final int x, final int y) { return frame.pixels().get(frame.pixels().position() + (y * frame.width() + x) * 4 + 2) & 0xFF; }

        @Test
        @DisplayName("A song shows its cover, and one without it ends in ERROR with a DEBUG line and nothing worse")
        void songs() throws Exception {
            final Path covered = file(".mp3");
            Fixtures.covered(covered, Fixtures.readAll(Fixtures.RESOURCES.resolve("jpeg/7.jpg")), 2);
            final Frame cover = picture(loaded(covered.toUri()).source(0).thumbnail());
            assertEquals("127x95", cover.width() + "x" + cover.height());

            final Path bare = file(".mp3");
            final byte[] tagged = Files.readAllBytes(covered);
            final int tag = 10 + ((tagged[6] & 0x7F) << 21 | (tagged[7] & 0x7F) << 14 | (tagged[8] & 0x7F) << 7 | tagged[9] & 0x7F);
            Files.write(bare, Arrays.copyOfRange(tagged, tag, tagged.length));
            final URI thumbnail = loaded(bare.toUri()).source(0).thumbnail();
            try (final LogCapture log = new LogCapture(WaterMedia.ID)) {
                assertSame(MRL.Status.ERROR, settled(PlayerAPI.mrl(thumbnail)).status());
                // THE STATUS IS PUBLISHED BEFORE ITS LINE
                final Supplier<List<LogEvent>> said = () -> log.events().stream().filter(event -> event.getMessage().getFormattedMessage().contains(bare.getFileName().toString())
                        && event.getMessage().getFormattedMessage().startsWith("No thumbnail")).toList();
                assertTrue(PlayerWait.awaitCondition(() -> !said.get().isEmpty(), TIMEOUT_MS));
                final List<LogEvent> lines = said.get();
                assertEquals(1, lines.size(), "one line says it");
                assertSame(Level.DEBUG, lines.get(0).getLevel());
                assertNull(lines.get(0).getThrown());
                assertTrue(log.events().stream().noneMatch(event -> event.getMessage().getFormattedMessage().contains(thumbnail.toString()) && event.getLevel().isMoreSpecificThan(Level.WARN)), "nothing is reported");
            }
        }

        @Test
        @DisplayName("A registered format is read by its own demuxer")
        void registered() throws Exception {
            final MRL mrl = local(wrapped(), ".wmthumb");
            assertSame(MediaType.VIDEO, mrl.source(0).type());
            final Frame frame = picture(mrl.source(0).thumbnail());
            assertEquals("64x40", frame.width() + "x" + frame.height());
        }

        @Test
        @DisplayName("One that cannot seek, with a single keyframe whose decoder wants the packet behind it, still gives its picture")
        void withoutSeek() throws Exception {
            CodecsAPI.register("THUMBNAILS_LATE", MediaType.VIDEO, LateDecoder.class, null);
            CodecsAPI.register(new Muldex("THUMBNAILS_FORWARD", "THUMBNAILS_LATE"), MediaType.VIDEO, "WMTHUMB2".getBytes(StandardCharsets.US_ASCII), ForwardOnly.class, null);
            final MRL mrl = local(Arrays.copyOf("WMTHUMB2".getBytes(StandardCharsets.US_ASCII), 64), ".wmthumb");
            final Frame frame = picture(mrl.source(0).thumbnail());
            assertEquals("8x8", frame.width() + "x" + frame.height());
            assertEquals(1, gray(frame), "the picture of the keyframe, not a later one");
        }

        @Test
        @DisplayName("Without FFmpeg a registered format gives its picture, and one whose server never ends costs the time limit")
        void withoutFFmpeg(@TempDir final Path directory) throws Exception { MediaBootstrap.runProbe(ThumbnailsTest.class, directory, "no-ffmpeg", false); }
    }

    // A PICTURE OF 64x40 IN A FORMAT NOBODY KNEW, WHICH IT REGISTERS
    private static byte[] wrapped() throws IOException {
        CodecsAPI.register(new Muldex("THUMBNAILS_TEST", "PNG"), MediaType.VIDEO, "WMTHUMB1".getBytes(StandardCharsets.US_ASCII), WrappedPng.class, null);
        // THE FIXTURES ARE UNDER THE PROJECT, WHICH IS NOT WHERE A CHILD JVM RUNS
        try (final InputStream png = ThumbnailsTest.class.getResourceAsStream("/png/static.png")) {
            final byte[] bytes = png.readAllBytes();
            return ByteBuffer.allocate(8 + bytes.length).put("WMTHUMB1".getBytes(StandardCharsets.US_ASCII)).put(bytes).array();
        }
    }

    // CHILD-JVM PROBE: THE THUMBNAILS OF REGISTERED FORMATS WHERE FFMPEG IS NOT LOADED
    public static void main(final String[] arguments) throws Exception {
        final Path root = Path.of("").toAbsolutePath();
        WaterConfig.setPath(root.resolve("config"));
        WaterMediaConfig.codecs.ffmpeg.disable = true;
        WaterMediaConfig.network.server = WaterMediaConfig.Network.Server.OFF;
        WaterMedia.start("THUMBNAILS", root.resolve("temp"), root, true);
        if (CodecsAPI.ffmpegLoaded()) throw new AssertionError("FFmpeg is still there");
        final byte[] media = wrapped();
        final Frame frame = picture(local(media, ".wmthumb").source(0).thumbnail());
        if (frame.width() != 64 || frame.height() != 40) throw new AssertionError("Another picture: " + frame);

        try (final LocalHttp server = LocalHttp.start("/", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "video/webm");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write(media, 0, 64);
                // THE SIGNATURE COMES AT ONCE, WHICH IS ALL THE MRL NEEDS OF A TYPE THE SERVER NAMED, AND THE REST TRICKLES
                for (int i = 0; i < 1_000; i++) {
                    exchange.getResponseBody().write(0);
                    exchange.getResponseBody().flush();
                    Thread.sleep(500L);
                }
            } catch (final InterruptedException | IOException gone) {
                exchange.close();
            }
        }, Executors.newCachedThreadPool(task -> { final Thread thread = new Thread(task); thread.setDaemon(true); return thread; }))) {
            final MRL thumbnail = PlayerAPI.mrl(loaded(server.uri("/slow.wmthumb")).source(0).thumbnail());
            final long start = System.nanoTime();
            if (!thumbnail.await(Thumbnails.LIMIT_MS + 5_000L)) throw new AssertionError("It never ends");
            if (System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(Thumbnails.LIMIT_MS - 1_000L)) throw new AssertionError("It failed before its limit", thumbnail.exception());
            if (!String.valueOf(thumbnail.exception()).contains("(wm_err:1291)")) throw new AssertionError("Another failure", thumbnail.exception());
        }
        // THE THREAD OF THE LIMIT GOES ON CLEAN
        if (picture(local(media, ".wmthumb").source(0).thumbnail()).width() != 64) throw new AssertionError("The next one fails");
        System.out.println("PROBE_OK " + arguments[0]);
        System.exit(0);
    }

    /** Five pictures of 8x8 as bright as their number from 1, only the first a keyframe, which never go back. */
    public static final class ForwardOnly extends Demuxer {
        private final MediaInfo info = new MediaInfo(new Muldex("THUMBNAILS_FORWARD"), 0L, List.of(MediaInfo.Track.video(0, "THUMBNAILS_LATE", 8, 8, 25f)), null);
        private int next;

        public ForwardOnly(final ByteBuffer source) {}

        @Override
        public MediaInfo info() { return this.info; }
        @Override
        protected Packet read() { return this.next == 5 ? null : new Packet(this.info.video(), ByteBuffer.allocate(1).put(0, (byte) ++this.next), (this.next - 1) * 40L, 40L, this.next == 1); }
        @Override
        protected boolean move(final long timeMs) { return false; }
    }

    /** Gives each picture once the packet behind it came, as a codec that orders them does. */
    public static final class LateDecoder extends Decoder {
        private final ArrayDeque<Integer> held = new ArrayDeque<>();

        public LateDecoder(final MediaInfo.Track track) { super(track); }

        @Override
        public void packet(final Packet packet) {
            if (packet == null) return;
            this.held.add((int) packet.data().get(0));
            packet.close();
        }

        @Override
        public IFrame frame() {
            if (this.held.size() < 2) return null;
            final ByteBuffer pixels = ByteBuffer.allocateDirect(8 * 8 * 4);
            final int gray = this.held.remove();
            while (pixels.hasRemaining()) pixels.putInt(gray * 0x01_01_01_00 | 0xFF);
            return Frame.of(pixels.flip(), 8, 8, PixelFormat.BGRA);
        }

        @Override
        public void flush() { this.held.clear(); }
        @Override
        public void close() { this.held.clear(); }
    }

    /** A PNG behind a signature of its own. */
    public static final class WrappedPng extends Demuxer {
        private final PngDemuxer png;
        private final MediaInfo info;

        public WrappedPng(final ByteBuffer source) throws IOException {
            this.png = new PngDemuxer(source.position(source.position() + 8).slice());
            this.info = new MediaInfo(new Muldex("THUMBNAILS_TEST", "PNG"), 0L, this.png.info().tracks(), null);
        }

        @Override
        public MediaInfo info() { return this.info; }
        @Override
        protected Packet read() throws IOException { return this.png.packet(); }
        @Override
        protected boolean move(final long timeMs) throws IOException { return this.png.seek(timeMs); }
    }

    @Nested
    @DisplayName("Origin")
    class Origins {
        @Test
        @DisplayName("One asked for before its media loads ends in ERROR and comes by itself once it does")
        void orphan() throws Exception {
            final URI media = Files.write(file(".webm"), clip).toUri();
            final MRL thumbnail = settled(PlayerAPI.mrl(address(media, 0)));
            assertSame(MRL.Status.ERROR, thumbnail.status());
            loaded(media);
            assertTrue(PlayerWait.awaitCondition(() -> thumbnail.status() == MRL.Status.LOADED, TIMEOUT_MS), () -> "it stayed " + thumbnail.status());
        }

        @Test
        @DisplayName("One asked for while its media loads waits for it")
        void loading() throws Exception {
            try (final Origin origin = Origin.of(clip, "video/webm")) {
                origin.hold();
                final URI media = origin.uri(".webm");
                PlayerAPI.mrl(media);
                assertTrue(origin.awaitEntered(TIMEOUT_MS));
                final MRL thumbnail = PlayerAPI.mrl(address(media, 0));
                assertFalse(thumbnail.await(300L), "nothing to take it from yet");
                origin.release();
                assertSame(MRL.Status.LOADED, settled(thumbnail).status(), () -> "" + thumbnail.exception());
            }
        }

        @Test
        @DisplayName("An expired media is loaded again first, once, also when it comes back expired")
        void expired() throws Exception {
            final URI claimed = claimed();
            final URI media = Files.write(file(".webm"), clip).toUri();
            final AtomicInteger asked = new AtomicInteger();
            final Platform platform = platform(claimed, () -> new Platform.Resolution(asked.incrementAndGet() == 1 ? Instant.now().plusMillis(200) : Instant.now().plusSeconds(3_600), source(MediaType.VIDEO, media, null)));
            final URI stale = claimed();
            final AtomicInteger again = new AtomicInteger();
            final Platform dead = platform(stale, () -> { again.incrementAndGet(); return new Platform.Resolution(Instant.now().minusSeconds(5), source(MediaType.VIDEO, media, null)); });
            try {
                final MRL origin = settled(PlayerAPI.mrl(claimed));
                assertTrue(PlayerWait.awaitCondition(() -> origin.status() == MRL.Status.EXPIRED, TIMEOUT_MS));
                loaded(address(claimed, 0));
                assertEquals(2, asked.get());

                settled(PlayerAPI.mrl(stale));
                settled(PlayerAPI.mrl(address(stale, 0)));
                assertEquals(2, again.get(), "a media that is always expired is not asked for without end");
            } finally {
                PlatformAPI.unregister(platform);
                PlatformAPI.unregister(dead);
            }
        }

        @Test
        @DisplayName("Thumbnails that take long leave the loader to the other links")
        void ownThreads() throws Exception {
            try (final Origin origin = Origin.of(clip, "video/webm")) {
                final List<URI> thumbnails = new ArrayList<>();
                for (int i = 0; i < 6; i++) thumbnails.add(loaded(origin.uri(".webm")).source(0).thumbnail());
                origin.hold();
                final List<MRL> waiting = new ArrayList<>();
                for (final URI thumbnail: thumbnails) waiting.add(PlayerAPI.mrl(thumbnail));
                assertTrue(origin.awaitEntered(TIMEOUT_MS), "a thumbnail reads its media");
                final MRL other = PlayerAPI.mrl(Files.write(file(".png"), Fixtures.readAll(Fixtures.PNG_STATIC)).toUri());
                assertTrue(other.await(3_000L), "another link waits for the thumbnails");
                assertSame(MRL.Status.FETCHING, waiting.get(0).status());
                origin.release();
                for (final MRL mrl: waiting) assertSame(MRL.Status.LOADED, settled(mrl).status(), () -> "" + mrl.exception());
            }
        }

        @Test
        @DisplayName("A server that never ends its answer costs the time limit and no more")
        void limit() throws Exception {
            try (final LocalHttp server = LocalHttp.start("/", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "video/webm");
                exchange.sendResponseHeaders(200, 0);
                try {
                    // A BYTE NOW AND THEN KEEPS EVERY READ TIMEOUT AWAY
                    for (int i = 0; i < clip.length; i++) {
                        exchange.getResponseBody().write(clip, i, 1);
                        exchange.getResponseBody().flush();
                        Thread.sleep(500L);
                    }
                } catch (final InterruptedException | IOException gone) {
                    exchange.close();
                }
            }, Executors.newCachedThreadPool(task -> { final Thread thread = new Thread(task); thread.setDaemon(true); return thread; }))) {
                final MRL thumbnail = PlayerAPI.mrl(loaded(server.uri("/slow-" + System.nanoTime() + ".webm")).source(0).thumbnail());
                final long start = System.nanoTime();
                assertTrue(thumbnail.await(Thumbnails.LIMIT_MS + 5_000L), "it never ends");
                assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(Thumbnails.LIMIT_MS - 1_000L), () -> "it failed before its limit: " + thumbnail.exception());
                assertSame(MRL.Status.ERROR, thumbnail.status());
                assertTrue(thumbnail.exception().getMessage().contains("(wm_err:1291)"), () -> "" + thumbnail.exception());
            }
        }
    }

    @Nested
    @DisplayName("Site lists")
    class Sites {
        private void forbid(final String site) {
            WaterMediaConfig.player.blacklist.sites = new String[] { site };
            WaterMediaConfig.player.blacklist.enable = true;
        }

        @Test
        @DisplayName("The link of the media is judged, loaded or kept from another run")
        void blacklisted() throws Exception {
            try (final Origin origin = Origin.of(clip, "video/webm")) {
                final URI thumbnail = loaded(origin.uri(".webm")).source(0).thumbnail();
                final URI absent = URI.create("https://forbidden.example/" + System.nanoTime() + ".mp4");
                final byte[] png = Fixtures.readAll(Fixtures.PNG_STATIC);
                Thumbnails.keep(address(absent, 0), new Thumbnails.Image(png, 64, 40, Thumbnails.site(absent), "", System.currentTimeMillis() + 60_000L, true));
                Thumbnails.keep(address(absent, 1), new Thumbnails.Image(png, 64, 40, Thumbnails.site(absent), "", System.currentTimeMillis() + 60_000L, true));
                loaded(address(absent, 0));

                this.forbid("127.0.0.1");
                assertInstanceOf(BlacklistException.class, settled(PlayerAPI.mrl(thumbnail)).exception());
                assertSame(MRL.Status.BLOCKED, PlayerAPI.mrl(thumbnail).status());
                this.forbid("forbidden.example");
                final MRL kept = settled(PlayerAPI.mrl(address(absent, 1)));
                assertSame(MRL.Status.BLOCKED, kept.status());
                assertInstanceOf(BlacklistException.class, kept.exception());
                assertSame(MRL.Status.BLOCKED, PlayerAPI.mrl(address(absent, 1)).status(), "asking again changes nothing while it is forbidden");

                WaterMediaConfig.player.blacklist.enable = false;
                loaded(address(absent, 1));
            }
        }

        @Test
        @DisplayName("A player is refused or allowed by the link of the media, not by the water address")
        void players() throws Exception {
            try (final Origin origin = Origin.of(clip, "video/webm")) {
                final MRL thumbnail = loaded(loaded(origin.uri(".webm")).source(0).thumbnail());
                WaterMediaConfig.player.whitelist.sites = new String[] { "127.0.0.1" };
                WaterMediaConfig.player.whitelist.trustLocal = false;
                WaterMediaConfig.player.whitelist.enable = true;
                assertNull(MediaPlayer.refuse(thumbnail), "the site is allowed");
                this.forbid("127.0.0.1");
                assertInstanceOf(BlacklistException.class, MediaPlayer.refuse(thumbnail));
                assertSame(MRL.Status.BLOCKED, thumbnail.status());
            }
        }
    }

    @Nested
    @DisplayName("Privacy")
    class Privacy {
        @Test
        @DisplayName("Nothing of a link but its server reaches the disk")
        void tokens() throws Exception {
            try (final Origin origin = Origin.of(clip, "video/webm")) {
                final URI plain = origin.uri(".webm");
                final String token = "T0ken" + System.nanoTime();
                final URI media = URI.create("http://127.0.0.1:" + plain.getPort() + "/" + token + "/clip.webm?key=" + token + "#" + token);
                final URI thumbnail = loaded(media).source(0).thumbnail();
                assertEquals(640, picture(thumbnail).width());
                assertNotNull(NetworkCache.made(thumbnail), "it is on disk");
                final Path local = file("-" + token + ".webm");
                Files.write(local, clip);
                final URI own = loaded(local.toUri()).source(0).thumbnail();
                picture(own);
                assertNotNull(NetworkCache.made(own), "it is on disk");
                try (final Stream<Path> files = Files.walk(WaterMedia.tmp().resolve("cache"))) {
                    for (final Path file: files.filter(Files::isRegularFile).toList()) {
                        assertFalse(file.toString().contains(token), file::toString);
                        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains(token), () -> file + " tells the token");
                    }
                }
            }
        }

        @Test
        @DisplayName("A link is kept as its scheme and host")
        void reduced() {
            final String[][] links = {
                    { "https://user:secret@site.com:8443/a/b.mp4?token=secret#secret", "https://site.com/" }, { "jar:https://site.com/secret.jar!/clip.mp4", "https://site.com/" },
                    { "file:///C:/secret/a.mp4", "file:///" }, { "file://server/secret/a.mp4", "file://server/" }, { "file:////server/secret/a.mp4", "file://server/" },
                    { "water://local/secret.mp4", "water://local/" }, { "water://global/secret", "water://global/" }, { "http://[::1]:80/secret", "http://[::1]/" },
                    { "http://user:secret@my_host:80/secret", "http://my_host/" }, { "http://a@secret@site.com/", "http://%3F/" }, { "data:video/mp4;base64,secret", "data:///" } };
            for (final String[] link: links) assertEquals(link[1], Thumbnails.site(URI.create(link[0])).toString(), link[0]);
        }

        @Test
        @DisplayName("The site lists say the same of a link and of what is kept of it")
        void sameVerdict() {
            final String[] links = { "https://user:secret@www.site.com:8443/a?b#c", "jar:https://site.com/a.jar!/b", "jar:jar:https://other.com/a.jar!/b.jar!/c", "file:///C:/a.mp4", "file://server/a.mp4",
                    "file:////site.com/a.mp4", "file:////192.168.0.2/a.mp4", "file://localhost/C:/a.mp4", "file://localhost//server/a", "file://~/a", "file:/C:/a", "file:////./x", "file:////%20/x", "water://local/a", "water://remote/a",
                    "water://global/a", "http://localhost:80/a", "http://192.168.0.2/a", "http://[::1]:80/a", "http://[::ffff:127.0.0.1]/a", "http://2130706433/", "http://127.1/a", "http://my_host/a",
                    "http://my_host.site.com:80/a", "http://a@b@site.com/", "http://site%2Ecom/", "http://site.com./a", "http://s\u00EFte.com/a", "data:image/png;base64,AAAA" };
            final List<Runnable> lists = List.of(() -> this.allow(true), () -> this.allow(false), () -> this.allow(true, "site.com", "server"), () -> this.allow(false, "site.com", "my_host", "127.0.0.0/8"),
                    () -> this.forbid("site.com", "server"), () -> this.forbid("192.168.0.0/16", "::1", "my_host", "localhost"));
            for (final Runnable list: lists) {
                list.run();
                for (final String link: links) assertEquals(verdict(URI.create(link)), verdict(Thumbnails.site(URI.create(link))), link + " under list " + lists.indexOf(list));
            }
        }

        private void allow(final boolean trust, final String... sites) {
            WaterMediaConfig.player.blacklist.enable = false;
            WaterMediaConfig.player.whitelist.enable = true;
            WaterMediaConfig.player.whitelist.trustLocal = trust;
            WaterMediaConfig.player.whitelist.sites = sites;
        }

        private void forbid(final String... sites) {
            WaterMediaConfig.player.whitelist.enable = false;
            WaterMediaConfig.player.blacklist.enable = true;
            WaterMediaConfig.player.blacklist.sites = sites;
        }

        private static String verdict(final URI link) {
            try {
                MediaPlayer.checkSite(link);
                return "plays";
            } catch (final IOException refusal) {
                return refusal.getClass().getSimpleName();
            }
        }
    }

    @Nested
    @DisplayName("Keeping")
    class Keeping {
        @Test
        @DisplayName("One of a local file that is not loaded waits for it, as nothing tells whether the file changed")
        void localWithoutOrigin() throws Exception {
            final URI absent = file(".webm").toUri();
            final URI address = address(absent, 0);
            Thumbnails.keep(address, new Thumbnails.Image(Fixtures.readAll(Fixtures.PNG_STATIC), 64, 40, Thumbnails.site(absent), "1@1", System.currentTimeMillis() + 60_000L, true));
            final MRL thumbnail = settled(PlayerAPI.mrl(address));
            assertSame(MRL.Status.ERROR, thumbnail.status());
            Files.write(Path.of(absent), clip);
            loaded(absent);
            assertTrue(PlayerWait.awaitCondition(() -> thumbnail.status() == MRL.Status.LOADED, TIMEOUT_MS), () -> "it stayed " + thumbnail.status());
            assertEquals(640, picture(address).width(), "the kept one was of another file");
        }

        private void lasts(final URI thumbnail, final long ms) throws IOException {
            assertEquals(System.currentTimeMillis() + ms, Thumbnails.kept(thumbnail).expiresAt(), 60_000.0);
        }

        @Test
        @DisplayName("It lasts as long as its media, else 7 days, or 10 minutes when it is live")
        void expiry() throws Exception {
            final URI plain = local(clip, ".webm").source(0).thumbnail();
            loaded(plain);
            this.lasts(plain, TimeUnit.DAYS.toMillis(7));

            final URI claimed = claimed();
            final URI media = Files.write(file(".webm"), clip).toUri();
            final Platform platform = platform(claimed, () -> new Platform.Resolution(Instant.now().plusSeconds(7_200), source(MediaType.VIDEO, media, null)));
            try {
                loaded(claimed);
                loaded(address(claimed, 0));
                this.lasts(address(claimed, 0), TimeUnit.HOURS.toMillis(2));
            } finally {
                PlatformAPI.unregister(platform);
            }

            final Path folder = Files.createDirectories(file("").resolveSibling("live-" + System.nanoTime()));
            final byte[] segment = Files.readAllBytes(Fixtures.transportSegments(folder, 320, 180, 25, 12, 1, 8).get(0));
            try (final Origin origin = Origin.endless(segment, "video/mp2t")) {
                final URI live = loaded(origin.uri(".ts")).source(0).thumbnail();
                loaded(live);
                this.lasts(live, TimeUnit.MINUTES.toMillis(10));
            }
            // ONE THAT SENT LITTLE MORE THAN ITS SIGNATURE, WHICH A REGISTERED FORMAT IS LOOKED FOR IN
            final byte[] little = Fixtures.webm(16, 16, 60, FPS);
            assertTrue(little.length < 4_096, "a short start of " + little.length + " bytes");
            try (final RegisteredFormats formats = RegisteredFormats.toy(); final Origin origin = Origin.endless(little, "video/webm")) {
                assertEquals(16, picture(loaded(origin.uri(".webm")).source(0).thumbnail()).width());
            }
        }

        @Test
        @DisplayName("Reloading the media drops it, and the next one shows the new media")
        void reloaded() throws Exception {
            final Path file = Files.write(file(".webm"), clip);
            final MRL origin = loaded(file.toUri());
            final MRL thumbnail = loaded(origin.source(0).thumbnail());
            origin.reload();
            assertSame(MRL.Status.LOADED, settled(origin).status());
            assertNull(Thumbnails.kept(thumbnail.uri()));
            assertSame(MRL.Status.EXPIRED, thumbnail.status());
            assertSame(thumbnail, loaded(thumbnail.uri()));
        }

        @Test
        @DisplayName("Another file under the same name gets another thumbnail")
        void replaced() throws Exception {
            final Path file = Files.write(file(".webm"), clip);
            final URI thumbnail = loaded(file.toUri()).source(0).thumbnail();
            assertEquals(640, picture(thumbnail).width());
            Files.write(file, Fixtures.webm(64, 48, 5, FPS));
            assertEquals("64x48", picture(thumbnail).width() + "x" + picture(thumbnail).height());
        }

        @Test
        @DisplayName("One whose file is gone is taken again")
        void gone() throws Exception {
            final URI thumbnail = local(clip, ".webm").source(0).thumbnail();
            final byte[] before = NetworkCache.read(thumbnail, null, null, 1L << 20, true).bytes();
            assertNotNull(NetworkCache.made(thumbnail), "it is on disk");
            NetworkCache.drop(thumbnail);
            assertArrayEquals(before, NetworkCache.read(thumbnail, null, null, 1L << 20, true).bytes());
            assertNotNull(NetworkCache.made(thumbnail), "it is on disk again");
        }

        @Test
        @DisplayName("It never reaches the disk with the cache off or a media its server forbids to store")
        void memoryOnly() throws Exception {
            WaterMediaConfig.player.tx.cache = false;
            final URI off = local(clip, ".webm").source(0).thumbnail();
            assertEquals(640, picture(off).width());
            assertNull(NetworkCache.made(off), "the cache is off");
            WaterMediaConfig.player.tx.cache = true;

            try (final LocalHttp server = LocalHttp.start("/", exchange -> {
                exchange.getResponseHeaders().set("Cache-Control", "private, No-Store");
                LocalHttp.respondRange(exchange, "video/webm", clip);
            })) {
                final URI secret = loaded(server.uri("/secret-" + System.nanoTime() + ".webm")).source(0).thumbnail();
                assertEquals(640, picture(secret).width());
                assertNull(NetworkCache.made(secret), "the server said no-store");
                assertNotNull(Thumbnails.kept(secret), "it stays in memory");
            }
        }
    }
}
