package org.watermedia.api.codecs.ffmpeg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.AudioCodec;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Container;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.VideoCodec;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.codecs.decoders.FFDecoder.AudioChoice;
import org.watermedia.api.codecs.decoders.FrameQueue;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.Warnings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
import static org.watermedia.natives.ffmpeg.global.avutil.av_hwdevice_ctx_create;

/**
 * Verifies {@link FFDecoder}: the pixels and the samples of the decoder the players use today, every delayed frame after a drain,
 * packets fed at once, damaged ones that cost only their frames and leave a warning, the floor of a seek, layouts of more than 8
 * bits, gray and without a PixelFormat, tracks made by hand, the channel order of four channels, and pictures kept where they were
 * decoded, by a GPU or not.
 */
@DisplayName("FFDecoder over packets")
public class FFDecoderTest {
    private static final long TIMEOUT_MS = 15_000L;
    private static final int FPS = 30;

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

    // THE DECODER OF TODAY'S PLAYERS IN SOFTWARE: ITS PLANES PACKED, OR ITS SOUND AS THE FLOATS OR SHORTS IT CAME IN
    private static List<byte[]> today(final Path file, final boolean sound, final SampleType type, final int channels) throws Exception {
        final boolean hardware = WaterMediaConfig.codecs.ffmpeg.hardwareAccel;
        WaterMediaConfig.codecs.ffmpeg.hardwareAccel = false;
        final Recorder host = new Recorder(type, channels);
        final var decoder = new org.watermedia.api.codecs.decoders.FFDecoder("FFThread-Today", file.toUri(), new HttpHeaders(), !sound,
                sound ? new AudioChoice(List.of(), AudioChoice.AUTO, -1, null) : null, host);
        final List<byte[]> blocks = new ArrayList<>();
        try {
            decoder.start();
            assertTrue(host.opened.await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "today's decoder must open");
            final FrameQueue queue = sound ? decoder.audioFrames() : decoder.videoFrames();
            while (PlayerWait.awaitCondition(() -> queue.peek() != null || decoder.ended(), TIMEOUT_MS) && queue.peek() != null) {
                final AVFrame frame = queue.peek().frame;
                if (sound) {
                    final byte[] pcm = new byte[frame.nb_samples() * channels * type.bytes()];
                    frame.data(0).get(pcm);
                    blocks.add(pcm);
                } else {
                    final FFTool.Pixels pixels = FFTool.pixels(frame.format());
                    final ByteBuffer packed = ByteBuffer.allocate((int) pixels.format().frameBytes(frame.width(), frame.height(), pixels.bits()));
                    FFFrame.pack(frame, pixels.format(), pixels.bits(), packed);
                    blocks.add(packed.array());
                }
                queue.next();
            }
        } finally {
            decoder.close();
            WaterMediaConfig.codecs.ffmpeg.hardwareAccel = hardware;
        }
        return blocks;
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Same as today")
    class Today {
        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every picture has the pixels the players' decoder gives, one frame after another")
        @CsvSource({ "MP4, H264, YUV420P, 8", "WEBM, VP9, YUV420P, 8", "WEBM, VP8, YUV420P, 8", "MKV, AV1, YUV420P, 8", "MOV, PRORES, YUV422P, 10" })
        void pictures(final Container container, final VideoCodec codec, final PixelFormat format, final int bits, @TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("clip.bin");
            // AN ODD SIZE WHERE THE CODEC TAKES IT, SO A WRONG STRIDE SHOWS
            Fixtures.clip(file, container, codec, null, 178, 130, FPS, 1);
            final List<byte[]> expected = today(file, false, SampleType.S16, 2);
            final List<Frame> frames = frames(file);
            assertEquals(FPS, frames.size(), "every frame, the delayed ones included");
            assertEquals(expected.size(), frames.size());
            for (int i = 0; i < frames.size(); i++) {
                final Frame frame = frames.get(i);
                assertEquals(format, frame.format());
                assertEquals(bits, frame.bits());
                assertEquals(i * 1_000L / FPS, frame.timeMs(), 1L, "frame " + i);
                assertEquals(33L, frame.durationMs(), 1L);
                assertArrayEquals(expected.get(i), bytes(frame.pixels()), "the pixels of frame " + i);
            }
        }

        @ParameterizedTest(name = "{displayName}: {1}")
        @DisplayName("Every block of sound has the samples the players' decoder gives")
        @CsvSource({ "MP4, AAC, FLT", "WEBM, OPUS, FLT", "MP3, MP3, FLT", "OGG, FLAC, S16", "MOV, PCM, S16" })
        void sound(final Container container, final AudioCodec codec, final SampleType type, @TempDir final Path directory) throws Exception {
            final Path file = directory.resolve("song.bin");
            Fixtures.clip(file, container, null, codec, 0, 0, FPS, 2);
            final ByteArrayOutputStream expected = new ByteArrayOutputStream();
            for (final byte[] block: today(file, true, type, 2)) expected.write(block);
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
            assertArrayEquals(expected.toByteArray(), found.toByteArray());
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
            Fixtures.clip(file, Container.MOV, VideoCodec.PRORES, null, 64, 64, 25, 1);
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
            Fixtures.clip(file, Container.M4A, null, AudioCodec.AAC, 0, 0, FPS, 1);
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
            try (final VkFrame kept = last) {
                final Frame ram = kept.download();
                final int luma = ram.width() * ram.height();
                if (kept.format() == PixelFormat.NV12) assertEquals(expected.get(29).pixels().slice(0, luma), ram.pixels().slice(0, luma), "the luma of the last frame, after the decoder closed");
                else assertEquals(255, ram.pixels().get(3) & 0xFF, "opaque RGBA");
            }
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

    // OPENS TODAY'S DECODER WITHOUT A GPU OR A CACHE
    private static final class Recorder implements org.watermedia.api.codecs.decoders.FFDecoder.Host {
        private final CountDownLatch opened = new CountDownLatch(1);
        private final SampleType type;
        private final int channels;

        private Recorder(final SampleType type, final int channels) {
            this.type = type;
            this.channels = channels;
        }

        @Override public Path cached(final URI uri) { return null; }
        @Override public org.watermedia.api.codecs.decoders.FFDecoder.Device vulkan(final int codecId) { return null; }
        @Override public org.watermedia.api.codecs.decoders.FFDecoder.Pcm audio(final SampleType type, final int channels, final int rate) { return new org.watermedia.api.codecs.decoders.FFDecoder.Pcm(this.type, this.channels); }
        @Override public void duration(final long ms) {}
        @Override public void opened(final org.watermedia.api.codecs.decoders.FFDecoder decoder) { this.opened.countDown(); }
        @Override public void failed(final Throwable cause) { this.opened.countDown(); }
    }
}
