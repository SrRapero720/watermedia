package org.watermedia.api.codecs.ffmpeg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.MediaProbe;
import org.watermedia.test.support.Recorded;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link FFMuxer}: every format with its codecs, size, frames and length read back, the recorded packets of every encoder, a file that only appears finished, stream targets, tags and side data, encoders on their own threads, tracks copied packet
 * by packet across formats, and packets made by hand whose pictures come out of order.
 */
@DisplayName("FFMuxer")
public class FFMuxerTest {
    private static final int WIDTH = 128, HEIGHT = 96, FPS = 30, RATE_HZ = 48_000, SECONDS = 1;
    private static final AtomicBoolean CONFIGLESS = new AtomicBoolean(); // THE REGISTRY LIVES AS LONG AS THE JVM

    @TempDir Path directory;

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    private static ByteBuffer gradient(final int width, final int height, final int bytes, final int f) {
        final ByteBuffer frame = ByteBuffer.allocateDirect(width * height * bytes);
        for (int i = 0; frame.hasRemaining(); i++) frame.put((byte) (i * 7 + f * 11));
        return frame.flip();
    }

    private static Samples tone(final int rate, final int channels, final SampleType type, final long start, final int count) {
        final ByteBuffer pcm = ByteBuffer.allocate(count * channels * type.bytes()).order(ByteOrder.LITTLE_ENDIAN);
        for (int s = 0; s < count; s++) {
            final double value = 0.25 * Math.sin(2 * Math.PI * 440 * (start + s) / rate);
            for (int c = 0; c < channels; c++) if (type == SampleType.FLT) pcm.putFloat((float) value); else pcm.putShort((short) (value * Short.MAX_VALUE));
        }
        return Samples.of(pcm.flip(), type, rate, channels);
    }

    // FEEDS SECONDS OF A MOVING GRADIENT AND A 440 HZ TONE, INTERLEAVING THE SOUND AFTER EVERY FRAME LIKE A CAPTURE WOULD
    private static void record(final Muxer muxer, final int width, final int height, final int rate) throws IOException {
        long sent = 0L;
        for (int f = 0; f < SECONDS * FPS; f++) {
            if (width > 0) muxer.frame(Frame.of(gradient(width, height, 4, f), width, height, PixelFormat.BGRA));
            if (rate <= 0) continue;
            final long until = (long) rate * (f + 1) / FPS;
            muxer.samples(tone(rate, 2, SampleType.S16, sent, (int) (until - sent)));
            sent = until;
        }
    }

    private static List<byte[]> payloads(final Path file, final MediaType kind) throws IOException {
        final List<byte[]> payloads = new ArrayList<>();
        try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
            demuxer.select(kind == MediaType.AUDIO ? demuxer.info().audio() : demuxer.info().video());
            for (Packet packet; (packet = demuxer.packet()) != null; packet.close()) {
                final byte[] bytes = new byte[packet.data().remaining()];
                packet.data().get(bytes);
                payloads.add(bytes);
            }
        }
        return payloads;
    }

    // COPIES EVERY MAIN TRACK OF A FILE INTO A FORMAT
    private static void copy(final Path from, final FFMuxer muxer) throws IOException {
        try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(from, null)); muxer) {
            for (final MediaInfo.Track track: demuxer.info().tracks()) muxer.track(track);
            demuxer.select(demuxer.info().tracks().toArray(MediaInfo.Track[]::new));
            for (Packet packet; (packet = demuxer.packet()) != null;) muxer.packet(packet);
        }
    }

    private void assertOnly(final String... names) throws IOException {
        try (final Stream<Path> files = Files.list(this.directory)) { assertEquals(Stream.of(names).sorted().toList(), files.map(path -> path.getFileName().toString()).sorted().toList()); }
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Encoded")
    class Encoded {
        @ParameterizedTest(name = "{displayName}: {0} {1} {2}")
        @DisplayName("Every format writes its tracks with the codecs, the size and the length asked for")
        @CsvSource({ "WEBM, VP9, OPUS", "WEBM, VP8, OPUS", "WEBM, AV1, ", "MP4, H264, AAC", "MP4, HEVC, MP3", "MP4, AV1, OPUS", "MP4, VP9, FLAC", "MKV, VP9, FLAC", "MKV, H264, PCM",
                "MKV, VP8, MP3", "MOV, PRORES, PCM", "MOV, H264, AAC", "OGG, , OPUS", "OGG, , FLAC", "MP3, , MP3", "M4A, , AAC" })
        void formats(final String name, final String video, final String audio) throws IOException {
            final Muldex muldex = new Muldex(name, Stream.of(video, audio).filter(codec -> codec != null).toArray(String[]::new));
            for (final String codec: muldex.codecs()) assumeTrue(FFCodecs.encodes(codec), "No " + codec + " encoder");
            final Path file = directory.resolve("clip.bin");
            try (final FFMuxer muxer = new FFMuxer(muldex, file, null)) {
                if (video != null) muxer.video(WIDTH, HEIGHT, FPS);
                if (audio != null) muxer.audio(RATE_HZ, 2);
                record(muxer, video == null ? 0 : WIDTH, HEIGHT, audio == null ? 0 : RATE_HZ);
            }
            assertOnly("clip.bin");
            final MediaProbe probe = MediaProbe.read(file);
            assertEquals((video != null ? 1 : 0) + (audio != null ? 1 : 0), probe.tracks().size(), "one stream per track");
            assertTrue(Math.abs(probe.durationUs() - SECONDS * 1_000_000L) <= 150_000L, "length " + probe.durationUs() + " us");
            if (video != null) {
                final MediaProbe.Track picture = probe.track(avutil.AVMEDIA_TYPE_VIDEO);
                assertEquals(FFCodecs.id(video), picture.codec());
                assertEquals(WIDTH + "x" + HEIGHT, picture.width() + "x" + picture.height());
                assertEquals(SECONDS * FPS, picture.packets(), "frames read back");
                assertTrue(Math.abs(picture.endUs() - SECONDS * 1_000_000L) <= 1_000L, "the video ends at " + picture.endUs() + " us");
            }
            if (audio != null) {
                final MediaProbe.Track sound = probe.track(avutil.AVMEDIA_TYPE_AUDIO);
                assertEquals(FFCodecs.id(audio), sound.codec());
                assertEquals(2, sound.channels());
                assertEquals(RATE_HZ, sound.sampleRate());
                // ONLY THE PADDING OF A LAST FULL FRAME MAY RUN PAST THE END. A BARE MP3 HAS NO TIME BEFORE ZERO, SO ITS PRIMING COUNTS TOO
                final long past = sound.frameUs() * (name.equals("MP3") ? 2 : 1);
                assertTrue(sound.endUs() >= SECONDS * 1_000_000L - 1_000L && sound.endUs() <= SECONDS * 1_000_000L + past, "the sound ends at " + sound.endUs() + " us");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0} in {1}")
        @DisplayName("The defaults of every encoder give the recorded packets, keyframes and size")
        @ValueSource(strings = { Codec.VP9, Codec.H264, Codec.HEVC, Codec.AV1 })
        void sameAsRecorded(final String codec) throws IOException {
            assumeTrue(FFCodecs.encodes(codec), "No " + codec + " encoder");
            final Path file = directory.resolve("new.bin");
            try (final FFMuxer muxer = new FFMuxer(codec.equals(Codec.VP9) ? Muldex.WEBM : Muldex.MP4, file, null)) {
                muxer.video(WIDTH, HEIGHT, FPS, codec);
                for (int f = 0; f < FPS; f++) muxer.frame(Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA));
            }
            final List<Integer> keys = new ArrayList<>();
            int count = 0, bytes = 0;
            String options = null; // SOME ENCODERS WRITE THEIR SETTINGS IN THE FIRST PACKET
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                for (Packet packet; (packet = demuxer.packet()) != null; packet.close(), count++) {
                    final String data = StandardCharsets.ISO_8859_1.decode(packet.data()).toString();
                    if (packet.key()) keys.add(count);
                    bytes += data.length();
                    if (count == 0 && data.contains("options: ")) options = data.substring(data.indexOf("options: "), data.indexOf('\0', data.indexOf("options: ")));
                }
            }
            final List<String> recorded = new Recorded("ffmpeg.txt").of("encoded " + codec);
            assertEquals(recorded.get(0), count + " packets, keys " + keys);
            // AN ENCODER SPLITS ITS WORK BY THE CORES IT FINDS, SO THE BYTES THEMSELVES ARE NOT THE SAME EVERYWHERE
            final int size = Integer.parseInt(recorded.get(1).split(" ")[0]);
            assertEquals(size, bytes, size / 20.0, "bytes");
            if (recorded.size() > 2) assertEquals(recorded.get(2), options);
        }

        @Test
        @DisplayName("An odd size grows and warns, any layout goes in, and Opus resamples 44.1 kHz mono")
        void conversions() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9) && FFCodecs.encodes(Codec.OPUS));
            final Path file = directory.resolve("odd.webm");
            try (final FFMuxer muxer = new FFMuxer(Muldex.WEBM, file, null)) {
                muxer.video(97, 63, FPS, Codec.VP9);
                assertEquals(WaterMedia.WARN_MUXER_ODD_SIZE, muxer.warnings().get(0).code());
                muxer.audio(44_100, 1, Codec.OPUS);
                for (int f = 0; f < FPS; f++) {
                    muxer.frame(Frame.of(gradient(97, 63, 3, f), 97, 63, PixelFormat.RGB));
                    muxer.samples(tone(44_100, 1, SampleType.FLT, f * 1_470L, 1_470));
                }
            }
            final MediaProbe probe = MediaProbe.read(file);
            assertEquals("98x64", probe.track(avutil.AVMEDIA_TYPE_VIDEO).width() + "x" + probe.track(avutil.AVMEDIA_TYPE_VIDEO).height());
            assertEquals(48_000, probe.track(avutil.AVMEDIA_TYPE_AUDIO).sampleRate());
            assertEquals(1, probe.track(avutil.AVMEDIA_TYPE_AUDIO).channels());
        }

        @Test
        @DisplayName("A lower quality writes a smaller file")
        void quality() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9));
            final long[] sizes = new long[2];
            for (int i = 0; i < 2; i++) {
                final Path file = directory.resolve("quality.webm");
                try (final FFMuxer muxer = new FFMuxer(Muldex.WEBM, file, Encoding.DEFAULT.quality(i == 0 ? 10 : 90))) {
                    muxer.video(WIDTH, HEIGHT, FPS, Codec.VP9);
                    record(muxer, WIDTH, HEIGHT, 0);
                }
                sizes[i] = Files.size(file);
            }
            assertTrue(sizes[0] < sizes[1], "quality 10 wrote " + sizes[0] + " bytes, quality 90 wrote " + sizes[1]);
        }

        @Test
        @DisplayName("Encoders on their own threads give the file of one thread")
        void threads() throws Exception {
            assumeTrue(FFCodecs.encodes(Codec.VP9) && FFCodecs.encodes(Codec.OPUS));
            final Path file = directory.resolve("threads.webm");
            final FFMuxer muxer = new FFMuxer(Muldex.WEBM, file, null);
            final Encoder video = muxer.encoder(muxer.video(WIDTH, HEIGHT, FPS, Codec.VP9));
            final Encoder audio = muxer.encoder(muxer.audio(RATE_HZ, 2, Codec.OPUS));
            final Throwable[] failures = new Throwable[2];
            final Thread[] threads = new Thread[2];
            for (int t = 0; t < 2; t++) {
                final boolean sound = t == 1;
                final int slot = t;
                threads[t] = new Thread(() -> {
                    try (final Encoder own = sound ? audio : video) {
                        for (int f = 0; f <= FPS; f++) {
                            if (sound) own.samples(f == FPS ? null : tone(RATE_HZ, 2, SampleType.S16, f * 1_600L, 1_600));
                            else own.frame(f == FPS ? null : Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA));
                            for (Packet packet; (packet = own.packet()) != null;) muxer.packet(packet);
                        }
                    } catch (final Throwable e) { failures[slot] = e; }
                });
                threads[t].start();
            }
            for (final Thread thread: threads) thread.join(60_000L);
            assertNull(failures[0]);
            assertNull(failures[1]);
            muxer.close();
            final MediaProbe probe = MediaProbe.read(file);
            assertEquals(FPS, probe.track(avutil.AVMEDIA_TYPE_VIDEO).packets());
            assertEquals(1_000_000L, probe.track(avutil.AVMEDIA_TYPE_AUDIO).endUs(), 25_000L);
        }
    }

    @Nested
    @DisplayName("Target")
    class Target {
        @Test
        @DisplayName("The file appears once finished, and an abort, an empty close or a refused track leave nothing")
        void appears() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9));
            final Path file = directory.resolve("target.mkv");
            final FFMuxer muxer = new FFMuxer(Muldex.MKV, file, null);
            muxer.video(WIDTH, HEIGHT, FPS, Codec.VP9);
            assertOnly();
            for (int f = 0; f < 90; f++) muxer.frame(Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA));
            assertOnly("target.mkv.part");
            muxer.close();
            assertOnly("target.mkv");
            Files.delete(file);

            final FFMuxer aborted = new FFMuxer(Muldex.MKV, file, null);
            aborted.video(WIDTH, HEIGHT, FPS, Codec.VP9);
            for (int f = 0; f < 90; f++) aborted.frame(Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA));
            aborted.abort();
            assertOnly();
            final FFMuxer empty = new FFMuxer(Muldex.MKV, file, null);
            empty.video(WIDTH, HEIGHT, FPS, Codec.VP9);
            assertThrows(IllegalStateException.class, empty::close);
            assertOnly();
            assertThrows(IllegalArgumentException.class, () -> new FFMuxer(Muldex.PNG, file, null), "PNG is house-made");
            assertThrows(IllegalArgumentException.class, () -> new FFMuxer(Muldex.MKV, (Path) null, null));
            final FFMuxer lost = new FFMuxer(Muldex.WEBM, directory.resolve("missing").resolve("clip.webm"), null);
            lost.video(WIDTH, HEIGHT, FPS, Codec.VP9);
            assertThrows(IOException.class, () -> { for (int f = 0; f < 90; f++) lost.frame(Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA)); }, "no such folder");
            lost.close();
        }

        @Test
        @DisplayName("A root is no target, and a header that fails on its second track leaves no file")
        void broken() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9));
            assertThrows(IllegalArgumentException.class, () -> new FFMuxer(Muldex.MKV, directory.getRoot(), null));
            if (CONFIGLESS.compareAndSet(false, true)) CodecsAPI.register(Codec.VORBIS, MediaType.AUDIO, null, ConfigLess.class);
            final FFMuxer muxer = new FFMuxer(Muldex.MKV, directory.resolve("broken.mkv"), null);
            muxer.video(WIDTH, HEIGHT, FPS, Codec.VP9);
            muxer.audio(RATE_HZ, 2, Codec.VORBIS); // NO CONFIG, WHICH ONLY THE HEADER FINDS OUT
            assertThrows(IllegalArgumentException.class, () -> { for (int f = 0; f < 90; f++) muxer.frame(Frame.of(gradient(WIDTH, HEIGHT, 4, f), WIDTH, HEIGHT, PixelFormat.BGRA)); });
            muxer.abort();
            final Field context = assertDoesNotThrow(() -> FFMuxer.class.getDeclaredField("context"));
            context.setAccessible(true);
            assertNull(assertDoesNotThrow(() -> context.get(muxer)), "the native context is freed");
            assertOnly();
        }

        @Test
        @DisplayName("A stream gets the whole file at the end and is closed, also after an abort or a refused muxer")
        void stream() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9));
            final Sink out = new Sink();
            try (final FFMuxer muxer = new FFMuxer(Muldex.WEBM, out, null)) {
                muxer.video(WIDTH, HEIGHT, FPS, Codec.VP9);
                record(muxer, WIDTH, HEIGHT, 0);
                assertEquals(0, out.size(), "nothing before the end");
            }
            assertTrue(out.closed);
            assertEquals(MediaType.VIDEO, CodecsAPI.sniff(out.toByteArray()));
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(ByteBuffer.wrap(out.toByteArray()), null))) { assertEquals(Muldex.WEBM, demuxer.info().muldex()); }
            final Sink aborted = new Sink();
            new FFMuxer(Muldex.WEBM, aborted, null).abort();
            assertTrue(aborted.closed && aborted.size() == 0);
            final Sink refused = new Sink();
            assertThrows(IllegalArgumentException.class, () -> new FFMuxer(Muldex.SVG, refused, null));
            assertTrue(refused.closed);
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Tags, language, turn, sphere and eyes come back")
        @CsvSource({ "MP4, H264, true", "MP4, H264, false", "MKV, VP9, true", "MKV, VP9, false" })
        void metadata(final String name, final String codec, final boolean sphere) throws IOException {
            assumeTrue(FFCodecs.encodes(codec));
            final Path file = directory.resolve("tagged.bin");
            // A SPHERE AND A TURN SHARE ONE FIELD OF MATROSKA, SO EACH GOES IN ITS OWN FILE
            final MediaMetadata metadata = new MediaMetadata().title("Título").author("One").author("Two").album("Album").genre("Genre").put(MediaMetadata.METAKEY_STEREO, "top_bottom");
            if (sphere) metadata.put(MediaMetadata.METAKEY_SPHERICAL, true);
            else metadata.rotation(90);
            try (final FFMuxer muxer = new FFMuxer(new Muldex(name, codec), file, Encoding.DEFAULT.metadata(metadata))) {
                muxer.video(WIDTH, HEIGHT, FPS);
                record(muxer, WIDTH, HEIGHT, 0);
            }
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                final MediaMetadata found = demuxer.info().metadata();
                assertEquals("Título", found.title());
                assertEquals(List.of("One, Two"), found.authors());
                assertEquals("Album", found.album());
                assertEquals("Genre", found.genre());
                assertEquals(sphere ? 0 : 90, found.rotation());
                assertEquals(sphere ? true : null, found.value(MediaMetadata.METAKEY_SPHERICAL));
                assertEquals("top_bottom", found.value(MediaMetadata.METAKEY_STEREO));
            }
        }
    }

    @Nested
    @DisplayName("Copied")
    class Copied {
        @Test
        @DisplayName("Tracks change of format without touching a byte, with their times, their languages and the index at the front")
        void remux() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.H264));
            final Path mkv = directory.resolve("a.mkv"), mp4 = directory.resolve("b.mp4");
            try (final FFMuxer muxer = new FFMuxer(Muldex.MKV, mkv, null)) {
                muxer.video(WIDTH, HEIGHT, 29.97f, Codec.H264);
                muxer.audio(RATE_HZ, 2, Codec.AAC);
                record(muxer, WIDTH, HEIGHT, RATE_HZ);
            }
            copy(mkv, new FFMuxer(Muldex.MP4, mp4, null));
            for (final MediaType kind: new MediaType[] { MediaType.VIDEO, MediaType.AUDIO }) {
                final List<byte[]> expected = payloads(mkv, kind), found = payloads(mp4, kind);
                assertEquals(expected.size(), found.size());
                for (int i = 0; i < found.size(); i++) assertArrayEquals(expected.get(i), found.get(i), kind + " packet " + i);
            }
            final String head = new String(Files.readAllBytes(mp4), StandardCharsets.ISO_8859_1);
            assertTrue(head.indexOf("moov") < head.indexOf("mdat"), "players start before the whole file arrives");
        }

        @Test
        @DisplayName("Matroska takes copies of codecs no format here names, languages included, and the others refuse them")
        void anyCodec() throws IOException {
            final Path ts = Fixtures.transportSegments(directory, 64, 64, 25, 1, 1, 8).get(0), mkv = directory.resolve("a.mkv");
            copy(ts, new FFMuxer(Muldex.MKV, mkv, null));
            assertEquals(avcodec.AV_CODEC_ID_MPEG2VIDEO, MediaProbe.read(mkv).tracks().get(0).codec());
            assertEquals(25, MediaProbe.read(mkv).tracks().get(0).packets());
            assertThrows(IllegalArgumentException.class, () -> copy(ts, new FFMuxer(Muldex.MP4, directory.resolve("b.mp4"), null)));

            final Path dubbed = directory.resolve("dubbed.mkv"), one = directory.resolve("one.mkv");
            Fixtures.dubbed(dubbed, 8_000, 1, 0, "spa");
            copy(dubbed, new FFMuxer(Muldex.MKV, one, null));
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(one, null))) { assertEquals("spa", demuxer.info().audio().language()); }
        }

        @Test
        @DisplayName("A track of a house-made format and a cover are never copied")
        void refused() throws IOException {
            try (final FFMuxer muxer = new FFMuxer(new Muldex("MKV", Codec.VP8, Codec.JPEG), directory.resolve("a.mkv"), null)) {
                assertFalse(muxer.carries(new MediaInfo.Track(0, Codec.VP8, MediaType.IMAGE, 64, 64, PixelFormat.BGRA, 8, Colorimetry.SRGB, false, false, 0f, 1, 1, 0, 0, 0L, null, null)), "a WebP frame");
                assertTrue(muxer.carries(MediaInfo.Track.video(0, Codec.VP8, 64, 64, 30f)), "a registered VP8 track");
                muxer.abort();
            }
        }

        @Test
        @DisplayName("Pictures that only start to come out of order later, or one without a time between them, keep every time and their order")
        void lateReorder() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.VP9));
            // THE PAYLOAD IS THE NUMBER OF THE PACKET. FIFTY IN ORDER, THEN GROUPS OF I B B, AND NUMBER 60 STATES NO TIME
            final MediaInfo.Track plain = MediaInfo.Track.video(0, Codec.VP9, 64, 64, 30f);
            final Path file = directory.resolve("late.mkv");
            final List<Long> times = new ArrayList<>();
            for (int i = 0; i < 95; i++) times.add(i < 50 ? i * 40L : ((i - 50) / 3 * 3 + 50 + (i % 3 == 2 ? 2 : i % 3 == 0 ? 0 : 1)) * 40L);
            try (final FFMuxer muxer = new FFMuxer(Muldex.MKV, file, null)) {
                muxer.track(plain);
                for (int i = 0; i < 95; i++) muxer.packet(new Packet(plain, ByteBuffer.wrap(new byte[] { (byte) 0x82, 0x49, (byte) 0x83, 0x42, (byte) i }), i == 60 ? Frame.NO_TIME : times.get(i), 40L, i % 10 == 0));
            }
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                for (int i = 0; i < 95; i++) try (final Packet packet = demuxer.packet()) {
                    assertNotNull(packet, "packet " + i);
                    assertEquals(i, packet.data().get(4), "the order they were given in");
                    if (i != 60) assertEquals(times.get(i), packet.timeMs(), "packet " + i + " shows when it said");
                }
            }
        }

        @ParameterizedTest(name = "{displayName}: decode times stated {0}")
        @DisplayName("Packets made by hand whose pictures show out of order keep every time under a decode order that grows")
        @CsvSource({ "true", "false" })
        void byHand(final boolean stated) throws IOException {
            // THE FIXTURE HAS B-FRAMES: ITS PACKETS COME IN DECODE ORDER AND SHOW IN ANOTHER
            final List<Packet> packets = new ArrayList<>();
            final Path file = directory.resolve("hand.mp4");
            final MediaInfo.Track plain;
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(Fixtures.MP4_H264, null))) {
                final MediaInfo.Track own = demuxer.info().video();
                plain = new MediaInfo.Track(0, Codec.H264, MediaType.VIDEO, own.width(), own.height(), own.format(), 8, own.color(), false, false, own.fps(), 0, 1, 0, 0, 0L, null, own.config());
                demuxer.select(own);
                for (int i = 0; i < 90; i++) try (final Packet packet = demuxer.packet()) {
                    final ByteBuffer data = ByteBuffer.allocate(packet.data().remaining()).put(packet.data()).flip();
                    packets.add(stated ? new Packet(plain, data, packet.timeMs(), packet.decodeMs(), packet.durationMs(), packet.key()) : new Packet(plain, data, packet.timeMs(), packet.durationMs(), packet.key()));
                }
            }
            final List<Long> times = packets.stream().map(Packet::timeMs).toList();
            assertFalse(times.equals(times.stream().sorted().toList()), "the fixture reorders its pictures");
            try (final FFMuxer muxer = new FFMuxer(Muldex.MP4, file, null)) {
                muxer.track(plain);
                for (final Packet packet: packets) muxer.packet(packet);
            }
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
                long last = Long.MIN_VALUE;
                final long first = times.stream().min(Long::compare).orElseThrow();
                for (int i = 0; i < 90; i++) try (final Packet packet = demuxer.packet()) {
                    assertNotNull(packet, "packet " + i);
                    assertEquals(times.get(i) - first, packet.timeMs(), 1L, "packet " + i + " shows when it said");
                    assertTrue(((FFPacket) packet).dts() > last, "the decode order grows");
                    last = ((FFPacket) packet).dts();
                }
                assertNull(demuxer.packet());
            }
        }
    }

    /** An encoder that forgets the config of its codec. */
    public static final class ConfigLess extends Encoder {
        public ConfigLess(final MediaInfo.Track track, final Encoding encoding) { super(track, encoding); }

        @Override public Packet packet() { return null; }
        @Override public void samples(final Samples samples) {}
        @Override public void close() {}
    }

    private static final class Sink extends ByteArrayOutputStream {
        private boolean closed;

        @Override public void close() { this.closed = true; }
    }
}
