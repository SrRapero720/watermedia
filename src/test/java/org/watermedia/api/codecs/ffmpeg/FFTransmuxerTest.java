package org.watermedia.api.codecs.ffmpeg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.codecs.ffmpeg.FFTransmuxer.Source;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.MediaProbe;
import org.watermedia.test.support.Origin;
import org.watermedia.test.support.Recorded;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link FFTransmuxer}: what it copies and what it encodes again, with the recorded packets where it encodes, a
 * separate sound, bitrate and frame rate limits, HDR and the turn of a phone, holes and clocks that restart, every kind of source and
 * target, tags, progress, and aborts and failures at every stage that leave no file.
 */
@DisplayName("FFTransmuxer")
public class FFTransmuxerTest {
    private static final int WIDTH = 160, HEIGHT = 120, FPS = 30, SECONDS = 3;
    private static final long ABORT_MS = 5_000L;

    @TempDir static Path shared;
    private static Path source;   // H.264 + AAC
    private static Path picture;  // VP9, NO SOUND
    private static Path sound;    // AAC, NO PICTURE

    @TempDir Path directory;

    @BeforeEach
    void clips() throws IOException {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
        if (source != null) return;
        Fixtures.clip(shared.resolve("source.mp4"), Muldex.MP4, Codec.H264, Codec.AAC, WIDTH, HEIGHT, FPS, SECONDS);
        Fixtures.clip(shared.resolve("picture.webm"), Muldex.WEBM, Codec.VP9, null, WIDTH, HEIGHT, FPS, SECONDS);
        Fixtures.clip(shared.resolve("sound.m4a"), Muldex.M4A, null, Codec.AAC, WIDTH, HEIGHT, FPS, SECONDS);
        picture = shared.resolve("picture.webm");
        sound = shared.resolve("sound.m4a");
        source = shared.resolve("source.mp4");
    }

    // UTILITY
    private FFTransmuxer transmuxer(final Path from, final Muldex muldex, final Encoding encoding, final String file) throws IOException {
        return new FFTransmuxer(Source.of(from), null, muldex, encoding, this.directory.resolve(file), null);
    }

    private MediaProbe run(final FFTransmuxer transmuxer, final String file) throws IOException {
        assertTrue(transmuxer.run(), "the run must write its file");
        assertFalse(Files.exists(this.directory.resolve(file + ".part")), "the finished file replaces its temporary one");
        return MediaProbe.read(this.directory.resolve(file));
    }

    private void assertNothing(final String file) {
        assertFalse(Files.exists(this.directory.resolve(file)), "no file");
        assertFalse(Files.exists(this.directory.resolve(file + ".part")), "no temporary file");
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

    private static List<Long> times(final Path file) throws IOException {
        final List<Long> times = new ArrayList<>();
        try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
            demuxer.select(demuxer.info().video());
            for (Packet packet; (packet = demuxer.packet()) != null; packet.close()) times.add(((FFTrack) packet.track()).us(((FFPacket) packet).pts()));
        }
        return times.stream().sorted().toList();
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Choices")
    class Choices {
        @Test
        @DisplayName("A bad target, a format of ours and a codec the format does not carry are refused before anything opens")
        void refused() throws IOException {
            final Path file = directory.resolve("refused.mp4");
            final Source never = abort -> { throw new AssertionError("nothing may open"); };
            assertThrows(IllegalArgumentException.class, () -> new FFTransmuxer(null, null, Muldex.MP4, null, file, null));
            assertThrows(IllegalArgumentException.class, () -> new FFTransmuxer(never, null, Muldex.MP4, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new FFTransmuxer(never, null, Muldex.MP4, null, file, new ByteArrayOutputStream()));
            assertThrows(IllegalArgumentException.class, () -> new FFTransmuxer(never, null, Muldex.PNG, null, file, null));
            try (final FFTransmuxer webm = new FFTransmuxer(never, null, Muldex.WEBM, null, file, null)) {
                assertThrows(IllegalArgumentException.class, () -> webm.video(Codec.H264));
                assertThrows(IllegalArgumentException.class, () -> webm.video(Codec.OPUS), "sound is no picture");
                assertThrows(IllegalArgumentException.class, () -> webm.audio(Codec.AAC));
                assertThrows(IllegalArgumentException.class, () -> webm.video("NOTHING"));
            }
            assertNothing("refused.mp4");
        }

        @Test
        @DisplayName("Tracks the format carries are copied, every packet and byte of them, with the times of the source")
        void copies() throws IOException {
            final MediaProbe original = MediaProbe.read(source);
            final FFTransmuxer transmuxer = transmuxer(source, Muldex.MKV, null, "copy.mkv");
            final MediaProbe copy = run(transmuxer, "copy.mkv");
            assertNull(transmuxer.encoder(), "nothing was encoded");
            assertEquals(avcodec.AV_CODEC_ID_H264, copy.track(avutil.AVMEDIA_TYPE_VIDEO).codec());
            assertEquals(avcodec.AV_CODEC_ID_AAC, copy.track(avutil.AVMEDIA_TYPE_AUDIO).codec());
            assertTrue(Math.abs(copy.durationUs() - original.durationUs()) <= 50_000L);
            final FFTransmuxer back = new FFTransmuxer(Source.of(directory.resolve("copy.mkv")), null, Muldex.MP4, null, directory.resolve("back.mp4"), null);
            back.video(Codec.HEVC, Codec.H264); // A SOURCE ALREADY IN ONE OF THE LIST IS COPIED, WHATEVER ITS PLACE
            run(back, "back.mp4");
            for (final MediaType kind: new MediaType[] { MediaType.VIDEO, MediaType.AUDIO }) {
                final List<byte[]> expected = payloads(source, kind), found = payloads(directory.resolve("back.mp4"), kind);
                assertEquals(expected.size(), found.size());
                for (int i = 0; i < found.size(); i++) assertArrayEquals(expected.get(i), found.get(i), kind + " packet " + i);
            }
        }

        @Test
        @DisplayName("Tracks it does not carry are encoded again, with the size, the frames, their exact times and the length of the source")
        void recodes() throws IOException {
            final FFTransmuxer transmuxer = transmuxer(source, Muldex.WEBM, null, "recode.webm");
            transmuxer.video(Codec.VP9);
            final MediaProbe webm = run(transmuxer, "recode.webm");
            assertEquals("libvpx-vp9", transmuxer.encoder());
            final MediaProbe.Track video = webm.track(avutil.AVMEDIA_TYPE_VIDEO), audio = webm.track(avutil.AVMEDIA_TYPE_AUDIO);
            assertEquals(avcodec.AV_CODEC_ID_VP9, video.codec());
            assertEquals(avcodec.AV_CODEC_ID_OPUS, audio.codec());
            assertEquals(WIDTH + "x" + HEIGHT, video.width() + "x" + video.height());
            assertEquals(SECONDS * FPS, video.packets());
            assertTrue(Math.abs(webm.durationUs() - SECONDS * 1_000_000L) <= 150_000L, "length " + webm.durationUs());
            assertTrue(Math.abs(audio.endUs() - SECONDS * 1_000_000L) <= 100_000L, "the sound ends at " + audio.endUs());

            // MP4 KEEPS THE 90 kHz CLOCK, SO A TIME ROUNDED TO MILLISECONDS WOULD SHOW
            final FFTransmuxer mp4 = transmuxer(source, Muldex.MP4, Encoding.DEFAULT.quality(50), "exact.mp4");
            run(mp4, "exact.mp4");
            final List<Long> times = times(directory.resolve("exact.mp4"));
            for (int i = 0; i < times.size(); i++) assertEquals(i * 1_000_000L / FPS, times.get(i), 12L, "frame " + i);
        }

        @Test
        @DisplayName("One track is copied while the other is encoded, and a quality, a bitrate or a sound bitrate always encode theirs")
        void mixes() throws IOException {
            final FFTransmuxer flac = transmuxer(source, Muldex.MKV, null, "mixed.mkv");
            flac.audio(Codec.FLAC);
            final MediaProbe mixed = run(flac, "mixed.mkv");
            assertNull(flac.encoder());
            assertEquals(avcodec.AV_CODEC_ID_FLAC, mixed.track(avutil.AVMEDIA_TYPE_AUDIO).codec());
            for (final Encoding encoding: new Encoding[] { Encoding.DEFAULT.quality(50), Encoding.DEFAULT.bitrate(300_000) }) {
                final FFTransmuxer forced = transmuxer(source, Muldex.MP4, encoding, "forced.mp4");
                run(forced, "forced.mp4");
                assertNotNull(forced.encoder(), "asking for a size or a quality encodes");
                assertArrayEquals(payloads(source, MediaType.AUDIO).get(5), payloads(directory.resolve("forced.mp4"), MediaType.AUDIO).get(5), "the sound stays a copy");
            }
            final FFTransmuxer thin = transmuxer(source, Muldex.MP4, Encoding.DEFAULT.audioBitrate(48_000), "thin.mp4");
            run(thin, "thin.mp4");
            assertNull(thin.encoder());
            assertTrue(payloads(directory.resolve("thin.mp4"), MediaType.AUDIO).stream().mapToLong(bytes -> bytes.length).sum() < payloads(source, MediaType.AUDIO).stream().mapToLong(bytes -> bytes.length).sum());
        }

        @Test
        @DisplayName("A separate sound joins the picture of the main source, replaces its sound, and alone never opens it")
        void separate() throws IOException {
            final MediaProbe joined = run(new FFTransmuxer(Source.of(picture), Source.of(sound), Muldex.MKV, null, directory.resolve("joined.mkv"), null), "joined.mkv");
            assertEquals(avcodec.AV_CODEC_ID_VP9, joined.track(avutil.AVMEDIA_TYPE_VIDEO).codec());
            assertEquals(avcodec.AV_CODEC_ID_AAC, joined.track(avutil.AVMEDIA_TYPE_AUDIO).codec());
            assertEquals(SECONDS * FPS, joined.track(avutil.AVMEDIA_TYPE_VIDEO).packets());
            assertEquals(2, run(new FFTransmuxer(Source.of(source), Source.of(sound), Muldex.MP4, null, directory.resolve("replaced.mp4"), null), "replaced.mp4").tracks().size());
            final FFTransmuxer alone = new FFTransmuxer(Source.of(URI.create("file:///missing/never-opened.mp4"), new HttpHeaders()), Source.of(sound), Muldex.M4A, null, directory.resolve("alone.m4a"), null);
            assertEquals(1, run(alone, "alone.m4a").tracks().size());
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A format of sound takes the sound alone, copied or encoded")
        @CsvSource({ "M4A, AAC", "MP3, MP3", "OGG, OPUS" })
        void soundOnly(final String name, final String codec) throws IOException {
            assumeTrue(FFCodecs.encodes(codec));
            final MediaProbe probe = run(transmuxer(source, new Muldex(name, codec), null, "sound.bin"), "sound.bin");
            assertEquals(1, probe.tracks().size());
            assertEquals(FFCodecs.id(codec), probe.tracks().get(0).codec());
            assertTrue(Math.abs(probe.durationUs() - SECONDS * 1_000_000L) <= 150_000L, "length " + probe.durationUs());
        }

        @Test
        @DisplayName("Dropped tracks are left out")
        void dropped() throws IOException {
            final FFTransmuxer silent = transmuxer(source, Muldex.MP4, null, "silent.mp4");
            silent.dropAudio();
            assertNull(run(silent, "silent.mp4").track(avutil.AVMEDIA_TYPE_AUDIO));
            final FFTransmuxer blind = transmuxer(source, Muldex.MP4, null, "blind.mp4");
            blind.dropVideo();
            assertNull(run(blind, "blind.mp4").track(avutil.AVMEDIA_TYPE_VIDEO));
        }

        @Test
        @DisplayName("An animation of ours is encoded, never copied")
        void house() throws IOException {
            final Source gif = abort -> CodecsAPI.demuxer(Fixtures.GIF_ANIMATED);
            final int frames;
            try (final var demuxer = CodecsAPI.demuxer(Fixtures.GIF_ANIMATED)) { int count = 0; while (demuxer.frame() != null) count++; frames = count; }
            final FFTransmuxer transmuxer = new FFTransmuxer(gif, null, Muldex.WEBM, null, directory.resolve("gif.webm"), null);
            transmuxer.video(Codec.VP9);
            assertEquals(frames, run(transmuxer, "gif.webm").tracks().get(0).packets());
        }
    }

    @Nested
    @DisplayName("Encoding")
    class Encodings {
        @Test
        @DisplayName("Encoded pictures and sound have the recorded packets, keyframes and size at a bitrate")
        void sameAsRecorded() throws IOException {
            final FFTransmuxer transmuxer = transmuxer(source, Muldex.WEBM, Encoding.DEFAULT.bitrate(300_000).audioBitrate(96_000), "new.webm");
            transmuxer.video(Codec.VP9);
            run(transmuxer, "new.webm");
            final Recorded recorded = new Recorded("ffmpeg.txt");
            for (final MediaType kind: new MediaType[] { MediaType.VIDEO, MediaType.AUDIO }) {
                final List<Integer> keys = new ArrayList<>();
                int count = 0, bytes = 0;
                try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve("new.webm"), null))) {
                    demuxer.select(kind == MediaType.VIDEO ? demuxer.info().video() : demuxer.info().audio());
                    for (Packet packet; (packet = demuxer.packet()) != null; packet.close(), count++) {
                        if (packet.key()) keys.add(count);
                        bytes += packet.data().remaining();
                    }
                }
                final List<String> expected = recorded.of("transcoded " + (kind == MediaType.VIDEO ? Codec.VP9 : Codec.OPUS));
                assertEquals(expected.get(0), count + " packets" + (kind == MediaType.VIDEO ? ", keys " + keys : ""));
                final int size = Integer.parseInt(expected.get(1).split(" ")[0]);
                assertEquals(size, bytes, size / 20.0, kind + " bytes");
            }
        }

        @Test
        @DisplayName("A lower bitrate writes a smaller file")
        void bitrate() throws IOException {
            final long[] sizes = new long[2];
            for (int i = 0; i < 2; i++) {
                final FFTransmuxer transmuxer = transmuxer(picture, Muldex.WEBM, Encoding.DEFAULT.bitrate(i == 0 ? 60_000 : 600_000), "bitrate.webm");
                transmuxer.video(Codec.VP9);
                run(transmuxer, "bitrate.webm");
                sizes[i] = Files.size(directory.resolve("bitrate.webm"));
            }
            assertTrue(sizes[0] < sizes[1], sizes[0] + " and " + sizes[1] + " bytes");
        }

        @Test
        @DisplayName("A frame rate limit under the source's encodes it and drops frames down to it, and one above limits nothing")
        void frameRate() throws IOException {
            final Encoding encoding = Encoding.DEFAULT.quality(30);
            final MediaProbe half = run(transmuxer(source, Muldex.MP4, encoding.fps(15), "half.mp4"), "half.mp4");
            assertEquals(SECONDS * 15, half.track(avutil.AVMEDIA_TYPE_VIDEO).packets());
            assertEquals(SECONDS * 1_000_000L, half.track(avutil.AVMEDIA_TYPE_VIDEO).endUs(), 1_000L, "the last frame lasts one of the limit");
            assertEquals(SECONDS * FPS, run(transmuxer(source, Muldex.MP4, encoding.fps(60), "whole.mp4"), "whole.mp4").track(avutil.AVMEDIA_TYPE_VIDEO).packets());
            final FFTransmuxer limited = transmuxer(source, Muldex.MP4, Encoding.DEFAULT.fps(15), "limited.mp4");
            assertEquals(SECONDS * 15, run(limited, "limited.mp4").track(avutil.AVMEDIA_TYPE_VIDEO).packets());
            assertNotNull(limited.encoder(), "a limit alone encodes");
            final FFTransmuxer copied = transmuxer(source, Muldex.MP4, Encoding.DEFAULT.fps(60), "copied.mp4");
            run(copied, "copied.mp4");
            assertNull(copied.encoder(), "one the source respects copies");
        }

        @Test
        @DisplayName("Asking for the GPU always writes the file and names its encoder")
        void hardware() throws IOException {
            final FFTransmuxer transmuxer = transmuxer(source, Muldex.MP4, Encoding.DEFAULT.bitrate(300_000).hardware(true), "hardware.mp4");
            assertEquals(avcodec.AV_CODEC_ID_H264, run(transmuxer, "hardware.mp4").track(avutil.AVMEDIA_TYPE_VIDEO).codec());
            assertTrue(transmuxer.encoder().contains("264"), transmuxer.encoder());
        }

        @Test
        @DisplayName("HDR stays HDR in a codec with the bits, and keeps its tags in one without them")
        void hdr() throws IOException {
            assumeTrue(FFCodecs.encodes(Codec.AV1) && FFCodecs.encodes(Codec.H264));
            final Colorimetry color = new Colorimetry(Colorimetry.Matrix.BT2020, false, true, false, Colorimetry.Transfer.PQ, true);
            final Path file = directory.resolve("hdr.mkv");
            final ByteBuffer pixels = ByteBuffer.allocateDirect((int) PixelFormat.YUV420P.frameBytes(128, 96, 10)).order(ByteOrder.LITTLE_ENDIAN);
            while (pixels.hasRemaining()) pixels.putShort((short) 512);
            pixels.flip();
            final FFMuxer muxer = new FFMuxer(Muldex.MKV, file, null);
            try (muxer; final FFEncoder encoder = new FFEncoder(new MediaInfo.Track(0, Codec.PRORES, MediaType.VIDEO, 128, 96, null, 10, color, false, false, 25f, 0, 1, 0, 0, 0L, null, null), null, Muldex.MKV)) {
                muxer.track(encoder.track());
                for (int i = 0; i <= 10; i++) {
                    encoder.frame(i == 10 ? null : new Frame(pixels, 128, 96, PixelFormat.YUV420P, 10, color, i * 40L, 40L));
                    for (Packet packet; (packet = encoder.packet()) != null;) muxer.packet(packet);
                }
            }
            for (final String codec: new String[] { Codec.AV1, Codec.H264 }) {
                final FFTransmuxer transmuxer = new FFTransmuxer(Source.of(file), null, Muldex.MP4, null, directory.resolve(codec), null);
                transmuxer.video(codec);
                run(transmuxer, codec);
                try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve(codec), null))) {
                    assertEquals(codec.equals(Codec.AV1) ? 10 : 8, demuxer.info().video().bits());
                    assertEquals(color, demuxer.info().video().color(), codec);
                    assertEquals(color, demuxer.frame().color(), codec);
                }
                assertEquals(codec.equals(Codec.AV1), transmuxer.warnings().isEmpty(), "fewer bits warn: " + transmuxer.warnings());
            }
        }

        @Test
        @DisplayName("A source that states no rate is limited too, and one with packets of its own is never copied")
        void ofOthers() throws IOException {
            final Scripted demuxer = new Scripted(MediaInfo.Track.video(0, Codec.VP9, 64, 64, 0f), 60, null);
            final FFTransmuxer transmuxer = new FFTransmuxer(abort -> demuxer, null, Muldex.WEBM, Encoding.DEFAULT.fps(30), directory.resolve("scripted.webm"), null);
            transmuxer.video(Codec.VP9);
            assertEquals(30, run(transmuxer, "scripted.webm").tracks().get(0).packets(), "60 pictures of one second");
            assertNotNull(transmuxer.encoder());
            final Scripted whole = new Scripted(MediaInfo.Track.video(0, Codec.VP9, 64, 64, 60f), 60, null);
            final FFTransmuxer same = new FFTransmuxer(abort -> whole, null, Muldex.WEBM, null, directory.resolve("whole.webm"), null);
            same.video(Codec.VP9);
            run(same, "whole.webm");
            assertNotNull(same.encoder(), "its packets only mean something to its decoder");
        }

        @Test
        @DisplayName("Transparency is encoded by the first codec that keeps it, and refused where the format has no place for it")
        void alpha() throws IOException {
            final FFTransmuxer webm = transmuxer(source, Muldex.WEBM, Encoding.DEFAULT.alpha(true), "alpha.webm");
            run(webm, "alpha.webm");
            assertEquals("libvpx-vp9", webm.encoder(), "AV1, the first of the format, keeps none");
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve("alpha.webm"), null))) { assertTrue(demuxer.info().video().alpha()); }
            final FFTransmuxer copy = transmuxer(directory.resolve("alpha.webm"), Muldex.MKV, Encoding.DEFAULT.alpha(true), "alpha.mkv");
            run(copy, "alpha.mkv");
            assertNull(copy.encoder(), "a source that has it is copied where it fits");
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve("alpha.mkv"), null))) { assertTrue(demuxer.info().video().alpha(), "and says so"); }
            assertThrows(UnsupportedFormatException.class, transmuxer(directory.resolve("alpha.webm"), Muldex.MP4, Encoding.DEFAULT.alpha(true), "alpha.mp4")::run);
            assertNothing("alpha.mp4");
        }

        @Test
        @DisplayName("An encoder a mod registered writes the codec FFmpeg lacks")
        void registered() throws IOException {
            CodecsAPI.register("AC3", MediaType.AUDIO, null, Ac3.class);
            final FFTransmuxer transmuxer = transmuxer(sound, new Muldex("MKV", "AC3"), null, "registered.mkv");
            transmuxer.audio("AC3");
            assertEquals(avcodec.AV_CODEC_ID_AC3, run(transmuxer, "registered.mkv").tracks().get(0).codec());
        }

        @Test
        @DisplayName("The turn of a phone video survives a copy and an encode")
        void rotation() throws IOException {
            final Path turned = directory.resolve("turned.mp4");
            Fixtures.rotated(source, turned, 90);
            final double turn = MediaProbe.read(turned).track(avutil.AVMEDIA_TYPE_VIDEO).rotation();
            assertEquals(90.0, Math.abs(turn), 0.5);
            assertEquals(turn, run(transmuxer(turned, Muldex.MP4, null, "copy.mp4"), "copy.mp4").track(avutil.AVMEDIA_TYPE_VIDEO).rotation(), 0.5);
            assertEquals(turn, run(transmuxer(turned, Muldex.MP4, Encoding.DEFAULT.quality(50), "encode.mp4"), "encode.mp4").track(avutil.AVMEDIA_TYPE_VIDEO).rotation(), 0.5);
        }
    }

    @Nested
    @DisplayName("Timeline")
    class Timeline {
        @Test
        @DisplayName("A hole in the sound stays a hole, filled with silence when it is encoded")
        void hole() throws IOException {
            final Path holed = directory.resolve("holed.mkv");
            Fixtures.holed(holed, 48_000, 4, 2, 2, Fixtures.level(0));
            assertEquals(6_000_000L, run(transmuxer(holed, Muldex.MKV, null, "copy.mkv"), "copy.mkv").tracks().get(0).endUs(), 100_000L);
            final FFTransmuxer encode = transmuxer(holed, Muldex.MKV, null, "encode.mkv");
            encode.audio(Codec.FLAC);
            assertEquals(6_000_000L, run(encode, "encode.mkv").tracks().get(0).endUs(), 200_000L);
        }

        @ParameterizedTest(name = "{displayName}: encoded {0}")
        @DisplayName("A playlist whose segments restart their clock comes out as one timeline")
        @ValueSource(booleans = { false, true })
        void clockRestarts(final boolean encoded) throws IOException {
            final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n");
            for (int i = 0; i < 3; i++) {
                Fixtures.segment(directory.resolve("segment" + i + ".mkv"), 48_000, 2, Fixtures.level(i));
                playlist.append(i == 0 ? "" : "#EXT-X-DISCONTINUITY\n").append("#EXTINF:2.0,\nsegment").append(i).append(".mkv\n");
            }
            final Path media = Files.writeString(directory.resolve("media.m3u8"), playlist.append("#EXT-X-ENDLIST\n"), StandardCharsets.UTF_8);
            final MediaProbe.Track raw = MediaProbe.read(media).tracks().get(0);
            assertTrue(raw.packets() > 20 && raw.endUs() <= 2_000_000L, "the fixture restarts its clock: " + raw);
            final FFTransmuxer transmuxer = transmuxer(media, Muldex.MKV, null, "whole.mkv");
            if (encoded) transmuxer.audio(Codec.FLAC);
            final MediaProbe.Track whole = run(transmuxer, "whole.mkv").tracks().get(0);
            if (!encoded) assertEquals(raw.packets(), whole.packets());
            assertEquals(raw.packets() * 100_000L, whole.endUs(), encoded ? 200_000L : 100_000L);
        }
    }

    @Nested
    @DisplayName("Sources and targets")
    class Ends {
        @Test
        @DisplayName("An address, a buffer and a stream give the file a path gives, and a stream target gets it whole and is closed")
        void kinds() throws IOException {
            final byte[] bytes = Files.readAllBytes(picture);
            final AtomicBoolean closed = new AtomicBoolean(), written = new AtomicBoolean();
            final ByteArrayInputStream stream = new ByteArrayInputStream(bytes) { @Override public void close() { closed.set(true); } };
            final Source[] sources = { Source.of(picture.toUri(), new HttpHeaders()), Source.of(ByteBuffer.wrap(bytes)), Source.of(stream) };
            final List<byte[]> expected = payloads(picture, MediaType.VIDEO);
            for (final Source from: sources) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream() { @Override public void close() { written.set(true); } };
                written.set(false);
                assertTrue(new FFTransmuxer(from, null, Muldex.MKV, null, null, out).run());
                assertTrue(written.get(), "the target closes");
                final Path file = Files.write(directory.resolve("out.mkv"), out.toByteArray());
                final List<byte[]> found = payloads(file, MediaType.VIDEO);
                assertEquals(expected.size(), found.size());
                assertArrayEquals(expected.get(40), found.get(40));
            }
            assertTrue(closed.get(), "the stream closes");
        }

        @Test
        @DisplayName("The tags of the source stay unless the caller gives others, and a root is no target")
        void tags() throws IOException {
            final MediaMetadata metadata = new MediaMetadata().title("A title").author("An author").album("An album").genre("A genre").comment("A comment");
            run(transmuxer(source, Muldex.MKV, Encoding.DEFAULT.metadata(metadata), "first.mkv"), "first.mkv");
            run(transmuxer(directory.resolve("first.mkv"), Muldex.MP4, null, "second.mp4"), "second.mp4");
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve("second.mp4"), null))) {
                final MediaMetadata found = demuxer.info().metadata();
                assertEquals("A title", found.title());
                assertEquals(List.of("An author"), found.authors());
                assertEquals("An album", found.album());
                assertEquals("A genre", found.genre());
                assertEquals(List.of("A comment"), found.comments());
            }
            run(transmuxer(directory.resolve("first.mkv"), Muldex.MP4, Encoding.DEFAULT.metadata(new MediaMetadata().title("Another")), "third.mp4"), "third.mp4");
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(directory.resolve("third.mp4"), null))) {
                assertEquals("Another", demuxer.info().metadata().title());
                assertNull(demuxer.info().metadata().album(), "the caller's replace them all");
            }
            assertThrows(IllegalArgumentException.class, () -> new FFTransmuxer(Source.of(source), null, Muldex.MKV, null, directory.getRoot(), null));
        }

        @Test
        @DisplayName("One that never runs closes its stream and its target")
        void neverRun() throws IOException {
            final AtomicInteger closed = new AtomicInteger();
            final FFTransmuxer transmuxer = new FFTransmuxer(Source.of(new ByteArrayInputStream(new byte[0]) { @Override public void close() { closed.incrementAndGet(); } }), null, Muldex.MKV, null, null,
                    new ByteArrayOutputStream() { @Override public void close() { closed.incrementAndGet(); } });
            transmuxer.close();
            transmuxer.close();
            assertEquals(2, closed.get());
            assertThrows(IllegalStateException.class, transmuxer::run);
        }

        @Test
        @DisplayName("The tags are written, the progress ends at 1 and its listener is called")
        void progress() throws IOException {
            final AtomicInteger calls = new AtomicInteger();
            final FFTransmuxer transmuxer = transmuxer(source, Muldex.MKV, Encoding.DEFAULT.metadata(new MediaMetadata().title("A title").author("An author")), "tagged.mkv");
            transmuxer.progressed(calls::incrementAndGet);
            assertEquals(0f, transmuxer.progress());
            assertEquals("A title", run(transmuxer, "tagged.mkv").title());
            assertEquals(1f, transmuxer.progress());
            assertTrue(calls.get() > 0);
            assertThrows(IllegalStateException.class, transmuxer::run, "it runs once");
        }
    }

    @Nested
    @DisplayName("Aborts and failures")
    class Ending {
        @Test
        @DisplayName("An abort before the run, while it copies, while it encodes and at the very end leaves no file")
        void aborts() throws IOException {
            final FFTransmuxer early = transmuxer(source, Muldex.MKV, null, "early.mkv");
            early.abort();
            assertFalse(early.run());
            assertNothing("early.mkv");
            for (final boolean encode: new boolean[] { false, true }) {
                final FFTransmuxer running = transmuxer(source, Muldex.MKV, encode ? Encoding.DEFAULT.quality(50) : null, "running.mkv");
                running.progressed(running::abort); // THE FIRST PACKET WRITTEN ENDS THE RUN FROM ITS OWN THREAD
                assertFalse(running.run());
                assertNothing("running.mkv");
            }
        }

        @Test
        @DisplayName("An abort that comes as a picture is decoded closes it")
        void abortedPicture() throws IOException {
            final FFTransmuxer[] running = new FFTransmuxer[1];
            final Scripted demuxer = new Scripted(MediaInfo.Track.video(0, Codec.VP9, 64, 64, 30f), 60, () -> running[0].abort());
            running[0] = new FFTransmuxer(abort -> demuxer, null, Muldex.WEBM, null, directory.resolve("picture.webm"), null);
            running[0].video(Codec.VP9);
            assertFalse(running[0].run());
            assertEquals(1, demuxer.given.get());
            assertEquals(1, demuxer.closed.get(), "every picture given is closed");
        }

        @Test
        @DisplayName("An abort that comes while the file is being finished leaves none")
        void abortedAtTheEnd() throws IOException {
            final FFAbort abort = new FFAbort();
            final Path file = directory.resolve("last.mkv");
            final FFMuxer muxer = new FFMuxer(Muldex.MKV, file, null, null, abort);
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(picture, null))) {
                muxer.track(demuxer.info().video());
                for (Packet packet; (packet = demuxer.packet()) != null;) muxer.packet(packet);
            }
            abort.abort();
            assertThrows(IOException.class, muxer::close);
            assertNothing("last.mkv");
        }

        @Test
        @DisplayName("An abort or a close from another thread cuts an open blocked on the network")
        void blockedOpen() throws Exception {
            for (final boolean close: new boolean[] { false, true }) try (final Origin origin = Origin.of(Files.readAllBytes(source), "video/mp4")) {
                origin.hold();
                final FFTransmuxer transmuxer = new FFTransmuxer(Source.of(origin.uri(".mp4"), new HttpHeaders()), null, Muldex.MKV, null, directory.resolve("blocked.mkv"), null);
                final AtomicReference<Object> result = new AtomicReference<>();
                final Thread thread = new Thread(() -> { try { result.set(transmuxer.run()); } catch (final Throwable e) { result.set(e); } });
                thread.start();
                assertTrue(origin.awaitEntered(15_000L));
                final long started = System.nanoTime();
                if (close) transmuxer.close();
                else transmuxer.abort();
                thread.join(ABORT_MS);
                assertFalse(thread.isAlive(), "it still runs after " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
                assertEquals(false, result.get());
                assertNothing("blocked.mkv");
            }
        }

        @Test
        @DisplayName("A missing source, a missing track that was asked for, a target that does not open and a cut source fail and leave no file")
        void failures() throws IOException {
            assertThrows(IOException.class, transmuxer(directory.resolve("missing.mp4"), Muldex.MP4, null, "failed.mp4")::run);
            final FFTransmuxer silent = transmuxer(picture, Muldex.MP4, null, "failed.mp4");
            silent.audio(Codec.AAC);
            assertTrue(assertThrows(IOException.class, silent::run).getMessage().contains("no audio track"));
            final FFTransmuxer blind = transmuxer(sound, Muldex.MP4, null, "failed.mp4");
            blind.video(Codec.H264);
            assertTrue(assertThrows(IOException.class, blind::run).getMessage().contains("no video track"));
            assertNothing("failed.mp4");
            assertThrows(IOException.class, new FFTransmuxer(Source.of(picture), null, Muldex.MKV, null, directory.resolve("no").resolve("where.mkv"), null)::run);

            final byte[] half = Files.readAllBytes(picture);
            final IOException pulled = new IOException("pulled out");
            final ByteArrayInputStream broken = new ByteArrayInputStream(half, 0, half.length / 2) {
                @Override public int read(final byte[] into, final int offset, final int length) {
                    final int read = super.read(into, offset, length);
                    if (read < 0) throw new IllegalStateException(pulled);
                    return read;
                }
            };
            assertThrows(IOException.class, new FFTransmuxer(Source.of(broken), null, Muldex.MKV, null, directory.resolve("failed.mkv"), null)::run, "a cut file never looks whole");
            assertNothing("failed.mkv");
        }
    }

    // A SOURCE OF ANOTHER KIND: ONE SECOND OF PICTURES THAT LIVE OUTSIDE RAM AND PACKETS ONLY ITS DECODER UNDERSTANDS
    private static final class Scripted extends Demuxer {
        private final MediaInfo info;
        private final int count;
        private final Runnable decoded;
        private final AtomicInteger given = new AtomicInteger(), closed = new AtomicInteger();
        private int read;

        private Scripted(final MediaInfo.Track track, final int count, final Runnable decoded) {
            this.info = new MediaInfo(new Muldex("SCRIPT", track.codec()), 1_000L, List.of(track), null);
            this.count = count;
            this.decoded = decoded;
        }

        @Override public MediaInfo info() { return this.info; }
        @Override protected Packet read() { return this.read == this.count ? null : new Packet(this.info.video(), ByteBuffer.allocate(1), this.read * 1_000L / this.count, 0L, this.read++ == 0); }
        @Override protected boolean move(final long timeMs) { return false; }

        @Override
        protected Decoder open(final MediaInfo.Track track) {
            return new Decoder(track) {
                private Packet waiting;

                @Override public void packet(final Packet packet) { this.waiting = packet; }
                @Override public void flush() {}
                @Override public void close() {}

                @Override
                public IFrame frame() {
                    if (this.waiting == null) return null;
                    final Frame ram = new Frame(ByteBuffer.allocateDirect(64 * 64 * 4), 64, 64, PixelFormat.BGRA, 8, Colorimetry.SRGB, this.waiting.timeMs(), 0L);
                    this.waiting = null;
                    Scripted.this.given.incrementAndGet();
                    if (Scripted.this.decoded != null) Scripted.this.decoded.run();
                    return new VirtualFrame() {
                        @Override public int width() { return 64; }
                        @Override public int height() { return 64; }
                        @Override public PixelFormat format() { return PixelFormat.BGRA; }
                        @Override public int bits() { return 8; }
                        @Override public Colorimetry color() { return Colorimetry.SRGB; }
                        @Override public long timeMs() { return ram.timeMs(); }
                        @Override public long durationMs() { return 0L; }
                        @Override public Frame download() { return ram; }
                        @Override public void close() { Scripted.this.closed.incrementAndGet(); }
                    };
                }
            };
        }
    }

    /** An encoder that gives a silent packet for every block it takes. */
    public static final class Ac3 extends Encoder {
        private final ArrayDeque<Packet> packets = new ArrayDeque<>();

        public Ac3(final MediaInfo.Track track, final Encoding encoding) { super(track, encoding); }

        @Override public Packet packet() { return this.packets.poll(); }
        @Override public void close() {}

        @Override
        public void samples(final Samples samples) {
            if (samples != null) this.packets.add(new Packet(this.track, ByteBuffer.wrap(new byte[] { 0x0B, 0x77, 0, 0, 0, 0, 0, 0 }), samples.timeMs(), samples.count() * 1_000L / samples.sampleRate(), true));
        }
    }
}
