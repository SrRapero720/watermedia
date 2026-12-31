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
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.Recorded;
import org.watermedia.tools.Warnings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.watermedia.natives.ffmpeg.global.avutil.AV_CH_LAYOUT_4POINT0;
import static org.watermedia.natives.ffmpeg.global.avutil.AV_HWDEVICE_TYPE_VULKAN;
import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_get_ref_count;
import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_ref;
import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_unref;
import static org.watermedia.natives.ffmpeg.global.avutil.av_hwdevice_ctx_create;

/**
 * Verifies {@link FFDecoder}: the recorded pixels and samples of every codec, every delayed frame after a drain,
 * packets fed at once, damaged ones that cost only their frames and leave a warning, the floor of a seek, layouts of more than 8
 * bits, gray and without a PixelFormat, tracks made by hand, the channel order of four channels, and pictures kept where they were
 * decoded, by a GPU or not.
 */
@DisplayName("FFDecoder over packets")
public class FFDecoderTest {
    private static final long TIMEOUT_MS = 15_000L;
    private static final int FPS = 30;
    private static final Path RECORDINGS = Fixtures.RESOURCES.resolve("recorded");

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    private static FFDemuxer open(final Path file) throws IOException { return new FFDemuxer(FFSource.open(file, null)); }

    private static List<Packet> packets(final Path file, final boolean sound) throws IOException {
        final List<Packet> packets = new ArrayList<>();
        try (final FFDemuxer demuxer = open(file)) {
            demuxer.select(sound ? demuxer.info().audio() : demuxer.info().video());
            for (Packet packet; (packet = demuxer.packet()) != null;) packets.add(packet);
        }
        return packets;
    }

    private static List<Frame> frames(final Path file) throws IOException {
        final List<Frame> frames = new ArrayList<>();
        try (final FFDemuxer demuxer = open(file)) { for (Frame frame; (frame = demuxer.frame()) != null;) frames.add(frame); }
        return frames;
    }

    private static byte[] bytes(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.remaining()];
        buffer.duplicate().get(bytes);
        return bytes;
    }

    // Y4M: A TEXT HEADER AND RAW PLANES, WHICH GIVES ANY LAYOUT WITHOUT AN ENCODER
    private static Path y4m(final Path file, final String layout, final int width, final int height, final byte[] picture) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("YUV4MPEG2 W" + width + " H" + height + " F25:1 Ip A1:1 C" + layout + "\n").getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < 3; i++) {
            out.write("FRAME\n".getBytes(StandardCharsets.US_ASCII));
            out.write(picture);
        }
        return Files.write(file, out.toByteArray());
    }

    // READS EVERY SAMPLE OF THE MAIN SOUND, WHOSE BLOCKS MUST FOLLOW EACH OTHER
    private static ByteBuffer sound(final Path file, final SampleType type) throws IOException {
        final ByteArrayOutputStream found = new ByteArrayOutputStream();
        long nextMs = Frame.NO_TIME;
        try (final FFDemuxer demuxer = open(file)) {
            for (Samples block; (block = demuxer.samples()) != null;) {
                assertEquals(type, block.type());
                assertEquals(2, block.channels());
                assertEquals(48_000, block.sampleRate());
                if (nextMs != Frame.NO_TIME) assertEquals(nextMs, block.timeMs(), 2L, "blocks follow each other");
                nextMs = block.timeMs() + block.count() * 1_000L / 48_000;
                found.write(bytes(block.pcm()));
            }
        }
        return ByteBuffer.wrap(found.toByteArray()).order(ByteOrder.nativeOrder());
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Same as recorded")
    class Same {
        private static final Recorded RECORDED = new Recorded("ffmpeg.txt");

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every picture has the recorded pixels, one frame after another")
        @CsvSource({ "picture-h264.m4v, YUV420P, 8", "picture-vp9.webm, YUV420P, 8", "picture-vp8.webm, YUV420P, 8", "picture-av1.mkv, YUV420P, 8", "picture-prores.mov, YUV422P, 10" })
        void pictures(final String name, final PixelFormat format, final int bits) throws IOException {
            // 178x130, A SIZE THAT IS NO MULTIPLE OF A STRIDE, SO A WRONG ONE SHOWS
            final List<Frame> frames = frames(RECORDINGS.resolve(name));
            final List<String> found = new ArrayList<>();
            for (int i = 0; i < frames.size(); i++) {
                final Frame frame = frames.get(i);
                assertEquals(format, frame.format());
                assertEquals(bits, frame.bits());
                assertEquals(i * 100L, frame.timeMs(), 1L, "frame " + i);
                assertEquals(100L, frame.durationMs(), 1L);
                found.add(frame.pixels().remaining() + " bytes " + Recorded.hash(frame.pixels()));
            }
            RECORDED.same(name, found);
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Lossy sound has the recorded samples, within the rounding of another processor")
        @ValueSource(strings = { "sound-aac.m4a", "sound-opus.webm", "sound-mp3.mp3" })
        void lossy(final String name) throws IOException {
            final List<String> recorded = RECORDED.of(name);
            final FloatBuffer samples = sound(RECORDINGS.resolve(name), SampleType.FLT).asFloatBuffer();
            assertEquals(recorded.get(0), samples.remaining() / 2 + " samples");
            // BOTH CHANNELS OF ONE SAMPLE IN 96, IN TEN THOUSANDTHS
            final String[] kept = recorded.get(1).split(" ");
            for (int i = 0; i < kept.length; i++)
                assertEquals(Integer.parseInt(kept[i]), samples.get(i / 2 * 192 + i % 2) * 10_000f, 3f, "sample " + i / 2 * 96 + " of channel " + i % 2);
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Lossless sound gives back the samples that went in")
        @ValueSource(strings = { Codec.FLAC, Codec.PCM })
        void lossless(final String codec, @TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("song.bin");
            Fixtures.clip(file, codec.equals(Codec.FLAC) ? Muldex.OGG : Muldex.MOV, null, codec, 0, 0, FPS, 2);
            assertEquals(Fixtures.sine(0, 96_000), sound(file, SampleType.S16));
        }
    }

    @Nested
    @DisplayName("Packets")
    class Packets {
        @Test
        @DisplayName("Every packet fed at once, before anything is read, and a drain behind them give every frame in order")
        void allAtOnce() throws IOException {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 60);
            try (final FFDecoder decoder = FFDecoder.open(packets.get(0).track())) {
                for (final Packet packet: packets) {
                    decoder.packet(packet);
                    assertThrows(IllegalStateException.class, packet::data, "a fed packet is the decoder's");
                }
                decoder.packet(null);
                assertThrows(IllegalStateException.class, () -> decoder.packet(new Packet(packets.get(0).track(), ByteBuffer.allocate(4), 0, 0, true)), "nothing goes behind a drain");
                long last = -1L;
                int count = 0;
                for (IFrame frame; (frame = decoder.frame()) != null; count++) {
                    assertTrue(frame.timeMs() > last, frame.timeMs() + " after " + last);
                    last = frame.timeMs();
                }
                assertEquals(60, count);
                assertTrue(decoder.ended());
                assertNull(decoder.frame(), "the end stays the end");
                assertThrows(IllegalStateException.class, decoder::samples, "a picture has no samples");
            }
        }

        @Test
        @DisplayName("Damaged packets cost only their frames and leave one warning")
        void damaged() throws IOException {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 120);
            final Warnings warnings = new Warnings();
            int count = 0;
            try (final FFDecoder decoder = FFDecoder.open(packets.get(0).track(), FFDecoder.Target.RAM, warnings)) {
                for (int i = 0; i <= packets.size(); i++) {
                    if (i < packets.size() && i % 10 == 5) {
                        final Packet whole = packets.get(i);
                        final byte[] garbage = new byte[whole.data().remaining()];
                        Arrays.fill(garbage, (byte) 0x5A);
                        decoder.packet(new Packet(whole.track(), ByteBuffer.wrap(garbage), whole.timeMs(), whole.decodeMs(), whole.durationMs(), false));
                        whole.close();
                    } else decoder.packet(i == packets.size() ? null : packets.get(i));
                    while (decoder.frame() != null) count++;
                }
            }
            assertTrue(count >= 100, "the rest must decode, frames: " + count);
            assertEquals(1, warnings.view().size(), "one warning: " + warnings.view());
            assertEquals(WaterMedia.WARN_DECODER_DAMAGED, warnings.view().get(0).code());
        }

        @Test
        @DisplayName("A flush drops what the codec holds and takes packets again after a drain")
        void flush() throws IOException {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false);
            final List<Packet> again = packets(Fixtures.MP4_H264, false);
            try (final FFDecoder decoder = FFDecoder.open(packets.get(0).track())) {
                for (int i = 0; i < 10; i++) decoder.packet(packets.get(i));
                decoder.packet(null);
                assertNotNull(decoder.frame());
                decoder.flush();
                assertNull(decoder.frame(), "nothing is left");
                for (int i = 0; i < 10; i++) decoder.packet(again.get(i));
                decoder.packet(null);
                assertEquals(0L, decoder.frame().timeMs(), 40L, "it starts over");
            } finally {
                packets.forEach(Packet::close);
                again.forEach(Packet::close);
            }
        }

        @Test
        @DisplayName("A floor drops what ends before it, and lasts until the flush")
        void floor() throws IOException {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false);
            try (final FFDecoder decoder = FFDecoder.open(packets.get(0).track())) {
                decoder.floor(3_000L);
                IFrame first = null;
                for (int i = 0; first == null; i++) {
                    decoder.packet(packets.get(i));
                    first = decoder.frame();
                }
                assertTrue(first.timeMs() + first.durationMs() + 1L >= 3_000L && first.timeMs() <= 3_000L, "the first one covers the floor: " + first.timeMs());
            } finally {
                packets.forEach(Packet::close);
            }
        }

        @Test
        @DisplayName("Packets without timestamps get theirs from the rate, and a closed decoder refuses to work")
        void untimed(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("clip.mp4");
            Fixtures.clip(file, Muldex.MOV, Codec.PRORES, null, 64, 64, 25, 1);
            final List<Packet> packets = packets(file, false);
            final FFDecoder decoder = FFDecoder.open(packets.get(0).track());
            for (final Packet packet: packets) {
                final ByteBuffer copy = ByteBuffer.wrap(bytes(packet.data()));
                packet.close();
                decoder.packet(new Packet(packet.track(), copy, Frame.NO_TIME, 0L, packet.key()));
            }
            decoder.packet(null);
            for (int i = 0; i < 25; i++) assertEquals(i * 40L, decoder.frame().timeMs(), "frame " + i);
            decoder.close();
            decoder.close();
            assertThrows(IllegalStateException.class, decoder::frame);
            final Packet late = new Packet(decoder.track(), ByteBuffer.allocate(1), 0, 0, true);
            assertThrows(IllegalStateException.class, () -> decoder.packet(late));
        }

        @Test
        @DisplayName("A track made by hand decodes from its config, and one that lacks something says what")
        void byHand(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("song.m4a");
            Fixtures.clip(file, Muldex.M4A, null, Codec.AAC, 0, 0, FPS, 1);
            final List<Packet> packets = packets(file, true);
            final MediaInfo.Track own = packets.get(0).track();
            final MediaInfo.Track plain = new MediaInfo.Track(0, Codec.AAC, own.kind(), 0, 0, null, 0, null, false, false, 0f, 0, 0, 48_000, 2, 0L, null, own.config());
            int samples = 0;
            try (final Decoder decoder = FFDecoder.open(plain)) {
                for (final Packet packet: packets) {
                    decoder.packet(new Packet(plain, ByteBuffer.wrap(bytes(packet.data())), packet.timeMs(), packet.durationMs(), true));
                    packet.close();
                    for (Samples block; (block = decoder.samples()) != null;) samples += block.count();
                }
            }
            assertTrue(samples >= 47_000, "samples: " + samples);
            assertTrue(assertThrows(IllegalArgumentException.class, () -> FFDecoder.open(MediaInfo.Track.audio(0, Codec.AAC, 48_000, 2))).getMessage().contains("config"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> FFDecoder.open(MediaInfo.Track.audio(0, Codec.PCM, 48_000, 2))).getMessage().contains("sample type"));
        }
    }

    @Nested
    @DisplayName("Layouts")
    class Layouts {
        @Test
        @DisplayName("A gray picture stays gray and spans every code")
        void gray(@TempDir final Path directory) throws IOException {
            final byte[] picture = Fixtures.readAll(Fixtures.JPEG_GRAY);
            final Path file = Files.write(directory.resolve("gray.mjpeg"), ByteBuffer.allocate(picture.length * 3).put(picture).put(picture).put(picture).array());
            final List<Frame> frames = frames(file);
            assertEquals(3, frames.size());
            assertEquals(PixelFormat.GRAY, frames.get(0).format());
            assertEquals(8, frames.get(0).bits());
            assertTrue(frames.get(0).color().full());
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Raw layouts keep their planes and depth, and the ones without a PixelFormat come as BGRA, or 16-bit RGBA when they are deep")
        @CsvSource({ "420p10, YUV420P, 10, 6144", "444p12, YUV444P, 12, 12288", "mono16, GRAY, 16, 4096", "411, BGRA, 8, 3072", "420p14, RGBA, 16, 6144" })
        void raw(final String layout, final PixelFormat format, final int bits, final int size, @TempDir final Path directory) throws IOException {
            // MID GRAY EVERYWHERE: HALF OF EVERY SAMPLE, WHICH IS ALSO NO CHROMA
            final int depth = layout.equals("411") ? 8 : layout.equals("mono16") ? 16 : Integer.parseInt(layout.substring(layout.indexOf('p') + 1));
            final ByteBuffer picture = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
            while (picture.hasRemaining()) if (depth == 8) picture.put((byte) 128); else picture.putShort((short) (1 << depth - 1));
            final List<Frame> frames = frames(y4m(directory.resolve("raw.y4m"), layout, 64, 32, picture.array()));
            assertEquals(3, frames.size());
            final Frame frame = frames.get(0);
            assertEquals(format, frame.format());
            assertEquals(bits, frame.bits());
            final ByteBuffer pixels = frame.pixels();
            if (format == PixelFormat.BGRA || format == PixelFormat.RGBA) {
                assertEquals(Colorimetry.SRGB, frame.color());
                // LIMITED RANGE: 128 IS (128 - 16) / 219 OF WHITE
                for (int c = 0; c < 3; c++) assertEquals(0.511, bits == 8 ? (pixels.get(c) & 0xFF) / 255.0 : (pixels.getShort(c * 2) & 0xFFFF) / 65_535.0, 0.01, "channel " + c);
                assertEquals(1.0, bits == 8 ? (pixels.get(3) & 0xFF) / 255.0 : (pixels.getShort(6) & 0xFFFF) / 65_535.0, 0.001, "opaque");
            } else assertArrayEquals(picture.array(), bytes(pixels), "the planes as they were");
        }

        @Test
        @DisplayName("Sound under the rates Samples takes comes at the lowest one, whole and from its start")
        void slowSound(@TempDir final Path directory) throws IOException {
            final Path file = directory.resolve("slow.wav");
            Fixtures.wav(file, 2_000, 1, Fixtures.tone((short) 5_000, 4_000));
            long count = 0L;
            try (final FFDemuxer demuxer = open(file)) {
                for (Samples block; (block = demuxer.samples()) != null; count += block.count()) {
                    assertEquals(4_000, block.sampleRate());
                    assertEquals(count * 1_000L / 4_000, block.timeMs(), 1L, "blocks follow each other from zero");
                }
            }
            assertEquals(8_000, count, 2, "two seconds stay two seconds");
        }

        @Test
        @DisplayName("Four channels come in OpenAL's quad order, so a 4.0 center plays from the front")
        void quad(@TempDir final Path directory) throws IOException {
            final ByteBuffer pcm = ByteBuffer.allocate(8_000 * 8).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 8_000; i++) pcm.putShort((short) 0).putShort((short) 0).putShort((short) 7_000).putShort((short) 0);
            final Path file = directory.resolve("center.wav");
            Fixtures.wav(file, 8_000, 4, AV_CH_LAYOUT_4POINT0, pcm.array());
            try (final FFDemuxer demuxer = open(file)) {
                final Samples block = demuxer.samples();
                assertEquals(4, block.channels());
                assertTrue(block.pcm().getShort(0) > 0 && block.pcm().getShort(2) > 0, "the center reaches the front pair");
                assertEquals(0, block.pcm().getShort(4), "nothing plays from the back left");
                assertEquals(0, block.pcm().getShort(6), "nothing plays from the back right");
            }
        }
    }

    @Nested
    @DisplayName("Targets")
    class Targets {
        @ParameterizedTest(name = "{displayName}: hardware {0}")
        @DisplayName("Pictures stay where they were decoded, outlive the decoder and download into the pixels of the packed route")
        @CsvSource({ "false", "true" })
        void virtual(final boolean hardware) throws IOException {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 30);
            final List<Frame> expected = new ArrayList<>();
            try (final FFDemuxer demuxer = open(Fixtures.MP4_H264)) { for (int i = 0; i < 20; i++) expected.add(demuxer.frame()); }
            final List<VirtualFrame> kept = new ArrayList<>();
            final FFDecoder decoder = FFDecoder.open(packets.get(0).track(), new FFDecoder.Target(true, hardware, 1, null), new Warnings());
            for (final Packet packet: packets) decoder.packet(packet);
            decoder.packet(null);
            for (IFrame frame; (frame = decoder.frame()) != null;) kept.add((VirtualFrame) frame);
            decoder.close();
            assertEquals(30, kept.size());
            for (int i = 0; i < 20; i++) try (final VirtualFrame frame = kept.get(i)) {
                final Frame ram = frame.download();
                assertEquals(expected.get(i).timeMs(), ram.timeMs());
                assertEquals(expected.get(i).color(), ram.color());
                // A GPU GIVES THE SAME LUMA WITH ITS CHROMA INTERLEAVED
                final int luma = ram.width() * ram.height();
                assertEquals(expected.get(i).pixels().slice(0, luma), ram.pixels().slice(0, luma), "the luma of frame " + i);
                if (frame instanceof final FFFrame planes) assertTrue(planes.stride(0) >= ram.width() && planes.address(0) != 0L);
            }
            kept.forEach(VirtualFrame::close);
            assertThrows(IllegalStateException.class, () -> kept.get(0).download(), "a closed one gives nothing");
        }

        @Test
        @DisplayName("Every pool of a Vulkan device has a number of its own, kept over a seek, and the decoder lets a pool go with the next one or its end")
        void pools(@TempDir final Path directory) throws IOException {
            final AVBufferRef device = new AVBufferRef();
            assumeTrue(CodecsAPI.vulkanDecode() && av_hwdevice_ctx_create(device, AV_HWDEVICE_TYPE_VULKAN, (String) null, null, 0) >= 0, "No Vulkan device");
            // ONE STREAM WHOSE PICTURE GROWS HALFWAY
            final ByteArrayOutputStream joined = new ByteArrayOutputStream();
            for (final int scale: new int[] { 1, 2 }) {
                final Path clip = directory.resolve(scale + ".mp4"), part = directory.resolve(scale + ".ts");
                Fixtures.clip(clip, Muldex.MP4, Codec.H264, null, 320 * scale, 180 * scale, 25, 1);
                FFDemuxerTest.late(clip, part, "mpegts", (scale - 1) * 1_000L);
                joined.write(Files.readAllBytes(part));
            }
            final Path file = Files.write(directory.resolve("grows.ts"), joined.toByteArray());
            final Set<Long> ids = new HashSet<>();
            final List<AVBufferRef> pools = new ArrayList<>();
            try {
                for (int round = 1; round <= 3; round++) {
                    try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null));
                         final FFDecoder decoder = demuxer.decoder(demuxer.info().video(), new FFDecoder.Target(true, true, 0, codec -> new FFDecoder.Device(av_buffer_ref(device), false)))) {
                        assumeTrue(decoder.vulkan(), "The device does not decode H.264");
                        long small = 0L, large = 0L;
                        for (int pass = 0; pass < 2; pass++) {
                            boolean more = true;
                            while (more) {
                                final IFrame next = decoder.frame();
                                if (next == null) {
                                    more = !decoder.ended();
                                    if (more) decoder.packet(demuxer.packet());
                                    continue;
                                }
                                try (final VkFrame frame = (VkFrame) next; final VkFrame twice = frame.retain()) {
                                    assertEquals(frame.poolId(), twice.poolId());
                                    final long known = frame.width() == 320 ? small : large;
                                    if (known != 0L) assertEquals(known, frame.poolId(), "a pool keeps its number");
                                    if (known == 0L) assertTrue(ids.add(frame.poolId()), "a new pool never gets the number of another");
                                    if (known == 0L) pools.add(frame.retainPool());
                                    if (frame.width() == 320) small = frame.poolId();
                                    else large = frame.poolId();
                                }
                                if (large != 0L && pass == 0) {
                                    assertEquals(1, av_buffer_get_ref_count(pools.get(pools.size() - 2)), "nobody holds the pool of the size before");
                                    // THE SEEK STAYS IN THE LARGE PART, SO IN ITS POOL
                                    more = false;
                                }
                            }
                            if (pass > 0) break;
                            decoder.flush();
                            assertTrue(demuxer.seek(1_500));
                            small = -1L;
                        }
                    }
                    assertEquals(2 * round, ids.size(), "two pools each time the source opens");
                    assertEquals(1, av_buffer_get_ref_count(pools.get(pools.size() - 1)), "a closed decoder holds no pool");
                }
            } finally {
                for (final AVBufferRef pool: pools) av_buffer_unref(pool);
                av_buffer_unref(device);
            }
        }

        @ParameterizedTest(name = "{displayName}: libplacebo {0}")
        @DisplayName("On a Vulkan device the pictures stay in its images, are retained apart from the decoder and come down whole")
        @CsvSource({ "false", "true" })
        void vulkan(final boolean filters) throws IOException {
            final AVBufferRef device = new AVBufferRef();
            assumeTrue(CodecsAPI.vulkanDecode() && av_hwdevice_ctx_create(device, AV_HWDEVICE_TYPE_VULKAN, (String) null, null, 0) >= 0, "No Vulkan device");
            final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 30);
            final List<Frame> expected = new ArrayList<>();
            try (final FFDecoder software = FFDecoder.open(packets.get(0).track())) {
                for (final Packet packet: packets(Fixtures.MP4_H264, false).subList(0, 30)) software.packet(packet);
                software.packet(null);
                for (IFrame frame; (frame = software.frame()) != null;) expected.add((Frame) frame);
            }
            final FFDecoder decoder = FFDecoder.open(packets.get(0).track(), new FFDecoder.Target(true, true, 0, codec -> new FFDecoder.Device(device, filters)), new Warnings());
            VkFrame last = null;
            int count = 0;
            try (decoder) {
                assumeTrue(decoder.vulkan(), "The device does not decode H.264");
                assertEquals(filters, decoder.filters());
                for (int i = 0; i <= packets.size(); i++) {
                    decoder.packet(i == packets.size() ? null : packets.get(i));
                    for (IFrame next; (next = decoder.frame()) != null; count++) try (final VkFrame frame = (VkFrame) next) {
                        final Frame same = expected.get(count);
                        assertEquals(same.timeMs(), frame.timeMs(), 1L, "frame " + count);
                        assertEquals(same.width() + "x" + same.height(), frame.width() + "x" + frame.height());
                        assertTrue(frame.codedWidth() >= frame.width() + frame.cropLeft() && frame.codedHeight() >= frame.height() + frame.cropTop());
                        assertTrue(frame.images() >= 1 && frame.device() != 0L && frame.poolId() != 0L);
                        // A GPU THAT REFUSES THE GRAPH ITS MEMORY LEAVES EVERY FRAME AS IT WAS DECODED
                        final boolean filtered = decoder.filters();
                        assertEquals(filtered ? PixelFormat.RGBA : PixelFormat.NV12, frame.format());
                        assertEquals(filtered ? Colorimetry.SRGB : same.color(), frame.color());
                        // WHAT AN ENGINE WRITES BACK IS WHAT THE DECODER READS NEXT
                        frame.lock();
                        try { for (int n = 0; n < frame.images(); n++) frame.update(n, frame.image().sem_value(n), frame.image().layout(n), frame.image().access(n), frame.image().queue_family(n)); }
                        finally { frame.unlock(); }
                        if (last != null) last.close();
                        last = frame.retain();
                    }
                }
            } finally {
                packets.forEach(Packet::close);
            }
            assertEquals(30, count, "every frame, the delayed ones included");
            final VkFrame closed = last.retain();
            closed.close();
            closed.close();
            assertThrows(IllegalStateException.class, closed::codedWidth);
            assertThrows(IllegalStateException.class, closed::images);
            assertThrows(IllegalStateException.class, closed::poolId);
            assertThrows(IllegalStateException.class, closed::fetch);
            assertThrows(IllegalStateException.class, closed::lock);
            assertThrows(IllegalStateException.class, closed::unlock);
            try (final VkFrame kept = last) {
                final Frame ram = kept.download();
                final int luma = ram.width() * ram.height();
                if (kept.format() == PixelFormat.NV12) assertEquals(expected.get(29).pixels().slice(0, luma), ram.pixels().slice(0, luma), "the luma of the last frame, after the decoder closed");
                else assertEquals(255, ram.pixels().get(3) & 0xFF, "opaque RGBA");
            }
            // THE LAST REFERENCE TOOK THE POOL WITH IT
            assertThrows(IllegalStateException.class, last::lock);
            assertThrows(IllegalStateException.class, last::unlock);
        }

        @Test
        @DisplayName("Closing a picture waits for the thread that reads it, so its memory is never freed under a copy nor twice")
        void closedWhileRead() throws Exception {
            final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 10);
            try (final FFDecoder decoder = FFDecoder.open(packets.get(0).track(), new FFDecoder.Target(true, false, 1, null), new Warnings())) {
                for (final Packet packet: packets) decoder.packet(packet);
                decoder.packet(null);
                final VirtualFrame frame = (VirtualFrame) decoder.frame();
                final Thread closing = new Thread(frame::close);
                // EVERY READ OF A PICTURE HOLDS ITS MONITOR
                synchronized (frame) {
                    closing.start();
                    assertTrue(PlayerWait.awaitCondition(() -> closing.getState() == Thread.State.BLOCKED || !closing.isAlive(), TIMEOUT_MS));
                    assertTrue(closing.isAlive(), "the close must wait");
                    assertNotNull(frame.download());
                }
                closing.join(TIMEOUT_MS);
                assertThrows(IllegalStateException.class, frame::download);
            }
        }

        @Test
        @DisplayName("Closing from another thread waits for the call in progress")
        void closeFromAnotherThread() throws Exception {
            for (int round = 0; round < 20; round++) {
                final List<Packet> packets = packets(Fixtures.MP4_H264, false).subList(0, 40);
                final FFDecoder decoder = FFDecoder.open(packets.get(0).track());
                final CountDownLatch working = new CountDownLatch(1);
                final Throwable[] failure = new Throwable[1];
                final Thread thread = new Thread(() -> {
                    try {
                        for (final Packet packet: packets) {
                            decoder.packet(packet);
                            decoder.frame();
                            working.countDown();
                        }
                    } catch (final IllegalStateException closed) {
                        // THE CLOSE CAME FIRST
                    } catch (final Throwable e) { failure[0] = e; }
                });
                thread.start();
                assertTrue(working.await(TIMEOUT_MS, TimeUnit.MILLISECONDS));
                decoder.close();
                thread.join(TIMEOUT_MS);
                assertFalse(thread.isAlive());
                assertNull(failure[0]);
                packets.forEach(Packet::close);
            }
        }
    }

}
