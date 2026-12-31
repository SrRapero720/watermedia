package org.watermedia.bootstrap.app;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.player.MRL;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.Metadata;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Track;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.MediaProbe;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link MediaDownloader}: the file names it makes out of titles, the rules that keep the picks valid for
 * the container and the source, the presets, the bitrates behind the sliders, the size it expects and a download
 * from the probes to the written file. Cases that read media skip when the FFmpeg binaries are absent.
 */
@DisplayName("Media downloader")
public class MediaDownloaderTest {
    private static final long WAIT_MS = 30_000L;

    // NESTED TYPES
    @Nested
    @DisplayName("Names")
    class Names {

        @Test
        @DisplayName("A title turns into one file name: no separators, no characters a file system refuses, no trailing dot")
        void fileNames() {
            assertEquals("a b c", MediaDownloader.fileName("a/b\\c"), "separators never make a path");
            assertEquals(".. .. etc passwd", MediaDownloader.fileName("../../etc/passwd"), "a climbing path stays one name");
            assertEquals("what is this", MediaDownloader.fileName("what: is* \"this\"?"), "refused characters turn into spaces, never doubled");
            assertEquals("tab line", MediaDownloader.fileName("tab\tline\n"), "control characters turn into spaces");
            assertEquals("ends with dots", MediaDownloader.fileName("ends with dots. . ."), "Windows drops trailing dots and spaces");
            assertEquals("Canción 日本語 🎵", MediaDownloader.fileName("Canción 日本語 🎵"), "letters of any script stay");
        }

        @Test
        @DisplayName("An empty title and a Windows device name get a name of their own")
        void reserved() {
            assertEquals("watermedia-download", MediaDownloader.fileName(""), "an empty title");
            assertEquals("watermedia-download", MediaDownloader.fileName(" ..// "), "a title of nothing but refused characters");
            assertEquals("watermedia-CON", MediaDownloader.fileName("CON"), "a device name");
            assertEquals("watermedia-nul.txt", MediaDownloader.fileName("nul.txt"), "a device name keeps being one with an extension");
            assertEquals("watermedia-COM0", MediaDownloader.fileName("COM0"), "port zero is a device too");
            assertEquals("watermedia-lpt¹", MediaDownloader.fileName("lpt¹"), "so are the superscript ports");
            assertEquals("watermedia-CONOUT$", MediaDownloader.fileName("CONOUT$"), "and the console streams");
            assertEquals("console", MediaDownloader.fileName("console"), "a word that only starts like a device");
            assertEquals("a b", MediaDownloader.fileName("a\uD800b"), "half a character pair has no place in a path");
        }

        @Test
        @DisplayName("A long title is cut without splitting a character in two")
        void limit() {
            final String name = MediaDownloader.fileName("🎵".repeat(200));
            assertTrue(name.length() <= 121, name.length() + " chars");
            assertEquals(name.codePointCount(0, name.length()) * 2, name.length(), "every pair stays whole");
        }

        @Test
        @DisplayName("Bitrates read as kbps under a megabit and as Mbps from it")
        void rates() {
            assertEquals("128 kbps", MediaDownloader.rate(128_000));
            assertEquals("1000 kbps", MediaDownloader.rate(999_600));
            assertEquals("4.20 Mbps", MediaDownloader.rate(4_200_000));
        }
    }

    @Nested
    @DisplayName("Rules")
    class Rules {

        @Test
        @DisplayName("A Vorbis track is only copied into Matroska, and any other codec into the containers that list it")
        void copies() {
            final MediaInfo.Track vorbis = MediaInfo.Track.audio(0, Codec.VORBIS, 48_000, 2), opus = MediaInfo.Track.audio(0, Codec.OPUS, 48_000, 2);
            for (final Muldex container: MediaDownloader.CONTAINERS) {
                assertEquals(container.equals(Muldex.MKV), MediaDownloader.copies(container, vorbis), "Vorbis into " + container);
                assertEquals(container.codecs().contains(Codec.OPUS), MediaDownloader.copies(container, opus), "Opus into " + container);
                assertEquals(container.equals(Muldex.MKV), MediaDownloader.copies(container, MediaInfo.Track.video(0, "MPEG2VIDEO", 16, 16, 25f)), "MPEG-2 into " + container);
            }
        }

        @Test
        @DisplayName("The dialog offers its codecs only where they fit, and three containers hold no picture")
        void containers() {
            for (final Muldex container: MediaDownloader.CONTAINERS)
                assertEquals(!List.of(Muldex.MP3, Muldex.OGG, Muldex.M4A).contains(container), MediaDownloader.pictures(container), container.name());
            final Map<Muldex, List<String>> carried = Map.of(Muldex.MP4, List.of(Codec.H264, Codec.HEVC, Codec.AV1, Codec.VP9, Codec.AAC, Codec.OPUS, Codec.MP3, Codec.FLAC),
                    Muldex.MKV, List.of(Codec.H264, Codec.HEVC, Codec.AV1, Codec.VP9, Codec.AAC, Codec.OPUS, Codec.MP3, Codec.FLAC), Muldex.MOV, List.of(Codec.H264, Codec.HEVC, Codec.AAC),
                    Muldex.MP3, List.of(Codec.MP3), Muldex.OGG, List.of(Codec.OPUS, Codec.FLAC), Muldex.M4A, List.of(Codec.AAC), Muldex.WEBM, List.of(Codec.AV1, Codec.VP9, Codec.OPUS));
            final List<String> offered = Stream.concat(Arrays.stream(MediaDownloader.VIDEO_CODECS), Arrays.stream(MediaDownloader.AUDIO_CODECS)).toList();
            for (final Muldex container: MediaDownloader.CONTAINERS)
                assertEquals(carried.get(container), offered.stream().filter(container.codecs()::contains).toList(), container.name());
        }

        @Test
        @DisplayName("Each level keeps its speed on the encoder of the codec")
        void efforts() {
            for (final String codec: new String[] { Codec.H264, Codec.AV1, Codec.HEVC }) assertEquals(List.of(Encoding.Effort.VERYFAST, Encoding.Effort.MEDIUM, Encoding.Effort.SLOW), levels(codec, true), codec + " on the GPU");
            assertEquals(List.of(Encoding.Effort.VERYFAST, Encoding.Effort.MEDIUM, Encoding.Effort.SLOW), levels(Codec.H264, false), "x264");
            for (final boolean hardware: new boolean[] { false, true }) assertEquals(List.of(Encoding.Effort.SUPERFAST, Encoding.Effort.VERYFAST, Encoding.Effort.SLOW), levels(Codec.VP9, hardware), "VP9");
            assertEquals(List.of(Encoding.Effort.SUPERFAST, Encoding.Effort.VERYFAST, Encoding.Effort.SLOW), levels(Codec.AV1, false), "SVT-AV1");
        }

        @Test
        @DisplayName("HEVC takes the faster names of kvazaar where it is the software encoder")
        void kvazaar() {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            final boolean x265 = !FFTool.isNull(avcodec.avcodec_find_encoder_by_name("libx265"));
            assertEquals(x265 ? List.of(Encoding.Effort.VERYFAST, Encoding.Effort.MEDIUM, Encoding.Effort.SLOW) : List.of(Encoding.Effort.ULTRAFAST, Encoding.Effort.VERYFAST, Encoding.Effort.FAST), levels(Codec.HEVC, false));
        }

        private static List<Encoding.Effort> levels(final String codec, final boolean hardware) {
            return Arrays.stream(MediaDownloader.Effort.values()).map(level -> MediaDownloader.effort(codec, level, hardware)).toList();
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("Dialog")
    class DialogFlow {
        private static final int WIDTH = 160, HEIGHT = 120, FPS = 30, SECONDS = 2;
        private Path muxed;    // H.264 + AAC
        private Path picture;  // VP9, NO SOUND
        private Path sound;    // OPUS, NO PICTURE

        @BeforeAll
        void clips(@TempDir final Path directory) throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            this.muxed = directory.resolve("muxed.mp4");
            this.picture = directory.resolve("picture.webm");
            this.sound = directory.resolve("sound.ogg");
            clip(this.muxed, Muldex.MP4, Codec.H264, Codec.AAC);
            clip(this.picture, Muldex.WEBM, Codec.VP9, null);
            clip(this.sound, Muldex.OGG, null, Codec.OPUS);
        }

        // A MOVING BGRA GRADIENT AND A 440 Hz STEREO TONE, A NULL CODEC LEAVING ITS TRACK OUT
        private static void clip(final Path file, final Muldex muldex, final String video, final String audio) throws IOException {
            try (final Muxer muxer = CodecsAPI.muxer(muldex, file)) {
                if (video != null) muxer.video(WIDTH, HEIGHT, FPS, video);
                if (audio != null) muxer.audio(48_000, 2, audio);
                for (int f = 0; f < SECONDS * FPS; f++) {
                    if (video != null) {
                        final ByteBuffer pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4);
                        for (int y = 0; y < HEIGHT; y++) for (int x = 0; x < WIDTH; x++) pixels.put((byte) (x + f * 4)).put((byte) (y + f * 4)).put((byte) (x + y + f * 8)).put((byte) 0xFF);
                        muxer.frame(Frame.of(pixels.flip(), WIDTH, HEIGHT, PixelFormat.BGRA));
                    }
                    if (audio == null) continue;
                    final ByteBuffer pcm = ByteBuffer.allocateDirect(48_000 / FPS * 4).order(ByteOrder.LITTLE_ENDIAN);
                    for (int s = 0; s < 48_000 / FPS; s++) {
                        final short value = (short) (8_000 * Math.sin(2 * Math.PI * 440 * (f * 48_000L / FPS + s) / 48_000.0));
                        pcm.putShort(value).putShort(value);
                    }
                    muxer.samples(Samples.of(pcm.flip(), SampleType.S16, 48_000, 2));
                }
            }
        }

        // ONE SECOND OF STEREO SILENCE AS A PCM WAV
        private static Path wav(final Path file, final int bits) throws IOException {
            final int frame = 2 * bits / 8, size = 48_000 * frame;
            final ByteBuffer wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN);
            wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + size).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 2)
                    .putInt(48_000).putInt(48_000 * frame).putShort((short) frame).putShort((short) bits).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(size);
            return Files.write(file, wav.array());
        }

        // A DIALOG OPENED ON A SOURCE OF THE GIVEN FILES, WITH ITS PROBES LANDED
        private MediaDownloader opened(final Loop loop, final Path folder, final Path video, final Path track) {
            final MediaDownloader downloader = new MediaDownloader(loop, folder);
            final MRL.Source source = new MRL.Source(MediaType.VIDEO, null, new Metadata("A: title?", null, null, SECONDS * 1_000L, "An author"), new HttpHeaders(),
                    Map.of(MediaQuality.UNKNOWN, video.toUri()), track == null ? List.of() : List.of(new Track(null, null, track.toUri())), List.of());
            downloader.open(source, "A: title?", URI.create("https://www.youtube.com/watch?v=x"), null);
            assertTrue(downloader.visible, "the dialog shows");
            assertTrue(downloader.probing(), "the probes start with the dialog");
            assertFalse(downloader.ready(), "nothing starts before the probes land");
            assertTrue(loop.await(() -> !downloader.probing()), "the probes must land");
            assertNull(downloader.failure(), "the probes must read the files");
            return downloader;
        }

        @Test
        @DisplayName("A dialog opens on the source as it comes: both tracks copied into the first container that carries them")
        void opensOnTheSource(@TempDir final Path folder) {
            final MediaDownloader downloader = this.opened(new Loop(), folder, this.muxed, null);
            assertTrue(downloader.youtube, "a YouTube link");
            assertEquals(MediaDownloader.Preset.SOURCE, downloader.preset, "the source preset");
            assertEquals(Muldex.MP4, downloader.container, "H.264 and AAC fit MP4");
            assertNull(downloader.video, "the video is copied");
            assertNull(downloader.audio, "the audio is copied");
            assertEquals(Codec.H264, downloader.picture().codec(), "the probed video");
            assertEquals(Codec.AAC, downloader.sound().codec(), "the probed audio");
            assertTrue(downloader.ready(), "ready to download");

            // COPIED TRACKS WEIGH WHAT THE SOURCE WEIGHS
            assertEquals(downloader.videoMax(), downloader.videoBitrate(), "a copy keeps the source's video bitrate");
            assertEquals(downloader.audioMax(), downloader.audioBitrate(), "a copy keeps the source's audio bitrate");
            assertEquals((downloader.videoMax() + downloader.audioMax()) * downloader.durationMs() / 8_000L, downloader.estimate(), "bitrates over the length");
        }

        @Test
        @DisplayName("A separate audio track gives the sound, and the source preset falls to the container that carries both codecs")
        void separateTrack(@TempDir final Path folder) {
            final MediaDownloader downloader = this.opened(new Loop(), folder, this.picture, this.sound);
            assertEquals(Codec.VP9, downloader.picture().codec(), "the video of the resolution");
            assertEquals(Codec.OPUS, downloader.sound().codec(), "the audio of the track");
            assertEquals(Muldex.WEBM, downloader.container, "VP9 and Opus go to the container they were born in");
        }

        @Test
        @DisplayName("A container that cannot carry a pick moves it to the copy when it fits, else to its first codec")
        void containerRules(@TempDir final Path folder) {
            final MediaDownloader downloader = this.opened(new Loop(), folder, this.muxed, null);

            downloader.container = Muldex.WEBM;
            downloader.changed();
            assertNull(downloader.preset, "a pick leaves the preset");
            assertFalse(downloader.videoAllowed(null), "WebM cannot take H.264 as it comes");
            assertEquals(Codec.VP9, downloader.video, "the most played codec it carries");
            assertEquals(Codec.OPUS, downloader.audio, "its only audio codec");

            downloader.container = Muldex.MKV;
            downloader.video = null;
            downloader.audio = null;
            downloader.changed();
            assertNull(downloader.video, "Matroska takes any track as it comes");
            assertNull(downloader.audio, "Matroska takes any track as it comes");

            downloader.container = Muldex.MP3;
            downloader.changed();
            assertFalse(downloader.videoOn(), "MP3 carries no video");
            assertEquals(Codec.MP3, downloader.audio, "AAC turns into MP3");
            assertTrue(downloader.ready(), "the sound alone downloads");

            downloader.container = Muldex.MP4;
            downloader.video = Codec.VP9;
            downloader.fps = 60;
            downloader.changed();
            assertEquals(Codec.VP9, downloader.video, "a codec the container carries stays");
            assertEquals(0, downloader.fps, "a limit above the source's 30 fps limits nothing");
            downloader.fps = 24;
            downloader.changed();
            assertEquals(24, downloader.fps, "a limit under it stays");
        }

        @Test
        @DisplayName("The presets pick the widest playback and the sound alone, and stay on until another pick")
        void presets(@TempDir final Path folder) {
            final MediaDownloader downloader = this.opened(new Loop(), folder, this.picture, this.sound);

            downloader.preset(MediaDownloader.Preset.COMPATIBILITY);
            assertEquals(Muldex.MP4, downloader.container, "MP4");
            assertEquals(Codec.H264, downloader.video, "VP9 is encoded into H.264");
            assertEquals(Codec.AAC, downloader.audio, "Opus is encoded into AAC");
            assertEquals(MediaDownloader.Preset.COMPATIBILITY, downloader.preset, "the preset stays on");

            downloader.preset(MediaDownloader.Preset.AUDIO);
            assertEquals(Muldex.OGG, downloader.container, "Ogg is the container of Opus");
            assertNull(downloader.audio, "the sound is copied");
            assertFalse(downloader.videoOn(), "no video");

            final MediaDownloader compatible = this.opened(new Loop(), folder, this.muxed, null);
            compatible.preset(MediaDownloader.Preset.COMPATIBILITY);
            assertNull(compatible.video, "H.264 is already what every device plays");
            assertNull(compatible.audio, "so is AAC");
        }

        @Test
        @DisplayName("The compatibility preset encodes an H.264 above 60 fps, whose copy would keep its rate, and a copied video has no limit")
        void fastVideo(@TempDir final Path folder) throws IOException {
            final Path fast = folder.resolve("fast.mp4");
            try (final Muxer muxer = CodecsAPI.muxer(Muldex.MP4, fast)) {
                muxer.video(WIDTH, HEIGHT, 120f, Codec.H264);
                for (int f = 0; f < 120; f++) {
                    final ByteBuffer pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4);
                    while (pixels.hasRemaining()) pixels.put((byte) (pixels.position() + f * 4));
                    muxer.frame(Frame.of(pixels.flip(), WIDTH, HEIGHT, PixelFormat.BGRA));
                }
            }
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, fast, null);
            downloader.preset(MediaDownloader.Preset.COMPATIBILITY);
            assertEquals(60, downloader.fps);
            assertEquals(Codec.H264, downloader.video, "the limit only takes effect when it encodes");
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error);
            assertEquals(60, MediaProbe.read(downloader.file).track(avutil.AVMEDIA_TYPE_VIDEO).packets(), 1, "pictures in one second");

            downloader.back();
            downloader.video = null;
            downloader.changed();
            assertEquals(0, downloader.fps, "a copy keeps every picture, so the dialog shows no limit");
        }

        @Test
        @DisplayName("A codec nobody here encodes is neither offered nor chosen, but a track in it is still copied")
        void withoutEncoder(@TempDir final Path folder) throws IOException {
            final Path old = Fixtures.transportSegments(folder, WIDTH, HEIGHT, 25, SECONDS, 1, 8).get(0); // MPEG-2
            final MediaDownloader downloader = this.opened(new Loop(), folder, old, null);
            assertEquals(Muldex.MKV, downloader.container, "only Matroska takes it");
            assertNull(downloader.video, "copied");
            assertTrue(downloader.videoAllowed(null));
            assertTrue(downloader.ready());

            downloader.container = new Muldex("MKV", "MPEG2VIDEO", Codec.H264, Codec.VORBIS, Codec.OPUS);
            assertFalse(downloader.videoAllowed("MPEG2VIDEO"), "the format carries it, nothing encodes it");
            assertTrue(downloader.videoAllowed(Codec.H264));
            assertFalse(downloader.audioAllowed(Codec.VORBIS));
            assertTrue(downloader.audioAllowed(Codec.OPUS));

            downloader.container = new Muldex("MP4", "MPEG1VIDEO", Codec.H264);
            downloader.video = "MPEG1VIDEO";
            downloader.changed();
            assertEquals(Codec.H264, downloader.video, "the first one with an encoder");
            downloader.container = new Muldex("MP4", "MPEG1VIDEO", "MP2");
            downloader.changed();
            assertNull(downloader.video);
            assertFalse(downloader.ready(), "it is neither copied nor encoded");
        }

        @Test
        @DisplayName("A source without sound never stays on an audio container, and the same source opened again reads nothing twice")
        void silentSource(@TempDir final Path folder) {
            final Loop loop = new Loop();
            final MediaDownloader downloader = new MediaDownloader(loop, folder);
            final MRL.Source source = new MRL.Source(MediaType.VIDEO, null, null, new HttpHeaders(), Map.of(MediaQuality.UNKNOWN, this.picture.toUri()), List.of(), List.of());
            downloader.open(source, "silent", null, null);
            // PICKED BEFORE THE PROBE LANDS, WHEN NOTHING SAYS YET THAT THE SOURCE HAS NO SOUND
            downloader.preset(MediaDownloader.Preset.AUDIO);
            assertTrue(loop.await(() -> !downloader.probing()), "the probe must land");
            assertNull(downloader.sound(), "no sound");
            assertEquals(MediaDownloader.Preset.SOURCE, downloader.preset, "the audio preset has nothing to keep");
            assertEquals(Muldex.WEBM, downloader.container, "the container of its video");
            assertTrue(downloader.ready(), "the video alone downloads");

            downloader.container = Muldex.MP3;
            downloader.changed();
            assertEquals(Muldex.WEBM, downloader.container, "an audio container has nothing to carry");
            assertTrue(downloader.ready(), "still ready");

            downloader.cancel();
            downloader.open(source, "silent", null, null);
            assertFalse(downloader.probing(), "the probe of the same source is kept");
            assertNotNull(downloader.info(), "and still answers");
        }

        @Test
        @DisplayName("A slider moves an encoded track between its floor and the source's bitrate, never above it")
        void bitrates(@TempDir final Path folder) {
            final MediaDownloader downloader = this.opened(new Loop(), folder, this.muxed, null);
            downloader.video = Codec.HEVC;
            downloader.audio = Codec.OPUS;
            downloader.changed();
            final long videoMax = downloader.videoMax();
            final long audioMax = downloader.audioMax();
            assertEquals(videoMax, downloader.videoBitrate(), "the slider starts at the source's bitrate");
            assertEquals(audioMax, downloader.audioBitrate(), "the slider starts at the source's bitrate");
            final long full = downloader.estimate();

            downloader.videoRate = 0f;
            downloader.audioRate = 0f;
            downloader.changed();
            assertTrue(downloader.videoBitrate() > 0 && downloader.videoBitrate() <= videoMax, "the floor: " + downloader.videoBitrate() + " of " + videoMax);
            assertTrue(downloader.audioBitrate() > 0 && downloader.audioBitrate() <= audioMax, "the floor: " + downloader.audioBitrate() + " of " + audioMax);
            assertTrue(downloader.estimate() <= full, "a lower bitrate never grows the file");

            downloader.videoRate = 0.5f;
            downloader.changed();
            assertTrue(downloader.videoBitrate() <= videoMax, "half way stays under the source");

            // FLAC HAS NO BITRATE TO PICK: ITS SIZE COMES FROM THE PCM IT PACKS
            downloader.container = Muldex.MKV;
            downloader.audio = Codec.FLAC;
            downloader.changed();
            assertEquals(Math.round(48_000 * 2 * 16 * 0.6), downloader.audioBitrate(), "FLAC's usual share of 16-bit stereo at 48 kHz");
        }

        @Test
        @DisplayName("A download writes the file under a name made from the title, and a second one never writes over it")
        void downloads(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.picture, this.sound);
            downloader.container = Muldex.MKV;
            downloader.changed();
            downloader.start();
            assertTrue(downloader.working, "the download runs");
            assertFalse(downloader.ready(), "a running download starts no other");
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error, "the download must not fail");
            assertTrue(downloader.done, "done");
            assertEquals(1f, downloader.progress, "the whole media");
            assertEquals(folder.resolve("A title.mkv"), downloader.file, "the title without what a file name refuses");

            final MediaProbe written = MediaProbe.read(downloader.file);
            assertEquals(avcodec.AV_CODEC_ID_VP9, written.track(avutil.AVMEDIA_TYPE_VIDEO).codec(), "the copied video");
            assertEquals(avcodec.AV_CODEC_ID_OPUS, written.track(avutil.AVMEDIA_TYPE_AUDIO).codec(), "the copied audio of the track");
            assertEquals("A: title?", written.title(), "the title travels as a tag");

            // THE SAME PICKS AGAIN: A SECOND FILE, THE FIRST UNTOUCHED
            downloader.back();
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertEquals(folder.resolve("A title (1).mkv"), downloader.file, "a name no earlier download took");
            assertTrue(Files.exists(folder.resolve("A title.mkv")), "the first file stays");
        }

        @Test
        @DisplayName("A source without a title names its file after the last part of its link, and writes no title tag")
        void namedAfterTheLink(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = new MediaDownloader(loop, folder);
            final MRL.Source source = new MRL.Source(MediaType.VIDEO, null, null, new HttpHeaders(), Map.of(MediaQuality.UNKNOWN, this.muxed.toUri()), List.of(), List.of());
            downloader.open(source, " ", URI.create("https://example.org/videos/My%20clip.v2.mp4?x=1"), null);
            assertTrue(loop.await(() -> !downloader.probing()), "the probe must land");
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertEquals(folder.resolve("My clip.v2.mp4"), downloader.file, "the link's file name, less its extension, plus the container's");
            assertNull(MediaProbe.read(downloader.file).title(), "no title of the source, no tag");
        }

        @Test
        @DisplayName("The picks of the last download started come back on the next dialog, fitted to its source")
        void remembersTheLastPicks(@TempDir final Path folder) {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.picture, this.sound);
            downloader.container = Muldex.WEBM;
            downloader.videoRate = 0.5f;
            downloader.audioRate = 0.25f;
            downloader.changed();
            downloader.effort = MediaDownloader.Effort.FAST;
            downloader.hardware = true;
            assertNull(downloader.video, "WebM takes VP9 as it comes");
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertTrue(downloader.done, "done");
            downloader.back();
            downloader.cancel();
            assertFalse(downloader.visible, "the dialog hides");

            // THE NEXT SOURCE IS H.264 AND AAC: THE CONTAINER AND THE OPTIONS COME BACK, AND THE COPIES WEBM REFUSES TURN INTO ITS CODECS
            final MRL.Source next = new MRL.Source(MediaType.VIDEO, null, null, new HttpHeaders(), Map.of(MediaQuality.UNKNOWN, this.muxed.toUri()), List.of(), List.of());
            downloader.open(next, "next", null, null);
            assertTrue(loop.await(() -> !downloader.probing()), "the probe must land");
            assertNull(downloader.preset, "no preset was on, so none comes back");
            assertEquals(Muldex.WEBM, downloader.container, "the container");
            assertEquals(MediaDownloader.Effort.FAST, downloader.effort, "the effort");
            assertTrue(downloader.hardware, "the encoder");
            assertEquals(0.5f, downloader.videoRate, "the video slider");
            assertEquals(0.25f, downloader.audioRate, "the audio slider");
            assertEquals(Codec.VP9, downloader.video, "H.264 cannot be copied into WebM");
            assertEquals(Codec.OPUS, downloader.audio, "AAC cannot be copied into WebM");

            // A DIALOG THAT NEVER STARTED A DOWNLOAD KEEPS OPENING ON THE SOURCE AS IT COMES
            final MediaDownloader fresh = this.opened(new Loop(), folder, this.muxed, null);
            fresh.container = Muldex.MKV;
            fresh.changed();
            fresh.cancel();
            fresh.open(next, "next", null, null);
            assertEquals(MediaDownloader.Preset.SOURCE, fresh.preset, "picks that started nothing are not kept");
        }

        @Test
        @DisplayName("Only 16-bit PCM is copied into MOV, any goes into Matroska, and the source keeps FFmpeg's own name")
        void pcm(@TempDir final Path folder) throws IOException {
            final MediaDownloader exact = this.opened(new Loop(), folder, wav(folder.resolve("s16.wav"), 16), null);
            assertEquals("pcm_s16le", MediaDownloader.codecName(exact.sound()), "the name shown as the source's");
            assertEquals(Muldex.M4A, exact.container, "the audio container without one for PCM");
            assertEquals(Codec.AAC, exact.audio, "which only takes AAC");
            exact.container = Muldex.MOV;
            exact.audio = null;
            exact.changed();
            assertNull(exact.audio, "MOV takes 16-bit PCM as it comes");

            final MediaDownloader deep = this.opened(new Loop(), folder, wav(folder.resolve("s24.wav"), 24), null);
            assertEquals("pcm_s24le", MediaDownloader.codecName(deep.sound()), "the name shown as the source's");
            deep.container = Muldex.MOV;
            deep.audio = null;
            deep.changed();
            assertFalse(deep.audioAllowed(null), "24-bit PCM is no codec of MOV here");
            assertEquals(Codec.AAC, deep.audio, "so it is encoded");
            deep.container = Muldex.MKV;
            deep.audio = null;
            deep.changed();
            assertNull(deep.audio, "Matroska takes any track as it comes");
        }

        @Test
        @DisplayName("An encoded download gets the picked codecs, the frame rate limit and the tags, from the software encoder when no GPU one opens")
        void encodes(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.muxed, null);
            downloader.container = Muldex.MKV;
            downloader.video = Codec.VP9;
            downloader.audio = Codec.FLAC;
            downloader.fps = 24;
            downloader.videoRate = 0.5f;
            downloader.effort = MediaDownloader.Effort.FAST;
            downloader.hardware = true;
            downloader.changed();
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error, "the download must not fail");
            assertNotNull(downloader.encoder, "the dialog names the encoder");
            assertTrue(downloader.encoder.contains("vp9"), downloader.encoder);
            assertEquals(1f, downloader.progress, "the whole media");

            final MediaProbe written = MediaProbe.read(downloader.file);
            assertEquals(avcodec.AV_CODEC_ID_VP9, written.track(avutil.AVMEDIA_TYPE_VIDEO).codec(), "the picked video codec");
            assertEquals(avcodec.AV_CODEC_ID_FLAC, written.track(avutil.AVMEDIA_TYPE_AUDIO).codec(), "the picked audio codec");
            assertEquals(24 * SECONDS, written.track(avutil.AVMEDIA_TYPE_VIDEO).packets(), 1, "24 frames a second out of 30");
            final MediaInfo info = CodecsAPI.probe(downloader.file);
            assertEquals("A: title?", info.metadata().title(), "the title");
            assertEquals(List.of("An author"), info.metadata().authors(), "the author");
        }

        @Test
        @DisplayName("Picking the source's own codec encodes it again at the lower bitrate instead of copying it")
        void sameCodec(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.muxed, null);
            downloader.video = Codec.H264;
            downloader.videoRate = 0f;
            downloader.changed();
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error, "the download must not fail");
            assertNotNull(downloader.encoder, "the video went through an encoder");
        }

        @Test
        @DisplayName("An audio container gets the sound of the separate track alone")
        void soundAlone(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.picture, this.sound);
            downloader.preset(MediaDownloader.Preset.AUDIO);
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error, "the download must not fail");
            assertEquals(folder.resolve("A title.ogg"), downloader.file, "the extension of the container");
            final MediaProbe written = MediaProbe.read(downloader.file);
            assertEquals(1, written.tracks().size(), "the sound alone");
            assertEquals(avcodec.AV_CODEC_ID_OPUS, written.tracks().get(0).codec(), "copied");
        }

        @Test
        @DisplayName("A source without a picture is not opened again for the sound of its separate track")
        void soundOfTheTrack(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final Path main = wav(folder.resolve("main.wav"), 16);
            final MediaDownloader downloader = this.opened(loop, folder, main, this.sound);
            downloader.container = Muldex.MKV;
            downloader.audio = null;
            downloader.changed();
            Files.delete(main);
            downloader.start();
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertNull(downloader.error, "only the track is read");
            assertEquals(avcodec.AV_CODEC_ID_OPUS, MediaProbe.read(downloader.file).tracks().get(0).codec(), "its sound");
        }

        @Test
        @DisplayName("A cancel stops a running download and leaves no file, and one without a download hides the dialog")
        void cancels(@TempDir final Path folder) throws IOException {
            final Loop loop = new Loop();
            final MediaDownloader downloader = this.opened(loop, folder, this.muxed, null);
            downloader.container = Muldex.WEBM;
            downloader.changed();
            downloader.start();
            downloader.cancel();
            assertTrue(downloader.visible, "a cancelled download keeps the dialog on its options");
            assertTrue(loop.await(() -> !downloader.working), "the download must end");
            assertFalse(downloader.done, "nothing was written");
            assertNull(downloader.error, "a cancel is no failure");
            try (final var files = Files.list(folder)) {
                assertEquals(0L, files.count(), "no file and no temporary one");
            }

            downloader.cancel();
            assertFalse(downloader.visible, "without a download the cancel hides the dialog");
        }

        @Test
        @DisplayName("A source that cannot be read says why and never becomes ready")
        void failedProbe(@TempDir final Path folder) {
            final Loop loop = new Loop();
            final MediaDownloader downloader = new MediaDownloader(loop, folder);
            final MRL.Source source = new MRL.Source(MediaType.VIDEO, null, null, new HttpHeaders(),
                    Map.of(MediaQuality.HIGH, folder.resolve("missing.mp4").toUri()), List.of(), List.of());
            downloader.open(source, null, null, MediaQuality.HIGHEST);
            assertEquals(MediaQuality.HIGH, downloader.quality, "the closest resolution the source has");
            assertFalse(downloader.youtube, "no link, no YouTube");
            assertTrue(loop.await(() -> !downloader.probing()), "the probe must end");
            assertNotNull(downloader.failure(), "the probe says why it failed");
            assertFalse(downloader.ready(), "nothing to download");
            downloader.start();
            assertFalse(downloader.working, "a start before ready does nothing");
        }
    }

    // THE RENDER THREAD OF A TEST: WORKERS QUEUE THEIR RESULTS AND THE TEST THREAD RUNS THEM WHILE IT WAITS
    private static final class Loop implements Executor {
        private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();

        @Override
        public void execute(final Runnable task) {
            this.tasks.add(task);
        }

        boolean await(final BooleanSupplier done) {
            return PlayerWait.awaitCondition(() -> {
                for (Runnable task = this.tasks.poll(); task != null; task = this.tasks.poll()) task.run();
                return done.getAsBoolean();
            }, WAIT_MS);
        }
    }
}
