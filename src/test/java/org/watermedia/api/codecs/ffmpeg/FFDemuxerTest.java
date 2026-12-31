package org.watermedia.api.codecs.ffmpeg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avformat.AVFormatContext;
import org.watermedia.natives.ffmpeg.avformat.AVIOContext;
import org.watermedia.natives.ffmpeg.avformat.AVStream;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avformat;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.LocalHttp;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.Recorded;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link FFDemuxer}: what it says of a source (format, tracks with the main ones first, covers, languages, rotation,
 * length), times that count from the start over the start offset of MPEG-TS and the clock jumps of HLS, seeks that land where they
 * should, tracks that stay the same when the source opens again, an end that is only the real one, and the bitrates of {@link FFProbe}.
 */
@DisplayName("FFDemuxer")
public class FFDemuxerTest {
    private static final int FPS = 25;

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    private static FFDemuxer open(final Path file) throws IOException { return new FFDemuxer(FFSource.open(file, null)); }

    private static List<Long> times(final FFDemuxer demuxer) throws IOException {
        final List<Long> times = new ArrayList<>();
        for (Packet packet; (packet = demuxer.packet()) != null; packet.close()) times.add(packet.timeMs());
        return times;
    }

    // AN ID3 TAG WITH A PICTURE OF ANY TYPE BEFORE THE SOUND OF Fixtures.covered
    private static void covered(final Path file, final byte[] picture, final String type) throws IOException {
        Fixtures.covered(file, new byte[] { 0 }, 1);
        final byte[] plain = Files.readAllBytes(file);
        final int old = 10 + 10 + 1 + "image/jpeg".length() + 1 + 1 + 1 + 1;
        final byte[] mime = type.getBytes(StandardCharsets.US_ASCII);
        final int body = 1 + mime.length + 1 + 1 + 1 + picture.length;
        final int tag = 10 + body;
        final ByteBuffer out = ByteBuffer.allocate(10 + tag + plain.length - old);
        out.put("ID3".getBytes(StandardCharsets.US_ASCII)).put((byte) 3).put((byte) 0).put((byte) 0)
                .put((byte) (tag >> 21 & 0x7F)).put((byte) (tag >> 14 & 0x7F)).put((byte) (tag >> 7 & 0x7F)).put((byte) (tag & 0x7F));
        out.put("APIC".getBytes(StandardCharsets.US_ASCII)).putInt(body).putShort((short) 0).put((byte) 0).put(mime).put((byte) 0).put((byte) 3).put((byte) 0).put(picture);
        Files.write(file, out.put(plain, old, plain.length - old).array());
    }

    // MONO 16-BIT PCM AT 44.1 kHz IN TAGS OF 100 ms. FLV TAKES A BROKEN CONNECTION FOR ITS END
    private static byte[] flv(final int tags) {
        final int size = 1 + 4_410 * 2;
        final ByteBuffer out = ByteBuffer.allocate(13 + tags * (11 + size + 4));
        out.put("FLV".getBytes(StandardCharsets.US_ASCII)).put((byte) 1).put((byte) 4).putInt(9).putInt(0);
        for (int i = 0; i < tags; i++) {
            out.putInt(8 << 24 | size).put((byte) (i * 100 >> 16)).putShort((short) (i * 100)).put((byte) 0).put(new byte[3]).put((byte) 0x3E);
            out.position(out.position() + size - 1).putInt(11 + size);
        }
        return out.array();
    }

    // TWO RUNS OF SEGMENTS WHOSE CLOCKS BOTH START THE SAME, JOINED BY A DISCONTINUITY AS AN AD IS
    private static Path stitched(final Path directory, final int seconds) throws IOException {
        final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + seconds + "\n#EXT-X-MEDIA-SEQUENCE:0\n");
        for (final String part: new String[] { "show", "ad" }) {
            final Path folder = Files.createDirectories(directory.resolve(part));
            if (part.equals("ad")) playlist.append("#EXT-X-DISCONTINUITY\n");
            for (final Path segment: Fixtures.transportSegments(folder, 64, 64, FPS, seconds, 2, 8))
                playlist.append("#EXTINF:").append(seconds).append(".0,\n").append(part).append('/').append(segment.getFileName()).append('\n');
        }
        return Files.writeString(directory.resolve("media.m3u8"), playlist.append("#EXT-X-ENDLIST\n"));
    }

    // COPIES A CLIP INTO ANOTHER FORMAT WITH EVERY TIMESTAMP LATER, AS A CUT OF A LONGER RECORDING
    static void late(final Path source, final Path file, final String format, final long lateMs) throws IOException {
        final String path = file.toAbsolutePath().toString();
        final AVFormatContext input = new AVFormatContext(null), muxer = new AVFormatContext(null);
        if (avformat.avformat_open_input(input, source.toAbsolutePath().toString(), null, null) < 0) throw new IOException("Cannot read " + source);
        final AVPacket packet = avcodec.av_packet_alloc();
        final AVIOContext pb = new AVIOContext(null);
        try {
            if (avformat.avformat_find_stream_info(input, (PointerPointer<?>) null) < 0) throw new IOException("No streams in " + source);
            if (avformat.avformat_alloc_output_context2(muxer, null, format, path) < 0) throw new IOException("No muxer of " + format);
            for (int i = 0; i < input.nb_streams(); i++) {
                final AVStream stream = avformat.avformat_new_stream(muxer, null);
                if (avcodec.avcodec_parameters_copy(stream.codecpar(), input.streams(i).codecpar()) < 0) throw new IOException("No copy of the stream " + i);
                stream.codecpar().codec_tag(0);
                stream.time_base(input.streams(i).time_base());
            }
            if (avformat.avio_open(pb, path, avformat.AVIO_FLAG_WRITE) < 0) throw new IOException("Cannot write " + file);
            muxer.pb(pb);
            if (avformat.avformat_write_header(muxer, (AVDictionary) null) < 0) throw new IOException(format + " refused the header");
            while (avformat.av_read_frame(input, packet) >= 0) {
                final AVRational base = input.streams(packet.stream_index()).time_base();
                final long later = avutil.av_rescale_q(lateMs, avutil.av_make_q(1, 1_000), base);
                packet.pts(packet.pts() + later).dts(packet.dts() + later).pos(-1);
                avcodec.av_packet_rescale_ts(packet, base, muxer.streams(packet.stream_index()).time_base());
                if (avformat.av_interleaved_write_frame(muxer, packet) < 0) throw new IOException(format + " refused a packet");
            }
            if (avformat.av_write_trailer(muxer) < 0) throw new IOException(format + " refused the trailer");
        } finally {
            avcodec.av_packet_free(packet);
            avformat.avformat_close_input(input);
            if (!pb.isNull()) avformat.avio_close(pb);
            if (!muxer.isNull()) avformat.avformat_free_context(muxer.pb(null));
        }
    }

    // THE SOUND UP TO THE END, OUT OF A DECODER OF ITS OWN OR OF THE ONE THE DEMUXER KEEPS (null)
    private static FloatBuffer sound(final FFDemuxer demuxer, final FFDecoder decoder) throws IOException {
        final FloatBuffer out = FloatBuffer.allocate(1 << 20);
        for (boolean more = true; more;) {
            final Samples block = decoder == null ? demuxer.samples() : decoder.samples();
            if (block != null) {
                assertEquals(SampleType.FLT, block.type());
                out.put(block.pcm().duplicate().order(block.pcm().order()).asFloatBuffer());
            } else if (decoder == null || decoder.ended()) {
                more = false;
            } else {
                Packet packet = demuxer.packet();
                for (; packet != null && packet.track() != decoder.track(); packet = demuxer.packet()) packet.close();
                decoder.packet(packet);
            }
        }
        return out.flip();
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Info")
    class Info {
        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every format comes with its name, its codecs and its length")
        @CsvSource({ "MP4, H264, AAC", "MOV, H264, AAC", "MKV, VP9, OPUS", "WEBM, VP9, OPUS", "M4A, , AAC", "OGG, , OPUS", "MP3, , MP3" })
        void formats(final String name, final String video, final String audio, @TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("clip.bin");
            final Muldex muldex = Stream.of(Muldex.MP4, Muldex.MOV, Muldex.MKV, Muldex.WEBM, Muldex.M4A, Muldex.OGG, Muldex.MP3).filter(known -> known.name().equals(name)).findFirst().orElseThrow();
            Fixtures.clip(file, muldex, video, audio, 160, 120, 30, 2);
            try (final FFDemuxer demuxer = open(file)) {
                final MediaInfo info = demuxer.info();
                assertEquals(name, info.muldex().name());
                assertTrue(Math.abs(info.durationMs() - 2_000L) <= 100L, "length " + info.durationMs() + " ms");
                assertFalse(demuxer.live());
                assertFalse(demuxer.hls());
                assertEquals(audio, info.audio().codec());
                assertEquals(48_000, info.audio().sampleRate());
                assertEquals(2, info.audio().channels());
                if (video == null) {
                    assertNull(info.video(), "no picture");
                    return;
                }
                assertSame(info.tracks().get(0), info.video(), "the picture goes first");
                assertSame(info.tracks().get(1), info.audio(), "and its sound second");
                assertEquals(video, info.video().codec());
                assertEquals(MediaType.VIDEO, info.video().kind());
                assertEquals(160, info.video().width());
                assertEquals(120, info.video().height());
                assertEquals(PixelFormat.YUV420P, info.video().format());
                assertEquals(8, info.video().bits());
                assertEquals(30f, info.video().fps(), 0.1f);
                assertEquals(Colorimetry.Matrix.BT709, info.video().color().matrix(), "the encoder tags BT.709");
            }
        }

        @Test
        @DisplayName("Sound in several languages is listed with its tags, the default one first")
        void languages(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("dubbed.mkv");
            Fixtures.dubbed(file, 8_000, 2, 1, "eng", "spa", null);
            try (final FFDemuxer demuxer = open(file)) {
                final List<MediaInfo.Track> tracks = demuxer.info().tracks();
                assertEquals("spa", tracks.get(0).language(), "the default one is the main one");
                assertEquals("eng", tracks.get(1).language());
                assertNull(tracks.get(2).language(), "an untagged one names none");
                for (int i = 0; i < tracks.size(); i++) assertEquals(i, tracks.get(i).index(), "each knows its place");
                assertEquals(Codec.PCM, tracks.get(0).codec());

                // ONLY THE CHOSEN ONE IS READ, AND FFMPEG SKIPS THE REST
                demuxer.select(tracks.get(2));
                final Samples block = demuxer.samples();
                assertEquals(Fixtures.level(2), block.pcm().getShort(block.pcm().position()), "the samples of the untagged one");
            }
        }

        @ParameterizedTest(name = "{displayName}: {1}")
        @DisplayName("A cover is a track apart that no picture() takes for the content, and decodes without a time")
        @CsvSource({ "jpeg/7.jpg, image/jpeg, JPEG, 127, 95", "png/static.png, image/png, PNG, 64, 40", "gif/1.gif, image/gif, GIF, 0, 0", "webp/lossless/1.webp, image/webp, WEBP, 0, 0" })
        void covers(final String picture, final String type, final String codec, final int width, final int height, @TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("song.mp3");
            covered(file, Fixtures.readAll(Fixtures.RESOURCES.resolve(picture)), type);
            try (final FFDemuxer demuxer = open(file)) {
                final MediaInfo info = demuxer.info();
                assertEquals(Muldex.MP3, info.muldex());
                assertNull(info.video(), "a cover is no content");
                assertEquals(2, info.tracks().size());
                final MediaInfo.Track cover = info.tracks().get(1);
                assertTrue(cover.cover());
                assertEquals(codec, cover.codec());
                assertEquals(MediaType.IMAGE, cover.kind());
                demuxer.select(cover);
                for (int pass = 0; pass < 2; pass++) {
                    try (final Decoder decoder = demuxer.decoder(cover)) {
                        final Packet packet = demuxer.packet();
                        assertNotNull(packet, "the cover comes, pass " + pass);
                        assertEquals(Frame.NO_TIME, packet.timeMs(), "a cover belongs to no moment");
                        decoder.packet(packet);
                        decoder.packet(null);
                        final IFrame frame = decoder.frame();
                        assertNotNull(frame, "the cover decodes, pass " + pass);
                        assertTrue(frame.timeMs() == Frame.NO_TIME || frame.timeMs() == 0L, "at " + frame.timeMs());
                        if (width > 0) assertEquals(width + "x" + height, frame.width() + "x" + frame.height());

                    }
                    assertTrue(demuxer.seek(500), "a seek brings it again");
                }
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("The turn a phone recorded with comes clockwise")
        @CsvSource({ "90, 90", "-90, 270", "180, 180", "0, 0" })
        void rotation(final double matrix, final int clockwise, @TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("phone.mp4");
            Fixtures.rotated(Fixtures.MP4_H264, file, matrix);
            try (final FFDemuxer demuxer = open(file)) { assertEquals(clockwise, demuxer.info().metadata().rotation()); }
        }

        @Test
        @DisplayName("A file without picture or sound is refused, and its source closes")
        void nothingToRead() {
            assertThrows(IOException.class, () -> new FFDemuxer(FFSource.open(ByteBuffer.wrap("1\n00:00:01,000 --> 00:00:02,000\nhello\n\n2\n00:00:03,000 --> 00:00:04,000\nbye\n".getBytes(StandardCharsets.US_ASCII)), null)));
        }
    }

    @Nested
    @DisplayName("Time")
    class Time {
        @Test
        @DisplayName("An MPEG-TS, whose clock starts late, counts from zero, also after a seek")
        void startOffset(@TempDir final Path directory) throws IOException {
            final Path file = Fixtures.transportSegments(directory, 64, 64, FPS, 4, 2, 8).get(1);
            try (final FFDemuxer demuxer = open(file)) {
                assertEquals("MPEGTS", demuxer.info().muldex().name());
                assertEquals(List.of("MPEG2VIDEO"), demuxer.info().muldex().codecs());
                final FFTrack track = (FFTrack) demuxer.info().video();
                assertTrue(track.startUs() > 1_000_000L, "the fixture starts late: " + track.startUs() + " us");
                final List<Long> times = times(demuxer);
                assertEquals(4 * FPS, times.size());
                for (int i = 0; i < times.size(); i++) assertEquals(i * 1_000L / FPS, times.get(i), 1L, "packet " + i);
                assertTrue(demuxer.seek(2_000));
                try (final Packet packet = demuxer.packet()) {
                    assertTrue(packet.key());
                    assertTrue(packet.timeMs() <= 2_000L && packet.timeMs() >= 1_000L, "landed on " + packet.timeMs() + " ms");
                }
            }
        }

        @Test
        @DisplayName("An HLS stream whose clock starts over after a discontinuity goes on where it was, and says which packets it moved")
        void discontinuity(@TempDir final Path directory) throws IOException {
            final int seconds = 2;
            try (final FFDemuxer demuxer = open(stitched(directory, seconds))) {
                assertTrue(demuxer.hls());
                assertEquals("HLS", demuxer.info().muldex().name());
                final int each = seconds * 2 * FPS;
                int count = 0;
                for (Packet packet; (packet = demuxer.packet()) != null; packet.close()) {
                    assertEquals(count * 1_000L / FPS, packet.timeMs(), 2L, "packet " + count);
                    assertEquals(count >= each, ((FFPacket) packet).corrected(), "packet " + count + " is moved only after the jump");
                    count++;
                }
                assertEquals(each * 2, count, "every packet of both runs");
            }
        }

        @Test
        @DisplayName("A hole in the middle of a file is time that passed")
        void hole(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("holed.mkv");
            Fixtures.holed(file, 8_000, 4, 2, 20, Fixtures.level(0));
            try (final FFDemuxer demuxer = open(file)) {
                final List<Long> times = times(demuxer);
                assertEquals(1_900L, times.get(19), "before it");
                assertEquals(22_000L, times.get(20), "after it");
            }
        }

        @Test
        @DisplayName("Timestamps turn into time exactly, whatever their size")
        void exact() throws IOException {
            try (final FFDemuxer demuxer = open(Fixtures.MP4_H264)) {
                final FFTrack track = (FFTrack) demuxer.info().video();
                final long den = track.timeBase().den(), num = track.timeBase().num();
                for (final long ticks: new long[] { 0, 1, -1, 12_345, -12_345, den * 3_600 * 24 * 365 })
                    assertEquals(Math.floorDiv(ticks * num * 1_000L, den), track.ms(ticks), ticks + " ticks of " + num + "/" + den);
                assertTrue(track.us(Long.MAX_VALUE) > 0 && track.us(Long.MIN_VALUE + 1) < 0, "a crafted one keeps its sign");
                assertEquals(Frame.NO_TIME, track.ms(Long.MIN_VALUE));
            }
        }
    }

    @Nested
    @DisplayName("Seek")
    class Seek {
        @Test
        @DisplayName("Packets land on the keyframe before the target and pictures exactly on it")
        void lands(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("clip.mp4");
            Fixtures.clip(file, Muldex.MP4, Codec.H264, Codec.AAC, 160, 120, FPS, 6);
            try (final FFDemuxer demuxer = open(file)) {
                demuxer.select(demuxer.info().video());
                assertTrue(demuxer.seek(3_500));
                try (final Packet packet = demuxer.packet()) {
                    assertTrue(packet.key(), "a keyframe");
                    assertTrue(packet.timeMs() <= 3_500L, "at or before the target: " + packet.timeMs());
                }
            }
            try (final FFDemuxer demuxer = open(file)) {
                final List<Frame> all = new ArrayList<>();
                for (Frame frame; (frame = demuxer.frame()) != null;) all.add(frame);
                assertEquals(6 * FPS, all.size());
                for (final long target: new long[] { 3_500L, 0L, 5_960L, 1_020L }) {
                    assertTrue(demuxer.seek(target));
                    final Frame landed = demuxer.frame();
                    final Frame expected = all.get((int) (target * FPS / 1_000L));
                    assertEquals(expected.timeMs(), landed.timeMs(), "a seek to " + target);
                    assertEquals(expected.pixels(), landed.pixels(), "the same picture as in order");
                }
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A seek of an MPEG-TS or an HLS playlist gives the exact picture too, the first and the last ones included")
        @CsvSource({ "true", "false" })
        void transport(final boolean playlist, @TempDir final Path directory) throws IOException {
            final StringBuilder list = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n");
            final List<Path> segments = Fixtures.transportSegments(directory, 64, 64, FPS, playlist ? 2 : 6, playlist ? 3 : 1, 8);
            for (final Path segment: segments) list.append("#EXTINF:2.0,\n").append(segment.getFileName()).append('\n');
            final Path file = playlist ? Files.writeString(directory.resolve("media.m3u8"), list.append("#EXT-X-ENDLIST\n")) : segments.get(0);
            try (final FFDemuxer demuxer = open(file)) {
                final List<Frame> all = new ArrayList<>();
                for (Frame frame; (frame = demuxer.frame()) != null;) all.add(frame);
                assertEquals(6 * FPS, all.size());
                for (final long target: new long[] { 3_000L, 0L, 2_000L, 1_960L, 5_920L }) {
                    assertTrue(demuxer.seek(target));
                    final Frame landed = demuxer.frame();
                    assertEquals(target, landed.timeMs(), 1L, "a seek to " + target);
                    assertEquals(all.get((int) (target * FPS / 1_000L)).pixels(), landed.pixels(), "the same picture as in order");
                }
            }
        }

        @Test
        @DisplayName("A seek of an MPEG-TS nobody reads a picture of does not read it to look for one")
        void nobodyWatching(@TempDir final Path directory) throws IOException {
            final Path file = Fixtures.transportSegments(directory, 320, 240, FPS, 20, 1, 2).get(0);
            final FFSource source = FFSource.open(file, null);
            try (final FFDemuxer demuxer = new FFDemuxer(source)) {
                demuxer.select();
                assertTrue(demuxer.seek(2_000));
                assertNull(demuxer.packet());
                assertTrue(source.context().pb().pos() < Files.size(file) / 2, "it read up to " + source.context().pb().pos() + " of " + Files.size(file));
            }
        }

        @Test
        @DisplayName("Sound alone lands on the target instead of on the cue before it")
        void soundAlone(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("song.webm");
            Fixtures.clip(file, Muldex.WEBM, null, Codec.OPUS, 0, 0, FPS, 20);
            try (final FFDemuxer demuxer = open(file)) {
                assertTrue(demuxer.seek(12_500));
                try (final Packet packet = demuxer.packet()) { assertTrue(Math.abs(packet.timeMs() - 12_500L) <= 60L, "landed on " + packet.timeMs() + " ms"); }
            }
        }

        @ParameterizedTest(name = "{displayName}: {0} {1} {2}, {3} ms late")
        @DisplayName("A seek to the start gives the very sound and packets of the first read, the ones that prime the decoder included")
        @CsvSource({ "matroska, VP9, OPUS, 0", "matroska, VP9, OPUS, 5000", "matroska, , OPUS, 0", "matroska, , OPUS, 5000", "webm, VP9, OPUS, 0", "ogg, , OPUS, 0",
                "mp4, H264, AAC, 0", "mp4, H264, AAC, 5000", "mp4, , AAC, 0", "mp4, H264, OPUS, 0", "matroska, H264, AAC, 0", "matroska, H264, AAC, 5000", "matroska, , AAC, 0",
                "mpegts, H264, AAC, 0", "mpegts, H264, AAC, 5000", "mpegts, , AAC, 5000", "mpegts, H264, OPUS, 5000" })
        void primed(final String format, final String video, final String audio, final long lateMs, @TempDir final Path directory) throws IOException {
            final Path clip = directory.resolve("clip.bin"), file = directory.resolve("late.bin");
            Fixtures.clip(clip, format.equals("ogg") ? Muldex.OGG : audio.equals(Codec.AAC) ? video == null ? Muldex.M4A : Muldex.MP4 : Muldex.MKV, video, audio, 64, 64, FPS, 3);
            late(clip, file, format, lateMs);
            try (final FFDemuxer demuxer = open(file)) {
                final List<Long> once = times(demuxer);
                for (int pass = 0; pass < 2; pass++) {
                    assertTrue(demuxer.seek(0));
                    assertEquals(once, times(demuxer), "the packets of the seek " + pass);
                }
            }
            // A NEW DECODER EACH TIME, SO NOTHING BUT THE PACKETS TELLS THE READS APART
            try (final FFDemuxer demuxer = open(file)) {
                FloatBuffer once = null;
                for (int pass = 0; pass < 3; pass++) {
                    if (pass > 0) assertTrue(demuxer.seek(0));
                    try (final FFDecoder decoder = demuxer.decoder(demuxer.info().audio(), FFDecoder.Target.RAM)) {
                        final FloatBuffer sound = sound(demuxer, decoder);
                        if (once == null) once = sound;
                        assertTrue(once.remaining() > 2 * 48_000 * 2, "it sounds");
                        assertEquals(once.remaining(), sound.remaining(), "the length of the sound of the read " + pass);
                        assertEquals(-1, once.mismatch(sound), "the sound of the read " + pass);
                    }
                }
            }
            // THE DECODER THAT GOES ON CUTS THE START TO THE MILLISECOND, AND THE NOISE AAC MAKES UP IS NEVER THE SAME
            try (final FFDemuxer demuxer = open(file)) {
                final FloatBuffer once = sound(demuxer, null);
                for (int pass = 0; pass < 2; pass++) {
                    assertTrue(demuxer.seek(0));
                    final FloatBuffer sound = sound(demuxer, null);
                    final int cut = once.remaining() - sound.remaining();
                    assertTrue(cut >= 0 && cut <= 48 * 2, "the seek " + pass + " lost " + cut / 2 + " samples");
                    for (int i = 0; i < sound.remaining(); i++) assertEquals(once.get(cut + i), sound.get(i), 0.001F, "sample " + i + " of the seek " + pass);
                }
            }
        }

        @Test
        @DisplayName("A stream does not seek, and a source read to its end seeks back")
        void limits() throws IOException {
            final byte[] bytes = Fixtures.webm(64, 64, 30, 30);
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(new ByteArrayInputStream(bytes), null))) { assertFalse(demuxer.seek(0)); }
            try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(ByteBuffer.wrap(bytes), null))) {
                final List<Long> once = times(demuxer);
                assertNull(demuxer.packet(), "the end stays the end");
                assertTrue(demuxer.seek(0));
                assertEquals(once, times(demuxer));
                assertTrue(demuxer.seek(Long.MAX_VALUE), "a target past any end wraps nowhere");
            }
        }

        @Test
        @DisplayName("A source that only seeks once it opened again lands on the picture of the target too")
        void seeksAfterReopening(@TempDir final Path directory) throws Exception {
            final byte[] media = Files.readAllBytes(Fixtures.transportSegments(directory, 320, 240, FPS, 6, 1, 4).get(0));
            final AtomicBoolean ranges = new AtomicBoolean(), opened = new AtomicBoolean();
            final ExecutorService workers = Executors.newCachedThreadPool();
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> {
                // AFTER THE FIRST PASS THE LINK EXPIRES: EVERY RANGE IS REFUSED UNTIL THE FILE IS ASKED FOR FROM ITS FIRST BYTE AGAIN
                if (ranges.get() && String.valueOf(exchange.getRequestHeaders().getFirst("Range")).equals("bytes=0-")) opened.set(true);
                if (!ranges.get() || opened.get()) {
                    LocalHttp.respondRange(exchange, "video/mp2t", media);
                    return;
                }
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            }, workers); final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri("/clip.ts"), new HttpHeaders(), null))) {
                while (true) try (final Packet packet = demuxer.packet()) { if (packet == null) break; }
                ranges.set(true);
                assertTrue(demuxer.seek(3_000));
                assertTrue(opened.get(), "the seek opened it again");
                try (final Packet packet = demuxer.packet()) {
                    assertTrue(packet.key());
                    assertTrue(packet.timeMs() <= 3_000L && packet.timeMs() > 2_000L, "landed on " + packet.timeMs() + " ms");
                }
            } finally {
                workers.shutdownNow();
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A connection that cannot go back refuses every target but its start, and goes on where it was")
        @ValueSource(strings = { Codec.VP9, Codec.H264 })
        void reopens(final String codec, @TempDir final Path directory) throws Exception {
            // MORE THAN FFMPEG BUFFERS: WHAT IT STILL HOLDS IT CAN GO BACK IN
            final Path clip = directory.resolve("clip.bin");
            Fixtures.clip(clip, codec.equals(Codec.VP9) ? Muldex.WEBM : Muldex.MP4, codec, null, 640, 360, 30, 6);
            final byte[] webm = Files.readAllBytes(clip);
            final ExecutorService workers = Executors.newCachedThreadPool();
            // NO LENGTH AND NO RANGES: FFMPEG CANNOT GO BACK
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "video/webm");
                exchange.sendResponseHeaders(200, 0);
                try (exchange) { exchange.getResponseBody().write(webm); }
            }, workers); final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri("/clip.webm"), new HttpHeaders(), null))) {
                final MediaInfo.Track track = demuxer.info().video();
                int count = 0;
                for (; count < 90; count++) assertNotNull(demuxer.frame());
                assertFalse(demuxer.seek(1_000));
                assertEquals(3_000L, demuxer.frame().timeMs(), 1L, "it never moved");
                for (count++; demuxer.frame() != null; count++);
                assertEquals(180, count);
                assertTrue(demuxer.seek(0));
                assertEquals(0L, demuxer.frame().timeMs());
                assertSame(track, demuxer.info().video(), "the tracks stay");
            } finally {
                workers.shutdownNow();
            }
        }
    }

    @Nested
    @DisplayName("Reading")
    class Reading {
        @Test
        @DisplayName("A source opened again keeps its tracks, matched by codec and language, and discards the rest")
        void reopenedTracks(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("dubbed.mkv");
            Fixtures.dubbed(file, 8_000, 2, 1, "eng", "spa", "fre");
            final FFSource source = FFSource.open(file, null);
            try (final FFDemuxer demuxer = new FFDemuxer(source)) {
                final MediaInfo.Track french = demuxer.info().tracks().get(2);
                assertEquals("fre", french.language());
                demuxer.select(french);
                demuxer.packet().close();
                assertEquals(avcodec.AVDISCARD_ALL, source.context().streams(0).discard(), "what nobody reads is discarded");
                demuxer.reopen();
                assertEquals(avcodec.AVDISCARD_ALL, source.context().streams(0).discard(), "also after it opened again");
                int count = 0;
                for (Packet packet; (packet = demuxer.packet()) != null; packet.close(), count++) {
                    assertSame(french, packet.track());
                    assertEquals(Fixtures.level(2), packet.data().getShort(0), "the samples of the same language");
                    assertEquals(count * 100L, packet.timeMs());
                }
                assertEquals(20, count);
            }
        }

        @Test
        @DisplayName("A source that lists its streams in another order when it opens again, before anything was chosen, keeps its tracks")
        void reorderedBeforeTheFirstRead(@TempDir final Path directory) throws Exception {
            final Path first = directory.resolve("first.mkv"), second = directory.resolve("second.mkv"), third = directory.resolve("third.mkv");
            Fixtures.dubbed(first, 8_000, 1, 0, "eng", "spa");
            Fixtures.dubbed(second, 8_000, 1, 1, "spa", "eng"); // level(0) IS SPANISH NOW
            Fixtures.dubbed(third, 8_000, 1, 0, "eng");
            final AtomicReference<byte[]> body = new AtomicReference<>(Files.readAllBytes(first));
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> LocalHttp.respondRange(exchange, "video/x-matroska", body.get()));
                 final FFDemuxer moved = new FFDemuxer(FFSource.open(origin.uri("/a.mkv"), new HttpHeaders(), null)); final FFDemuxer lost = new FFDemuxer(FFSource.open(origin.uri("/b.mkv"), new HttpHeaders(), null))) {
                body.set(Files.readAllBytes(second));
                moved.reopen();
                final MediaInfo.Track spanish = moved.info().tracks().get(1);
                assertEquals("spa", spanish.language());
                moved.select(spanish);
                try (final Packet packet = moved.packet()) { assertEquals(Fixtures.level(0), packet.data().getShort(0), "the Spanish samples, wherever they are"); }

                body.set(Files.readAllBytes(third));
                lost.reopen();
                lost.select(lost.info().tracks().get(1));
                assertThrows(IOException.class, lost::packet, "a track that is gone never passes for the end");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("A download cut in the middle throws instead of passing for the end, whatever its format says")
        @CsvSource({ "audio/wav", "video/webm", "video/x-flv" })
        void cutDownload(final String type, @TempDir final Path directory) throws Exception {
            final Path wav = directory.resolve("cut.wav");
            Fixtures.wav(wav, 48_000, 1, new byte[48_000 * 2 * 120]);
            final byte[] body = switch (type) {
                case "audio/wav" -> Files.readAllBytes(wav);
                case "video/webm" -> Fixtures.webm(320, 240, 300, 30);
                default -> flv(600);
            };
            final ExecutorService workers = Executors.newCachedThreadPool();
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", type);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body, 0, body.length / 2);
                exchange.getResponseBody().flush();
                throw new IOException("cut");
            }, workers); final FFDemuxer demuxer = new FFDemuxer(FFSource.open(origin.uri("/cut"), new HttpHeaders(), null))) {
                assertThrows(IOException.class, () -> times(demuxer));
            } finally {
                workers.shutdownNow();
            }
        }

        @Test
        @DisplayName("Packets hold their bytes until they close, after which reading them throws and closing again does nothing")
        void packets() throws IOException {
            try (final FFDemuxer demuxer = open(Fixtures.MP4_H264)) {
                final Packet packet = demuxer.packet();
                final byte[] first = new byte[packet.data().remaining()];
                packet.data().get(first);
                demuxer.packet().close();
                final byte[] again = new byte[first.length];
                packet.data().get(again);
                assertEquals(ByteBuffer.wrap(first), ByteBuffer.wrap(again), "another read leaves them alone");
                assertTrue(packet.data().isReadOnly());
                packet.close();
                packet.close();
                assertThrows(IllegalStateException.class, packet::data);
                assertNull(((FFPacket) packet).packet());
            }
        }

        @Test
        @DisplayName("Tracks, packets and decoders outlive their demuxer")
        void outlive() throws IOException {
            final List<Packet> packets = new ArrayList<>();
            final Decoder decoder;
            try (final FFDemuxer demuxer = open(Fixtures.MP4_H264)) {
                demuxer.select(demuxer.info().video());
                for (int i = 0; i < 20; i++) packets.add(demuxer.packet());
                decoder = demuxer.decoder(demuxer.info().video());
            }
            System.gc();
            int frames = 0;
            try (decoder) {
                for (final Packet packet: packets) decoder.packet(packet);
                decoder.packet(null);
                while (decoder.frame() != null) frames++;
            }
            assertEquals(20, frames);
            // THE TRACK ALONE OPENS ANOTHER ONE
            try (final Decoder late = FFDecoder.open(decoder.track())) { assertNull(late.frame()); }
        }
    }

    @Nested
    @DisplayName("Probe")
    class Probes {
        @Test
        @DisplayName("A probe of an address measures the bitrate a playlist does not state, and a plain one states only what is written")
        void measured(@TempDir final Path directory) throws IOException {
            final int seconds = 2, count = 6;
            final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + seconds + "\n#EXT-X-MEDIA-SEQUENCE:0\n");
            for (final Path segment: Fixtures.transportSegments(directory, 320, 240, FPS, seconds, count, 4)) playlist.append("#EXTINF:").append(seconds).append(".0,\n").append(segment.getFileName()).append('\n');
            final Path media = Files.writeString(directory.resolve("media.m3u8"), playlist.append("#EXT-X-ENDLIST\n"));

            final String[] recorded = new Recorded("ffmpeg.txt").of("measured playlist").get(0).split(" ");
            final MediaInfo info = FFProbe.probe(media.toUri(), new HttpHeaders(), null);
            assertEquals(Long.parseLong(recorded[0]), info.durationMs());
            assertEquals(Long.parseLong(recorded[1]), info.video().bitrate(), Long.parseLong(recorded[1]) / 100L, "the segments may code a little differently elsewhere");
            // NOISE AT A FIXED QUANTIZER WEIGHS THE SAME EVERYWHERE, SO THE WINDOWS MUST LAND NEAR THE WHOLE
            long bytes = 0L;
            for (int i = 0; i < count; i++) bytes += Files.size(directory.resolve("segment" + i + ".ts"));
            final long real = bytes * 8L / (seconds * count);
            assertEquals(real, info.video().bitrate(), real / 4.0);
            assertEquals("MPEG2VIDEO", info.video().codec());
            assertEquals(0L, FFProbe.probe(FFSource.open(media, null)).video().bitrate(), "a plain probe invents nothing");
        }

        @Test
        @DisplayName("A probe stopped while it measures throws instead of giving half a measure")
        void aborted(@TempDir final Path directory) throws Exception {
            final int count = 12;
            final StringBuilder playlist = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n");
            final List<Path> segments = Fixtures.transportSegments(directory, 320, 240, FPS, 2, count, 4);
            for (final Path segment: segments) playlist.append("#EXTINF:2.0,\n").append(segment.getFileName()).append('\n');
            final byte[] list = playlist.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.US_ASCII);
            final FFAbort abort = new FFAbort();
            try (final LocalHttp origin = LocalHttp.start("/", exchange -> {
                final String name = exchange.getRequestURI().getPath().substring(1);
                // THE SECOND WINDOW STARTS AT A THIRD OF THE MEDIA, WHICH THE OPEN NEVER READS
                if (name.equals("segment5.ts")) abort.abort();
                LocalHttp.respondRange(exchange, "application/octet-stream", name.endsWith(".m3u8") ? list : Files.readAllBytes(directory.resolve(name)));
            })) {
                assertThrows(IOException.class, () -> FFProbe.probe(origin.uri("/media.m3u8"), new HttpHeaders(), abort));
                assertTrue(abort.aborted(), "the measure reached the segment");
            }
        }

        @Test
        @DisplayName("The bitrates of both tracks account for the file, and a lone track takes the one of the file")
        void accounts(@TempDir final Path directory) throws IOException {
            final Path both = directory.resolve("both.mp4"), picture = directory.resolve("picture.webm");
            Fixtures.clip(both, Muldex.MP4, Codec.H264, Codec.AAC, 160, 120, 30, 3);
            Fixtures.clip(picture, Muldex.WEBM, Codec.VP9, null, 160, 120, 30, 3);
            final MediaInfo info = FFProbe.probe(both.toUri(), new HttpHeaders(), null);
            assertTrue(info.video().bitrate() > 0L && info.audio().bitrate() > 0L, "both state one");
            final long file = Files.size(both) * 8_000L / info.durationMs(), tracks = info.video().bitrate() + info.audio().bitrate();
            assertTrue(tracks <= file * 11 / 10 && tracks >= file / 2, "the tracks add " + tracks + " bps of the file's " + file);
            final MediaInfo silent = FFProbe.probe(picture.toUri(), new HttpHeaders(), null);
            assertNull(silent.audio());
            assertTrue(silent.video().bitrate() > 0L);
        }

        @Test
        @DisplayName("The brand of an M4A counts in either case")
        void brand(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("song.m4a");
            Fixtures.clip(file, Muldex.M4A, null, Codec.AAC, 0, 0, FPS, 1);
            final byte[] bytes = Files.readAllBytes(file);
            assertEquals("M4A ", new String(bytes, 8, 4, StandardCharsets.US_ASCII));
            bytes[8] = 'm';
            bytes[10] = 'a';
            assertEquals(Muldex.M4A, FFProbe.probe(FFSource.open(ByteBuffer.wrap(bytes), null)).muldex());
        }

        @Test
        @DisplayName("A probe of a file gives the recorded bitrates")
        void stated() throws IOException {
            final MediaInfo info = FFProbe.probe(Fixtures.RESOURCES.resolve("recorded/probe.mkv").toUri(), new HttpHeaders(), null);
            assertEquals(new Recorded("ffmpeg.txt").of("probe.mkv"), List.of(info.video().bitrate() + " " + info.audio().bitrate()));
        }
    }
}
