package org.watermedia.api.player;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.player.Pipeline.AudioChoice;
import org.watermedia.api.player.Pipeline.AudioStream;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Track;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.IdleOrigin;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.ToyFormat;

import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies what a {@link Pipeline} plays of its inputs: the audio stream a language, a pick or the default flag chooses,
 * the renditions of an HLS master, separate audio tracks that never hold the video back nor wait for a blocked main
 * input, how languages match, and the end and the weight of what its packet queue holds.
 */
@DisplayName("Inputs of the pipeline")
public class PipelineInputTest {
    private static final long TIMEOUT_MS = 15_000L;
    private static final int RATE_HZ = 8_000;
    private static final int SECONDS = 3;
    private static final int FPS = 30;
    // SAMPLE VALUES OF THE SEPARATE TRACKS, APART FROM EVERY Fixtures.level OF THE MAIN INPUT
    private static final short GERMAN = 7_000;
    private static final short FRENCH = 8_000;

    // UTILITY
    // THREE TAGGED STREAMS, THE SPANISH ONE FLAGGED DEFAULT; THE FRENCH ONE CARRIES THE BIBLIOGRAPHIC CODE
    private static URI dubbed(final Path directory) throws Exception {
        final Path file = directory.resolve("dubbed.mka");
        Fixtures.dubbed(file, RATE_HZ, SECONDS, 1, "eng", "spa", "fre");
        return file.toUri();
    }

    // THE SEPARATE TRACKS OF A SOURCE: GERMAN FIRST (THE PLATFORM'S ORIGINAL), THEN FRENCH; WAV CARRIES NO TAGS OF ITS OWN
    private static List<Track> tracks(final Path directory) throws Exception {
        final Path german = directory.resolve("german.wav");
        final Path french = directory.resolve("french.wav");
        Fixtures.wav(german, RATE_HZ, 1, Fixtures.tone(GERMAN, RATE_HZ * SECONDS));
        Fixtures.wav(french, RATE_HZ, 1, Fixtures.tone(FRENCH, RATE_HZ * SECONDS));
        return List.of(new Track("Deutsch", "de", german.toUri()), new Track("Français", "fr-CA", french.toUri()));
    }

    private static AudioChoice auto(final String language) { return new AudioChoice(List.of(), AudioChoice.AUTO, -1, language); }

    // NESTED TYPES
    // A PIPELINE ON AN ENGINE THAT TAKES THE 16-BIT SOUND AS IT IS, WITHOUT A CACHE NOR A DEVICE
    private static final class Run implements Pipeline.Host, AutoCloseable {
        private final CountDownLatch opened = new CountDownLatch(1);
        private final Pipeline pipeline;
        private volatile Throwable failure;
        private boolean deaf; // THE ENGINE TAKES NO SOUND

        private Run(final URI uri, final boolean video, final AudioChoice audio) { this.pipeline = new Pipeline("FFThread-Inputs", uri, new HttpHeaders(), video, audio, this); }

        private Run open() throws Exception {
            this.pipeline.start();
            assertTrue(this.opened.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the input must open");
            assertNull(this.failure, "the input must open without a failure");
            return this;
        }

        // THE FIRST DECODED SAMPLE, WHICH NAMES THE STREAM IT CAME FROM
        private short sample() {
            assertTrue(PlayerWait.awaitCondition(() -> this.pipeline.audioFrames().peek() != null, TIMEOUT_MS), "the audio must decode");
            final ByteBuffer pcm = this.pipeline.audioFrames().peek().frame().pcm();
            return pcm.getShort(pcm.position());
        }

        // COUNTS THE PICTURES IT TAKES, NEVER ITS SOUND, UNTIL count CAME OUT OR timeoutMs PASSED
        private int pictures(final int count, final long timeoutMs) {
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            int pictures = 0;
            while (pictures < count && PlayerWait.awaitCondition(() -> this.pipeline.videoFrames().peek() != null, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))) {
                this.pipeline.videoFrames().next();
                pictures++;
            }
            return pictures;
        }

        @Override public Path cached(final URI uri) { return null; }
        @Override public FFDecoder.Device vulkan(final int codecId) { return null; }
        @Override public Pipeline.Pcm audio(final SampleType type, final int channels, final int rate) { return this.deaf ? null : new Pipeline.Pcm(SampleType.S16, channels); }
        @Override public FramePool.Kept keep(final IFrame frame, final FramePool pool) { return null; }
        @Override public void opened(final Pipeline pipeline) { this.opened.countDown(); }

        @Override
        public void failed(final Throwable cause) {
            this.failure = cause;
            this.opened.countDown();
        }

        @Override public void close() { this.pipeline.close(); }
    }

    @Nested
    @DisplayName("Audio streams of one input")
    class Embedded {
        @BeforeEach
        void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

        @Test
        @DisplayName("Without a preference the default stream decodes and every one is reported in order")
        void defaultStream(@TempDir final Path directory) throws Exception {
            try (final Run run = new Run(dubbed(directory), false, auto(null)).open()) {
                assertEquals(new AudioStream(AudioChoice.MAIN, 1, "Audio 1", "spa"), run.pipeline.audioStream());
                assertEquals(List.of(new AudioStream(AudioChoice.MAIN, 0, "Audio 0", "eng"), new AudioStream(AudioChoice.MAIN, 1, "Audio 1", "spa"), new AudioStream(AudioChoice.MAIN, 2, "Audio 2", "fre")), run.pipeline.audioStreams());
                assertEquals(Fixtures.level(1), run.sample(), "the default stream decodes, not the first");
            }
        }

        @Test
        @DisplayName("The preferred language outranks the default, a BCP 47 tag meeting the bibliographic code the container carries")
        void preferredLanguage(@TempDir final Path directory) throws Exception {
            try (final Run run = new Run(dubbed(directory), false, auto("fr-CA")).open()) {
                assertEquals(2, run.pipeline.audioStream().stream());
                assertEquals(Fixtures.level(2), run.sample());
            }
        }

        @Test
        @DisplayName("A picked stream decodes while it carries the picked language, and once it moved the language finds it again")
        void pickedStream(@TempDir final Path directory) throws Exception {
            final URI uri = dubbed(directory);
            try (final Run run = new Run(uri, false, new AudioChoice(List.of(), AudioChoice.MAIN, 0, "eng")).open()) {
                assertEquals(0, run.pipeline.audioStream().stream(), "the pick outranks the default");
                assertEquals(Fixtures.level(0), run.sample());
            }
            try (final Run run = new Run(uri, false, new AudioChoice(List.of(), AudioChoice.MAIN, 0, "fre")).open()) {
                assertEquals(2, run.pipeline.audioStream().stream(), "stream 0 is no longer French");
                assertEquals(Fixtures.level(2), run.sample());
            }
        }

        @Test
        @DisplayName("Without a language match nor a default flag the first stream decodes, and an untagged one reports no language")
        void firstStream(@TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("plain.mka");
            Fixtures.dubbed(file, RATE_HZ, SECONDS, -1, null, "eng");
            try (final Run run = new Run(file.toUri(), false, auto("ja")).open()) {
                assertEquals(new AudioStream(AudioChoice.MAIN, 0, "Audio 0", null), run.pipeline.audioStream());
                assertEquals(Fixtures.level(0), run.sample());
            }
        }

        @Test
        @DisplayName("The audio renditions of an HLS master decode by language, named after their NAME and flagged by DEFAULT")
        void renditions(@TempDir final Path directory) throws Exception {
            // A VARIANT WITH ITS OWN AUDIO AND TWO RENDITIONS OF ITS GROUP, EACH A ONE-SEGMENT PLAYLIST FILLED WITH Fixtures.level OF ITS INDEX
            final String[] media = { "main", "english", "spanish" };
            for (int i = 0; i < media.length; i++) {
                Fixtures.segment(directory.resolve(media[i] + ".mkv"), RATE_HZ, SECONDS, Fixtures.level(i));
                Files.writeString(directory.resolve(media[i] + ".m3u8"), "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + SECONDS
                        + "\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:" + SECONDS + ".0,\n" + media[i] + ".mkv\n#EXT-X-ENDLIST\n");
            }
            final Path master = Files.writeString(directory.resolve("master.m3u8"), """
                    #EXTM3U
                    #EXT-X-VERSION:3
                    #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="english.m3u8"
                    #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="es-419",NAME="Español",DEFAULT=NO,AUTOSELECT=YES,URI="spanish.m3u8"
                    #EXT-X-STREAM-INF:BANDWIDTH=256000,AUDIO="aud"
                    main.m3u8
                    """);
            try (final Run run = new Run(master.toUri(), false, auto(null)).open()) {
                final AudioStream playing = run.pipeline.audioStream();
                assertEquals(new AudioStream(AudioChoice.MAIN, playing.stream(), "English", "en"), playing, "DEFAULT=YES plays");
                assertEquals(Fixtures.level(1), run.sample());
                assertEquals(3, run.pipeline.audioStreams().size(), "the variant's audio and both renditions");
            }
            try (final Run run = new Run(master.toUri(), false, auto("es-MX")).open()) {
                final AudioStream playing = run.pipeline.audioStream();
                assertEquals(new AudioStream(AudioChoice.MAIN, playing.stream(), "Español", "es-419"), playing, "es-MX picks es-419");
                assertEquals(Fixtures.level(2), run.sample());
            }
        }
    }

    @Nested
    @DisplayName("Separate audio tracks")
    class Separate {
        // THE TRACK OUTGROWS THE 8 MiB OF ITS PACKET QUEUE IN 11 s OF SOUND
        private static final int FULL_RATE_HZ = 384_000;
        private static final int FULL_SECONDS = 20;
        private static final int PACED_RATE_HZ = 48_000;
        private static final int PACED_SECONDS = 12;
        // THE TARGET SITS BETWEEN TWO CUES OF AN AUDIO-ONLY WEBM, WHICH CARRIES ONE PER CLUSTER
        private static final long SEEK_TARGET_MS = 12_500L;
        private static final long SEEK_SLACK_MS = 60L; // THREE OPUS PACKETS
        private static final int BLOCKED_SEGMENTS = 4;
        private static final int BLOCKED_SECONDS = 2;
        private static final long BLOCKED_TARGET_MS = 2_500L;
        private static final long RUNWAY_MS = 2_500L;

        @BeforeEach
        void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

        // OPENS A VIDEO WITHOUT SOUND OF seconds BESIDE track
        private static Run beside(final Path directory, final int seconds, final Track track) throws Exception {
            final Path video = Files.write(directory.resolve("video.webm"), Fixtures.webm(64, 40, seconds * FPS, FPS));
            final Run run = new Run(video.toUri(), true, new AudioChoice(List.of(track), AudioChoice.AUTO, -1, null)).open();
            assertEquals(new AudioStream(0, 0, track.name(), track.lang()), run.pipeline.audioStream(), "the separate track plays");
            return run;
        }

        @Test
        @DisplayName("The separate track of the preferred language plays over the main input's audio, else the first track")
        void preferredLanguage(@TempDir final Path directory) throws Exception {
            final URI main = dubbed(directory);
            final List<Track> tracks = tracks(directory);
            try (final Run run = new Run(main, false, new AudioChoice(tracks, AudioChoice.AUTO, -1, "fr")).open()) {
                // THE WAV CARRIES NO TAGS, SO ITS STREAM TAKES THE TRACK'S NAME AND LANGUAGE
                assertEquals(new AudioStream(1, 0, "Français", "fr-CA"), run.pipeline.audioStream());
                assertEquals(FRENCH, run.sample());
                assertEquals(4, run.pipeline.audioStreams().size(), "the main input's three streams and the opened track's one");
                assertEquals(run.pipeline.audioStream(), run.pipeline.audioStreams().get(3), "which goes last");
            }
            for (final String language: new String[] { null, "ja" }) {
                try (final Run run = new Run(main, false, new AudioChoice(tracks, AudioChoice.AUTO, -1, language)).open()) {
                    assertEquals(new AudioStream(0, 0, "Deutsch", "de"), run.pipeline.audioStream(), "the platform's original plays for " + language);
                    assertEquals(GERMAN, run.sample());
                }
            }
        }

        @Test
        @DisplayName("A pick of the main input plays its stream without opening any separate track")
        void mainInputPicked(@TempDir final Path directory) throws Exception {
            try (final Run run = new Run(dubbed(directory), false, new AudioChoice(tracks(directory), AudioChoice.MAIN, 0, "eng")).open()) {
                assertEquals(new AudioStream(AudioChoice.MAIN, 0, "Audio 0", "eng"), run.pipeline.audioStream());
                assertEquals(Fixtures.level(0), run.sample());
                assertEquals(3, run.pipeline.audioStreams().size(), "only the main input's streams are known");
            }
        }

        @Test
        @DisplayName("A separate track that fails to open falls back to the main input's own choice")
        void brokenTrack(@TempDir final Path directory) throws Exception {
            final List<Track> tracks = List.of(new Track("Gone", "de", directory.resolve("missing.wav").toUri()));
            try (final Run run = new Run(dubbed(directory), false, new AudioChoice(tracks, AudioChoice.AUTO, -1, null)).open()) {
                assertEquals(new AudioStream(AudioChoice.MAIN, 1, "Audio 1", "spa"), run.pipeline.audioStream());
                assertEquals(Fixtures.level(1), run.sample());
            }
        }

        @Test
        @DisplayName("A separate track whose packet queue filled up never holds the video back")
        void fullQueue(@TempDir final Path directory) throws Exception {
            // NOBODY TAKES THE SOUND, SO ITS QUEUE FILLS AND STAYS FULL WHILE THE VIDEO STILL HAS HALF ITS FRAMES TO READ
            final Path track = directory.resolve("track.wav");
            Fixtures.wav(track, FULL_RATE_HZ, 1, Fixtures.tone(GERMAN, FULL_RATE_HZ * FULL_SECONDS));
            try (final Run run = beside(directory, FULL_SECONDS, new Track("Deutsch", "de", track.toUri()))) {
                assertEquals(FULL_SECONDS * FPS, run.pictures(FULL_SECONDS * FPS, TIMEOUT_MS), "every picture must come beside a full audio queue");
            }
        }

        @Test
        @DisplayName("A separate track downloading at twice its bitrate, as YouTube paces one, never slows the video below its own speed")
        void pacedTrack(@TempDir final Path directory) throws Exception {
            final Path track = directory.resolve("track.wav");
            Fixtures.wav(track, PACED_RATE_HZ, 1, Fixtures.tone(GERMAN, PACED_RATE_HZ * PACED_SECONDS));
            try (final IdleOrigin origin = IdleOrigin.resetting(30_000L)) {
                origin.stream("/track.wav", "audio/wav", Files.readAllBytes(track), PACED_RATE_HZ * 2L * 2L);
                try (final Run run = beside(directory, PACED_SECONDS, new Track("Deutsch", "de", origin.uri("/track.wav")))) {
                    // THE FIRST SIXTH IS MEASURED, WHILE MOST OF THE TRACK IS STILL DOWNLOADING
                    final int measured = PACED_SECONDS / 6;
                    assertEquals(measured * FPS, run.pictures(measured * FPS, measured * 1_000L), measured + " s of video must come before they would have played");
                }
            }
        }

        @Test
        @DisplayName("A seek lands a separate WebM track on its target instead of on the cue before it")
        void seek(@TempDir final Path directory) throws Exception {
            final Path main = directory.resolve("main.mkv");
            final Path track = directory.resolve("track.webm");
            Fixtures.segment(main, RATE_HZ, FULL_SECONDS, Fixtures.level(0));
            Fixtures.clip(track, Muldex.WEBM, null, Codec.OPUS, 0, 0, FPS, FULL_SECONDS);
            try (final Run run = new Run(main.toUri(), false, new AudioChoice(List.of(new Track("Deutsch", "de", track.toUri())), AudioChoice.AUTO, -1, null))) {
                // THE SEEK COMES BEFORE THE START, SO THE CUES ARE ALL THE TRACK'S INDEX KNOWS BY THEN
                assertEquals(1, run.pipeline.seek(SEEK_TARGET_MS, false, false), "the first seek opens the first generation");
                run.open();
                run.sample();
                final FrameQueue.Slot<Samples> first = run.pipeline.audioFrames().peek();
                assertEquals(1, first.generation(), "its frames carry the generation of the seek");
                assertTrue(Math.abs(first.ptsMs() - SEEK_TARGET_MS) <= SEEK_SLACK_MS, "the track must land on " + SEEK_TARGET_MS + " ms, landed on " + first.ptsMs() + " ms");
            }
        }

        @Test
        @DisplayName("A main input that blocks on its origin after a seek never keeps the separate track from being read")
        void blockedMainInput(@TempDir final Path directory) throws Exception {
            final Map<String, byte[]> bodies = new HashMap<>();
            final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + BLOCKED_SECONDS + "\n#EXT-X-MEDIA-SEQUENCE:0\n");
            final List<Path> segments = Fixtures.transportSegments(directory, 64, 40, FPS, BLOCKED_SECONDS, BLOCKED_SEGMENTS, 8);
            for (int i = 0; i < BLOCKED_SEGMENTS; i++) {
                bodies.put("/segment" + i + ".ts", Files.readAllBytes(segments.get(i)));
                playlist.append("#EXTINF:").append(BLOCKED_SECONDS).append(".0,\nsegment").append(i).append(".ts\n");
            }
            bodies.put("/media.m3u8", playlist.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.UTF_8));
            final Path track = directory.resolve("track.wav");
            Fixtures.wav(track, RATE_HZ, 1, Fixtures.tone(GERMAN, RATE_HZ * BLOCKED_SECONDS * BLOCKED_SEGMENTS));

            // ONCE HOLDING, THE ORIGIN ANSWERS NO SEGMENT: THE FIRST READ AFTER THE SEEK OPENS ONE AND STAYS THERE
            final AtomicBoolean holding = new AtomicBoolean();
            final CountDownLatch asked = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final ExecutorService workers = Executors.newCachedThreadPool();
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> {
                final String path = exchange.getRequestURI().getPath();
                if (holding.get() && path.endsWith(".ts")) {
                    asked.countDown();
                    try { release.await(30_000L, TimeUnit.MILLISECONDS); }
                    catch (final InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                LocalHttp.respondRange(exchange, path.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp2t", bodies.get(path));
            }, workers); final Run run = new Run(origin.uri("/media.m3u8"), true, new AudioChoice(List.of(new Track("Deutsch", "de", track.toUri())), AudioChoice.AUTO, -1, null))) {
                try {
                    // HELD UNTIL THE SEEK IS IN, SO NOTHING IS READ FROM THE START
                    run.pipeline.hold(true);
                    run.open();
                    holding.set(true);
                    run.pipeline.seek(BLOCKED_TARGET_MS, false, false);
                    run.pipeline.hold(false);
                    assertTrue(asked.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "the main input must ask for its segment");

                    // THE SOUND IS TAKEN AS A PLAYER WOULD WHILE THE SEGMENT NEVER ARRIVES, WITHIN HALF THE 10 s I/O TIMEOUT
                    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                    long reached = 0L;
                    while (reached < BLOCKED_TARGET_MS + RUNWAY_MS
                            && PlayerWait.awaitCondition(() -> run.pipeline.audioFrames().peek() != null, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))) {
                        reached = run.pipeline.audioFrames().peek().ptsMs();
                        run.pipeline.audioFrames().next();
                    }
                    assertTrue(reached >= BLOCKED_TARGET_MS + RUNWAY_MS, "the track must play " + RUNWAY_MS + " ms past the target, reached " + reached + " ms");
                } finally {
                    release.countDown();
                }
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Nested
    @DisplayName("Language match")
    class Languages {
        @Test
        @DisplayName("The same tag scores 2 across case, BCP 47 and the ISO 639-2 codes containers carry")
        void sameTag() {
            assertEquals(2, Pipeline.match("es-MX", "ES-mx"), "es-MX meets ES-mx");
            assertEquals(2, Pipeline.match("en", "eng"), "en meets eng");
            assertEquals(2, Pipeline.match("spa", "es"), "spa meets es");
            assertEquals(2, Pipeline.match("en_US", "en-US"), "en_US meets en-US");
            assertEquals(2, Pipeline.match("en", "en,fr"), "an HLS pair counts by its first language");
        }

        @Test
        @DisplayName("Every bibliographic code meets its two-letter tag and its terminologic twin")
        void bibliographicCodes() {
            final String[][] pairs = {
                    { "sq", "alb", "sqi" }, { "hy", "arm", "hye" }, { "eu", "baq", "eus" }, { "my", "bur", "mya" }, { "zh", "chi", "zho" },
                    { "cs", "cze", "ces" }, { "nl", "dut", "nld" }, { "fr", "fre", "fra" }, { "ka", "geo", "kat" }, { "de", "ger", "deu" },
                    { "el", "gre", "ell" }, { "is", "ice", "isl" }, { "mk", "mac", "mkd" }, { "mi", "mao", "mri" }, { "ms", "may", "msa" },
                    { "fa", "per", "fas" }, { "ro", "rum", "ron" }, { "sk", "slo", "slk" }, { "bo", "tib", "bod" }, { "cy", "wel", "cym" }
            };
            for (final String[] pair: pairs) {
                assertEquals(2, Pipeline.match(pair[0], pair[1]), pair[0] + " meets " + pair[1]);
                assertEquals(2, Pipeline.match(pair[2], pair[1]), pair[2] + " meets " + pair[1]);
            }
        }

        @Test
        @DisplayName("The same primary language scores 1, a preference for es-MX taking every Spanish")
        void samePrimaryLanguage() {
            for (final String spanish: new String[] { "es-419", "es", "es-US", "spa" }) assertEquals(1, Pipeline.match("es-MX", spanish), "es-MX takes " + spanish);
            assertEquals(1, Pipeline.match("en", "en-US"), "en takes en-US");
            assertEquals(1, Pipeline.match("zh-Hans", "chi"), "zh-Hans takes chi");
        }

        @Test
        @DisplayName("Another language, an undetermined one or a missing side scores 0")
        void noMatch() {
            assertEquals(0, Pipeline.match("es", "en"), "es misses en");
            assertEquals(0, Pipeline.match("fr", "en,fr"), "an HLS pair counts by its first language");
            assertEquals(0, Pipeline.match("es", "und"), "und names no language");
            assertEquals(0, Pipeline.match(null, "en"), "no preference matches nothing");
            assertEquals(0, Pipeline.match("es", null), "an untagged stream matches nothing");
            assertEquals(0, Pipeline.match("", "en"), "an empty preference matches nothing");
        }
    }

    @Nested
    @DisplayName("Packet queue")
    class Packets {
        private final MediaInfo.Track track = MediaInfo.Track.video(0, Codec.H264, 16, 16, 25f);

        private Packet packet(final long timeMs, final int bytes) { return new Packet(this.track, ByteBuffer.allocate(bytes), timeMs, 40L, true); }

        @Test
        @DisplayName("The end of the input comes out behind the packets before it, with its generation, and nothing comes behind it")
        void end() {
            final PacketQueue queue = new PacketQueue();
            for (int i = 0; i < 2; i++) queue.put(this.packet(i * 40L, 8), 1);
            queue.finish(1);
            assertTrue(queue.closed());
            for (int i = 0; i < 2; i++) {
                final PacketQueue.Entry entry = queue.take();
                assertEquals(i * 40L, entry.packet().timeMs());
                assertEquals(1, entry.generation());
                entry.packet().close();
            }
            assertTrue(queue.empty(), "an end mark is no packet");
            final PacketQueue.Entry end = queue.take();
            assertNotNull(end);
            assertNull(end.packet());
            assertEquals(1, end.generation());
        }

        @Test
        @DisplayName("A flood of empty packets still weighs, so it reaches the byte limit of its reader too")
        void emptyPacketsWeigh() {
            final PacketQueue queue = new PacketQueue();
            for (int i = 0; i < 4; i++) queue.put(this.packet(i, 0), 1);
            assertEquals(4L * PacketQueue.ENTRY_BYTES, queue.byteSize());
            queue.flush();
        }
    }

    @Nested
    @DisplayName("Registered formats")
    class Registered {
        @Test
        @DisplayName("A separate track whose sound the engine refuses is closed, and nothing reads it")
        void refusedTrack(@TempDir final Path directory) throws Exception {
            ToyFormat.register();
            final URI video = ToyFormat.write(directory.resolve("video.toy"), MediaType.VIDEO, 100, 40).toUri();
            final URI sound = ToyFormat.write(directory.resolve("sound.toy"), MediaType.AUDIO, 100, 40).toUri();
            try (final Run run = new Run(video, true, new AudioChoice(List.of(new Track("Apart", null, sound)), AudioChoice.AUTO, -1, null))) {
                run.deaf = true;
                run.open();
                assertEquals(5, run.pictures(5, TIMEOUT_MS), "the picture goes on");
                assertTrue(Thread.getAllStackTraces().keySet().stream().noneMatch(thread -> thread.getName().equals("FFThread-Inputs-track")), "a thread reads what nobody hears");
                assertTrue(PlayerWait.awaitCondition(() -> ToyFormat.OPEN.get() <= 3, TIMEOUT_MS), "its demuxer stays open: " + ToyFormat.OPEN.get());
            }
            assertEquals(0, ToyFormat.OPEN.get());
        }

        @Test
        @DisplayName("A format a mod only writes is still read by FFmpeg")
        void writeOnly(@TempDir final Path directory) throws Exception {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            // THE WHOLE HEAD OF THIS VERY FILE, SO NO OTHER ONE IS TAKEN FOR IT
            final Path file = directory.resolve("own.wav");
            Fixtures.wav(file, 11_025, 1, Fixtures.tone((short) 1_234, 11_025 + 77));
            CodecsAPI.register(new Muldex("WMWRITEONLY", Codec.PCM), MediaType.AUDIO, Arrays.copyOf(Files.readAllBytes(file), 44), null, WriteOnly.class);
            try (final Run run = new Run(file.toUri(), false, auto(null)).open()) {
                assertEquals((short) 1_234, run.sample());
            }
        }
    }

    /** A muxer nobody opens. */
    public static final class WriteOnly extends Muxer {
        /** Takes the stream it would write to. */
        public WriteOnly(final OutputStream out, final Encoding encoding) { super(new Muldex("WMWRITEONLY", Codec.PCM), encoding); }
        @Override protected void write(final int index, final Packet packet) {}
        @Override protected void finish() {}
        @Override protected void discard() {}
    }
}
