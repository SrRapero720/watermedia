package org.watermedia.api.codecs.ffmpeg;

import com.sun.net.httpserver.HttpHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.IdleOrigin;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies that {@link FFDemuxer} reads a source whole however its server behaves: segments refused, cut, slow, sent
 * without a length or left idle, connections kept across byte ranges, playlists that answer with a web page and files
 * cut on their way. Also verifies the variant an HLS master plays and which pictures never decode on a device.
 */
@DisplayName("FFDemuxer over real servers")
public class FFStreamingTest {
    private static final int FPS = 30;
    private static final int SECONDS = 3;
    private static final int SEGMENTS = 3;
    private static final int WHOLE = SEGMENTS * SECONDS * FPS;
    private static final long TIMEOUT_MS = 15_000L;
    // THREE 23 MB SEGMENTS (384 kHz MONO S16), WHICH OUTGROW THE SOCKET BUFFERS, ON AN ORIGIN THAT CUTS A CONNECTION IDLE FOR A SECOND
    private static final int LONG_RATE_HZ = 384_000;
    private static final int LONG_SECONDS = 30;
    private static final long IDLE_MS = 1_000L;
    private static final long CUT_TIMEOUT_MS = 30_000L;

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    // TRANSPORT STREAM SEGMENTS BY PATH BEHIND AN HLS PLAYLIST AND A DASH MANIFEST
    private static Map<String, byte[]> media(final Path directory) throws IOException {
        final Map<String, byte[]> bodies = new HashMap<>();
        final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + SECONDS + "\n#EXT-X-MEDIA-SEQUENCE:0\n");
        final StringBuilder list = new StringBuilder();
        final List<Path> segments = Fixtures.transportSegments(directory, 64, 40, FPS, SECONDS, SEGMENTS, 8);
        for (int i = 0; i < SEGMENTS; i++) {
            bodies.put("/segment" + i + ".ts", Files.readAllBytes(segments.get(i)));
            playlist.append("#EXTINF:").append(SECONDS).append(".0,\nsegment").append(i).append(".ts\n");
            list.append("<SegmentURL media=\"segment").append(i).append(".ts\"/>");
        }
        bodies.put("/media.m3u8", playlist.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.UTF_8));
        bodies.put("/media.mpd", ("""
                <?xml version="1.0" encoding="UTF-8"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT%dS" minBufferTime="PT1S" profiles="urn:mpeg:dash:profile:mp2t-main:2011">
                <Period><AdaptationSet contentType="video" mimeType="video/mp2t"><Representation id="0" bandwidth="400000" width="64" height="40">
                <SegmentList duration="%d">%s</SegmentList></Representation></AdaptationSet></Period></MPD>
                """).formatted(SEGMENTS * SECONDS, SECONDS, list).getBytes(StandardCharsets.UTF_8));
        return bodies;
    }

    // LONG SEGMENTS OF SOUND WHOSE SAMPLES CARRY Fixtures.level OF THEIR INDEX, AND THEIR PLAYLIST
    private static Map<String, byte[]> sound(final Path directory) throws IOException {
        final Map<String, byte[]> bodies = new HashMap<>();
        final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + LONG_SECONDS + "\n#EXT-X-MEDIA-SEQUENCE:0\n");
        for (int i = 0; i < SEGMENTS; i++) {
            final Path segment = directory.resolve("segment" + i + ".mkv");
            Fixtures.segment(segment, LONG_RATE_HZ, LONG_SECONDS, Fixtures.level(i));
            bodies.put("/segment" + i + ".mkv", Files.readAllBytes(segment));
            playlist.append("#EXTINF:").append(LONG_SECONDS).append(".0,\nsegment").append(i).append(".mkv\n");
        }
        bodies.put("/media.m3u8", playlist.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.UTF_8));
        return bodies;
    }

    private static String type(final String path) {
        return path.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : path.endsWith(".mpd") ? "application/dash+xml" : path.endsWith(".mkv") ? "video/x-matroska" : "video/mp2t";
    }

    // OPENS AN ADDRESS OF AN ORIGIN THAT ANSWERS ON SEVERAL CONNECTIONS AT ONCE, AS THE NEXT SEGMENT IS FETCHED AHEAD ON A SECOND ONE
    private static void play(final String path, final HttpHandler handler, final Check check) throws Exception {
        final ExecutorService workers = Executors.newCachedThreadPool();
        try (final LocalHttp origin = LocalHttp.start("/", handler, workers);
             final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri(path), new HttpHeaders(), null))) {
            check.run(demuxer);
        } finally {
            workers.shutdownNow();
        }
    }

    private static int pictures(final FFDemuxer demuxer) throws IOException {
        int count = 0;
        while (demuxer.frame() != null) count++;
        return count;
    }

    // READS THE SOUND TO ITS END, OF WHICH before SAMPLES WERE READ ALREADY, AND CHECKS EVERY SEGMENT CAME WHOLE
    private static void assertSegmentsWhole(final FFDemuxer demuxer, final int before) throws IOException {
        final int[] samples = new int[SEGMENTS];
        samples[0] = before;
        for (Samples block; (block = demuxer.samples()) != null;) samples[block.pcm().getShort(block.pcm().position()) / Fixtures.level(0) - 1] += block.count();
        final int[] whole = new int[SEGMENTS];
        Arrays.fill(whole, LONG_SECONDS * LONG_RATE_HZ);
        assertArrayEquals(whole, samples, "samples per segment: " + Arrays.toString(samples));
    }

    // STOPS READING UNTIL THE ORIGIN CUT EVERY CONNECTION, THEN READS ON: EVERY DOWNLOAD CUT MID-BODY MUST BE ASKED FOR AGAIN
    private static void playsWholeAfterHold(final IdleOrigin origin, final Path directory) throws Exception {
        sound(directory).forEach((path, body) -> origin.serve(path, type(path), body));
        try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri("/media.m3u8"), new HttpHeaders(), null))) {
            final int first = demuxer.samples().count();
            assertTrue(PlayerWait.awaitCondition(() -> origin.connections() == 0, CUT_TIMEOUT_MS), "the origin must cut every idle connection");
            // ONLY A CUT IN THE MIDDLE OF A BODY NEEDS A RESUME: AN IDLE KEEP-ALIVE CUT PASSES WITH OR WITHOUT THE RECONNECT POLICY
            final Map<String, Integer> stalled = new HashMap<>();
            for (int i = 0; i < SEGMENTS; i++) if (origin.cuts("/segment" + i + ".mkv") > 0) stalled.put("/segment" + i + ".mkv", origin.cuts("/segment" + i + ".mkv"));
            assertFalse(stalled.isEmpty(), "the origin must cut a segment download in the middle of its body");

            assertSegmentsWhole(demuxer, first);
            stalled.forEach((path, cuts) -> assertTrue(origin.requests(path) > cuts, path + " must be asked for again after its cut, requests: " + origin.requests(path)));
            assertEquals(0, origin.strays(), "no request may end its headers twice");
        }
    }

    // NESTED TYPES
    private interface Check { void run(FFDemuxer demuxer) throws Exception; }

    @Nested
    @DisplayName("Idle connections")
    class Idle {
        @Test
        @DisplayName("A segment download the server reset while nobody read resumes where it stopped instead of being skipped")
        void reset(@TempDir final Path directory) throws Exception {
            try (final IdleOrigin origin = IdleOrigin.resetting(IDLE_MS)) { playsWholeAfterHold(origin, directory); }
        }

        @Test
        @DisplayName("A segment download that went silent while nobody read times out into a resume instead of blocking")
        void silent(@TempDir final Path directory) throws Exception {
            try (final IdleOrigin origin = IdleOrigin.silent(IDLE_MS)) { playsWholeAfterHold(origin, directory); }
        }
    }

    @Nested
    @DisplayName("Segments of a slow or broken server")
    class Segments {
        @Test
        @DisplayName("A segment the server refused twice is asked for again instead of being skipped")
        void refused(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = sound(directory);
            // ONLY THE FIRST SEGMENT IS NEVER FETCHED AHEAD, SO EACH 503 IS A FAILED OPEN
            final AtomicInteger asked = new AtomicInteger();
            play("/media.m3u8", exchange -> {
                final String path = exchange.getRequestURI().getPath();
                if (path.equals("/segment0.mkv") && asked.incrementAndGet() <= 2) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                LocalHttp.respondRange(exchange, type(path), bodies.get(path));
            }, demuxer -> {
                assertSegmentsWhole(demuxer, 0);
                assertEquals(3, asked.get(), "the refused segment must be asked for until it opens");
            });
        }

        @Test
        @DisplayName("A segment sent chunked on a kept connection, announcing ranges it ignores, is asked for once and comes whole (watermedia#280)")
        void chunked(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = media(directory);
            final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>();
            // LIKE AMAZON IVS (TWITCH, KICK): EVERY SEGMENT GOES CHUNKED WITHOUT A LENGTH, WITH Accept-Ranges, FROM BYTE 0 WHATEVER Range ASKS
            play("/media.m3u8", exchange -> {
                final String path = exchange.getRequestURI().getPath();
                if (path.equals("/media.m3u8")) {
                    LocalHttp.respond(exchange, type(path), bodies.get(path), 0);
                    return;
                }
                asked.computeIfAbsent(path, name -> new AtomicInteger()).incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "video/mp2t");
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.sendResponseHeaders(200, 0);
                try (final OutputStream out = exchange.getResponseBody()) { out.write(bodies.get(path)); }
            }, demuxer -> {
                assertEquals(WHOLE, pictures(demuxer), "every frame of every segment must decode");
                // THE CLEAN END OF A CHUNKED REPLY TAKEN AS A CUT ASKS FOR THE REST THREE TIMES, 4 s LOST PER SEGMENT
                assertEquals(SEGMENTS, asked.size());
                asked.forEach((path, count) -> assertEquals(1, count.get(), () -> path + " must be asked for once, requests: " + asked));
            });
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A segment cut halfway comes whole when the server ignores ranges, each frame once")
        @CsvSource({ "HLS chunked, false, false, false", "HLS with a length, false, true, false", "HLS chunked announcing ranges, false, false, true", "DASH chunked, true, false, false" })
        void cut(final String kind, final boolean dash, final boolean sized, final boolean announced, @TempDir final Path directory) throws Exception {
            final AtomicInteger asked = new AtomicInteger();
            final Map<String, byte[]> bodies = media(directory);
            play(dash ? "/media.mpd" : "/media.m3u8", exchange -> {
                final String path = exchange.getRequestURI().getPath();
                final byte[] body = bodies.get(path);
                exchange.getResponseHeaders().set("Content-Type", type(path));
                if (announced) exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.sendResponseHeaders(200, sized ? body.length : 0);
                final boolean cut = path.equals("/segment1.ts") && asked.getAndIncrement() == 0;
                exchange.getResponseBody().write(body, 0, cut ? body.length / 2 : body.length);
                exchange.getResponseBody().flush();
                if (cut) throw new IOException("cut");
                exchange.close();
            }, demuxer -> {
                assertEquals(WHOLE, pictures(demuxer), "every frame of every segment, and none twice");
                assertEquals(2, asked.get(), "the cut segment is asked for once more");
            });
        }

        @Test
        @DisplayName("A server that takes long to answer the next segment does not hold the current one back")
        void slow(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = media(directory);
            final CountDownLatch release = new CountDownLatch(1);
            play("/media.m3u8", exchange -> {
                final String path = exchange.getRequestURI().getPath();
                try { if (path.equals("/segment1.ts")) release.await(); }
                catch (final InterruptedException e) { throw new IOException(e); }
                LocalHttp.respond(exchange, type(path), bodies.get(path), 0);
            }, demuxer -> {
                // THE DECODER AND THE PARSER KEEP THE LAST FRAMES UNTIL THE NEXT SEGMENT COMES
                final int early = SECONDS * FPS / 2;
                final AtomicInteger count = new AtomicInteger();
                final Thread reader = new Thread(() -> {
                    try { while (count.get() < early && demuxer.frame() != null) count.incrementAndGet(); }
                    catch (final IOException e) { throw new AssertionError(e); }
                }, "FFStreamingTest-reader");
                reader.start();
                reader.join(TIMEOUT_MS);
                release.countDown();
                assertEquals(early, count.get(), "the first segment must come while the second one is awaited");
                reader.join();
                assertEquals(WHOLE - early, pictures(demuxer), "the rest must come once it answers");
            });
        }
    }

    @Nested
    @DisplayName("Playlists")
    class Playlists {
        @Test
        @DisplayName("Whole segments asked for after a byte range one come to their end instead of stopping where the range ended")
        void wholeAfterAByteRange(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = media(directory);
            // THE LATER SEGMENTS OPEN WITH NULL PACKETS AS LONG AS THE RANGE, SO ONE CUT WHERE IT ENDED HAS NO FRAME LEFT
            final byte[] padding = new byte[bodies.get("/segment0.ts").length];
            Arrays.fill(padding, (byte) 0xFF);
            for (int i = 0; i < padding.length; i += 188) ByteBuffer.wrap(padding, i, 4).putInt(0x471F_FF10);
            final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:4\n#EXT-X-TARGETDURATION:" + SECONDS
                    + "\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-BYTERANGE:" + padding.length + "@0\n#EXTINF:" + SECONDS + ".0,\nsegment0.ts\n");
            for (int i = 1; i < SEGMENTS; i++) {
                bodies.compute("/segment" + i + ".ts", (path, segment) -> ByteBuffer.allocate(padding.length + segment.length).put(padding).put(segment).array());
                playlist.append("#EXTINF:").append(SECONDS).append(".0,\nsegment").append(i).append(".ts\n");
            }
            bodies.put("/media.m3u8", playlist.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.UTF_8));
            this.assertWhole("/media.m3u8", bodies);
        }

        @Test
        @DisplayName("A master whose first playlist answers with a web page plays the next one")
        void webPage(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = media(directory);
            bodies.put("/missing.m3u8", "<!DOCTYPE html>\n<html>\n<body>\nNot found\n</body>\n</html>\n".getBytes(StandardCharsets.UTF_8));
            bodies.put("/master.m3u8", """
                    #EXTM3U
                    #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=64x40
                    missing.m3u8
                    #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=64x40
                    media.m3u8
                    """.getBytes(StandardCharsets.UTF_8));
            this.assertWhole("/master.m3u8", bodies);
        }

        @Test
        @DisplayName("The largest variant of a master without resolutions plays, wherever it is listed")
        void largestVariant(@TempDir final Path directory) throws Exception {
            for (final int[] order: new int[][] { { 90, 180 }, { 180, 90 } }) {
                final StringBuilder master = new StringBuilder("#EXTM3U\n");
                for (final int height: order) {
                    final Path folder = Files.createDirectories(directory.resolve("v" + height));
                    Fixtures.transportSegments(folder, height * 16 / 9, height, 25, 1, 1, 8);
                    Files.writeString(folder.resolve("media.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:1.0,\nsegment0.ts\n#EXT-X-ENDLIST\n");
                    master.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(height * 10_000).append("\nv").append(height).append("/media.m3u8\n");
                }
                final Path file = Files.writeString(directory.resolve("master.m3u8"), master);
                try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file.toUri(), new HttpHeaders(), null))) { assertEquals(180, demuxer.frame().height(), "listed as " + Arrays.toString(order)); }
            }
        }

        // SERVES bodies BY PATH ON CONNECTIONS THAT STAY OPEN
        private void assertWhole(final String path, final Map<String, byte[]> bodies) throws Exception {
            play(path, exchange -> {
                final String asked = exchange.getRequestURI().getPath();
                LocalHttp.respondRange(exchange, type(asked), bodies.get(asked), true);
            }, demuxer -> assertEquals(WHOLE, pictures(demuxer), "every frame of every segment must decode"));
        }
    }

    @Nested
    @DisplayName("Files served without ranges")
    class WithoutRanges {
        private static final int RATE_HZ = 48_000;
        private static final int SECONDS_SENT = 60; // FAR MORE THAN THE OPEN READS, SO THE CUT COMES LATER

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A cut file fails where it was cut, and only a live feed, which has no length, is asked for again")
        @CsvSource({ "file, true", "live feed, false" })
        void cutBody(final String kind, final boolean sized, @TempDir final Path directory) throws Exception {
            final Path wav = directory.resolve("cut.wav");
            Fixtures.wav(wav, RATE_HZ, 1, new byte[RATE_HZ * 2 * SECONDS_SENT * 2]);
            final byte[] body = Files.readAllBytes(wav);
            final AtomicInteger requests = new AtomicInteger();
            play("/cut.wav", exchange -> {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "audio/wav");
                exchange.sendResponseHeaders(200, sized ? body.length : 0);
                exchange.getResponseBody().write(body, 0, body.length / 2);
                exchange.getResponseBody().flush();
                // HALF THE BODY AND A DEAD CONNECTION, WITHOUT THE END OF THE CHUNKS EITHER
                throw new IOException("cut");
            }, demuxer -> {
                final long[] lastMs = new long[1];
                if (!sized) {
                    while (requests.get() < 2) assertTrue(demuxer.samples() != null, "a live feed goes on");
                    return;
                }
                assertThrows(IOException.class, () -> { for (Samples block; (block = demuxer.samples()) != null;) lastMs[0] = block.timeMs(); });
                assertEquals(1, requests.get(), "asking again starts at the first byte, in the middle of the file");
                assertTrue(lastMs[0] < SECONDS_SENT * 1_000L, "nothing comes past the cut, last block at " + lastMs[0] + " ms");
            });
        }
    }

    @Nested
    @DisplayName("JPEG pictures")
    class Jpegs {
        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A cover decodes into its picture in software, never on a device")
        @CsvSource({ "progressive, 1.jpg", "baseline, 7.jpg" })
        void cover(final String coding, final String name, @TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("covered.mp3");
            Fixtures.covered(file, Fixtures.readAll(Fixtures.JPEG_DIR.resolve(name)), SECONDS);
            assertEquals(1, this.software(file, true), "the " + coding + " cover must decode");
        }

        @Test
        @DisplayName("A progressive stream decodes in software, as the JPEG accelerators fail its frames")
        void stream(@TempDir final Path directory) throws Exception {
            final byte[] picture = Fixtures.readAll(Fixtures.JPEG_GRAY);
            final Path file = Files.write(directory.resolve("progressive.mjpeg"), ByteBuffer.allocate(picture.length * 3).put(picture).put(picture).put(picture).array());
            assertEquals(3, this.software(file, false), "every frame must decode");
        }

        // DECODES A TRACK WHERE A PLAYER WOULD, WHICH MUST NOT BE A DEVICE, AND RETURNS ITS PICTURES
        private int software(final Path file, final boolean cover) throws IOException {
            int count = 0;
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                final MediaInfo.Track track = demuxer.info().tracks().stream().filter(found -> found.width() > 0 && found.cover() == cover).findFirst().orElseThrow();
                demuxer.select(track);
                try (final FFDecoder decoder = demuxer.decoder(track, new FFDecoder.Target(true, true, 0, codec -> null))) {
                    for (Packet packet; (packet = demuxer.packet()) != null;) {
                        decoder.packet(packet);
                        for (IFrame frame; (frame = decoder.frame()) != null; count++) assertEquals(track.width(), frame.download().width());
                    }
                    decoder.packet(null);
                    for (IFrame frame; (frame = decoder.frame()) != null; count++) frame.download();
                    assertFalse(decoder.hardware(), "it decodes in software");
                }
            }
            return count;
        }

        @Test
        @DisplayName("A video whose cover comes first gives its video, not the cover")
        void coverFirst(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("covered.mp4");
            Fixtures.clip(file, Muldex.MP4, Codec.H264, null, 320, 240, 25, 1);
            Files.write(file, coverFirst(Files.readAllBytes(file), Fixtures.readAll(Fixtures.JPEG_BASELINE)));
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                assertEquals(Codec.H264, demuxer.info().video().codec());
                assertEquals(1L, demuxer.info().tracks().stream().filter(MediaInfo.Track::cover).count(), "the cover is there too");
                assertEquals(25, pictures(demuxer), "a cover has a single frame, the video many");
            }
        }

        // PUTS THE PICTURE AS THE iTunes COVER AT THE HEAD OF moov, SO FFMPEG CREATES ITS STREAM BEFORE THE TRACKS
        private static byte[] coverFirst(final byte[] mp4, final byte[] jpeg) {
            final byte[] data = box("data", ByteBuffer.allocate(8 + jpeg.length).putInt(13).putInt(0).put(jpeg).array());
            final byte[] hdlr = box("hdlr", ByteBuffer.allocate(25).putInt(0).putInt(0).put("mdirappl".getBytes(StandardCharsets.US_ASCII)).array());
            final byte[] ilst = box("ilst", box("covr", data));
            final byte[] udta = box("udta", box("meta", ByteBuffer.allocate(4 + hdlr.length + ilst.length).putInt(0).put(hdlr).put(ilst).array()));
            final ByteBuffer in = ByteBuffer.wrap(mp4.clone());
            int at = 0;
            while (!"moov".equals(new String(mp4, at + 4, 4, StandardCharsets.US_ASCII))) at += in.getInt(at);
            final int size = in.getInt(at);
            // THE MEDIA FOLLOWS moov, SO EVERY CHUNK OFFSET MOVES WITH THE COVER
            int table = at;
            while (!"stco".equals(new String(mp4, table, 4, StandardCharsets.US_ASCII))) table++;
            for (int i = 0; i < in.getInt(table + 8); i++) in.putInt(table + 12 + i * 4, in.getInt(table + 12 + i * 4) + udta.length);
            return ByteBuffer.allocate(mp4.length + udta.length).put(in.array(), 0, at).putInt(size + udta.length).put(in.array(), at + 4, 4).put(udta)
                    .put(in.array(), at + 8, mp4.length - at - 8).array();
        }

        private static byte[] box(final String type, final byte[] body) {
            return ByteBuffer.allocate(8 + body.length).putInt(8 + body.length).put(type.getBytes(StandardCharsets.US_ASCII)).put(body).array();
        }
    }

    @Nested
    @DisplayName("Hardware failures")
    class Hardware {
        // SOME GPUS (INTEL ARC) TAKE A PRORES STREAM ON FFMPEG'S VULKAN DECODER AND THEN REFUSE THE MEMORY OF EVERY FRAME
        @Test
        @DisplayName("A ProRes stream gives every frame, on the GPU or in software when the GPU refuses them")
        void refusedFrames(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("clip.mov");
            Fixtures.clip(file, Muldex.MOV, Codec.PRORES, null, 320, 180, FPS, SECONDS);
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null));
                 final Decoder decoder = demuxer.decoder(demuxer.info().video(), new FFDecoder.Target(true, true, 0, codec -> null))) {
                int count = 0;
                for (Packet packet; (packet = demuxer.packet()) != null;) {
                    decoder.packet(packet);
                    for (IFrame frame; (frame = decoder.frame()) != null; count++) frame.download();
                }
                decoder.packet(null);
                for (IFrame frame; (frame = decoder.frame()) != null; count++) frame.download();
                assertEquals(SECONDS * FPS, count, "the first ones included");
                assertNull(decoder.frame());
            }
        }
    }
}
