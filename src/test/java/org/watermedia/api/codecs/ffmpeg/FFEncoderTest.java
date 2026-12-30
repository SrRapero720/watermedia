package org.watermedia.api.codecs.ffmpeg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Encoding.Effort;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avcodec.AVCodecContext;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.YuvFrames;
import org.watermedia.tools.Warnings;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link FFEncoder}, read back with {@link FFDecoder}: every codec opens and gives every frame at its time and for its
 * length, colors come back through the matrix, range and depth that were declared, HDR keeps its tags where the codec has the bits,
 * transparency and exact pictures come back or are refused, sound is cut, resampled and filled where it has holes, and every
 * effort opens on every encoder.
 */
@DisplayName("FFEncoder of one track")
public class FFEncoderTest {
    private static final Colorimetry HDR = new Colorimetry(Colorimetry.Matrix.BT2020, false, true, false, Colorimetry.Transfer.PQ, true);
    private static final Colorimetry BT601_FULL = new Colorimetry(Colorimetry.Matrix.BT601, true, true, false, Colorimetry.Transfer.SDR, false);

    @BeforeEach
    void natives() { assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable"); }

    // UTILITY
    private static MediaInfo.Track video(final String codec, final int width, final int height, final float fps, final PixelFormat format, final int bits, final Colorimetry color) {
        return new MediaInfo.Track(0, codec, MediaType.VIDEO, width, height, format, bits, color, false, false, fps, 0, 1, 0, 0, 0L, null, null);
    }

    private static Frame flat(final int width, final int height, final int red, final int green, final int blue, final int alpha, final long timeMs) {
        final ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
        while (pixels.hasRemaining()) pixels.put((byte) blue).put((byte) green).put((byte) red).put((byte) alpha);
        return new Frame(pixels.flip(), width, height, PixelFormat.BGRA, 8, Colorimetry.SRGB, timeMs, 0L);
    }

    private static List<Packet> drain(final FFEncoder encoder) throws IOException {
        final List<Packet> packets = new ArrayList<>();
        for (Packet packet; (packet = encoder.packet()) != null;) packets.add(packet);
        return packets;
    }

    private static List<Frame> decode(final MediaInfo.Track track, final List<Packet> packets) throws IOException {
        final List<Frame> frames = new ArrayList<>();
        try (final FFDecoder decoder = FFDecoder.open(track, FFDecoder.Target.RAM, new Warnings())) {
            for (int i = 0; i <= packets.size(); i++) {
                decoder.packet(i == packets.size() ? null : packets.get(i));
                for (IFrame frame; (frame = decoder.frame()) != null;) frames.add((Frame) frame);
            }
        }
        return frames;
    }

    private static Samples tone(final int rate, final int channels, final int count, final short level, final long timeMs) {
        final ByteBuffer pcm = ByteBuffer.allocate(count * channels * 2).order(ByteOrder.LITTLE_ENDIAN);
        while (pcm.hasRemaining()) pcm.putShort(level);
        return new Samples(pcm.flip(), SampleType.S16, rate, channels, timeMs);
    }

    private static void skipWithout(final String codec) { assumeTrue(FFCodecs.encodes(codec), "No " + codec + " encoder in these natives"); }

    // NESTED TYPES
    @Nested
    @DisplayName("Pictures")
    class Pictures {
        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every codec gives back every frame, at its time and with its color, the last one for one frame of the rate")
        @CsvSource({ "H264, 8, YUV420P", "HEVC, 8, YUV420P", "AV1, 8, YUV420P", "VP9, 8, YUV420P", "VP8, 8, YUV420P", "PRORES, 10, YUV422P" })
        void codecs(final String codec, final int bits, final PixelFormat format) throws IOException {
            skipWithout(codec);
            try (final FFEncoder encoder = new FFEncoder(video(codec, 97, 63, 29.97f, null, 8, Colorimetry.BT709), Encoding.DEFAULT.quality(90), Muldex.MKV)) {
                final MediaInfo.Track track = encoder.track();
                final int width = encoder.encoderName().equals("libkvazaar") ? 104 : 98;
                assertEquals(width, track.width(), "an odd width grows by a pixel, or to the multiple of 8 Kvazaar takes");
                assertEquals(codec.equals("PRORES") ? 63 : 64, track.height(), "an odd height grows where chroma is halved");
                assertEquals(bits, track.bits());
                assertEquals(format, track.format());
                assertEquals(codec.equals("VP8") ? Colorimetry.Matrix.BT601 : Colorimetry.Matrix.BT709, track.color().matrix(), "VP8 is BT.601 by its specification");
                assertTrue(encoder.encoderName().length() > 1);
                final List<Packet> packets = new ArrayList<>();
                for (int i = 0; i < 30; i++) {
                    encoder.frame(flat(97, 63, 200, 40 + i, 90, 255, Frame.NO_TIME));
                    packets.addAll(drain(encoder));
                }
                encoder.frame(null);
                packets.addAll(drain(encoder));
                assertEquals(30, packets.size(), "one packet a frame");
                // 29.97 IS 30000/1001: EXACTLY 3003 TICKS OF THE 90 kHz CLOCK A FRAME
                assertEquals(3_003L * 30, packets.stream().mapToLong(packet -> ((FFPacket) packet).duration()).sum(), "every frame lasts until the next, the last one its rate");
                final List<Frame> frames = decode(track, packets);
                assertEquals(30, frames.size());
                try (final FFResampler resampler = new FFResampler()) {
                    for (int i = 0; i < 30; i++) {
                        assertEquals((long) (i * 1_001_000.0 / 30_000.0), frames.get(i).timeMs(), "frame " + i);
                        final ByteBuffer pixels = resampler.frame(frames.get(i), PixelFormat.RGBA, width, track.height(), ByteBuffer.allocateDirect(width * 64 * 4)).pixels();
                        final int middle = (30 * width + 40) * 4;
                        assertEquals(200, pixels.get(middle) & 0xFF, 6, "red of frame " + i);
                        assertEquals(40 + i, pixels.get(middle + 1) & 0xFF, 6, "green of frame " + i);
                        assertEquals(90, pixels.get(middle + 2) & 0xFF, 6, "blue of frame " + i);
                    }
                }
            }
        }

        @Test
        @DisplayName("Frames with their own times keep them, each lasts until the next and the last one as long as it says")
        void variable() throws IOException {
            skipWithout(Codec.VP9);
            final long[] times = { 0, 40, 500, 510, 2_000 };
            try (final FFEncoder encoder = new FFEncoder(video(Codec.VP9, 64, 64, 25f, null, 8, Colorimetry.BT709), null, Muldex.WEBM)) {
                for (final long time: times) encoder.frame(new Frame(flat(64, 64, 9, 9, 9, 255, 0).pixels(), 64, 64, PixelFormat.BGRA, 8, Colorimetry.SRGB, time, time == 2_000 ? 700 : 0));
                assertThrows(IllegalArgumentException.class, () -> encoder.frame(flat(64, 64, 0, 0, 0, 255, 2_000)), "a time that does not grow is refused");
                encoder.frame(null);
                final List<Packet> packets = drain(encoder);
                assertEquals(times.length, packets.size());
                for (int i = 0; i < times.length; i++) {
                    assertEquals(times[i], packets.get(i).timeMs());
                    assertEquals(i + 1 < times.length ? times[i + 1] - times[i] : 700, packets.get(i).durationMs(), "the length of frame " + i);
                    packets.get(i).close();
                }
                assertThrows(IllegalStateException.class, () -> encoder.frame(flat(64, 64, 0, 0, 0, 255, 9_000)), "a drained encoder takes no more");
                assertThrows(IllegalStateException.class, () -> encoder.samples(tone(48_000, 2, 10, (short) 0, 0)), "nor sound ever");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0} {1}-bit")
        @DisplayName("Pictures of any layout, depth and matrix convert into the declared one")
        @CsvSource({ "YUV420P, 8", "NV12, 8", "YUV444P, 10", "NV12, 16" })
        void matrices(final PixelFormat format, final int bits) throws IOException {
            skipWithout(Codec.VP9);
            // THE SAME YUV CODES IN FULL BT.601 AND DECLARED AS LIMITED BT.709: THE COLOR MUST STAY AND THE CODES CHANGE
            final int unit = 1 << bits - 8, y = 120, cb = 90, cr = 170;
            final ByteBuffer pixels = ByteBuffer.allocateDirect((int) format.frameBytes(64, 64, bits)).order(ByteOrder.LITTLE_ENDIAN);
            for (int p = 0; p < format.planes(); p++) {
                final int count = format.planeWidth(p, 64) * format.planeHeight(p, 64) * format.texelBytes(p, bits) / (bits == 8 ? 1 : 2);
                for (int i = 0; i < count; i++) {
                    final int value = (p == 0 ? y : p == 1 && (format.planes() == 3 || i % 2 == 0) ? cb : cr) * unit;
                    if (bits == 8) pixels.put((byte) value); else pixels.putShort((short) value);
                }
            }
            final int[] expected = YuvFrames.rgb(0.299, 0.114, true, 8, y, cb, cr);
            try (final FFEncoder encoder = new FFEncoder(video(Codec.VP9, 64, 64, 25f, null, 8, Colorimetry.BT709), Encoding.DEFAULT.quality(100), Muldex.WEBM); final FFResampler resampler = new FFResampler()) {
                encoder.frame(new Frame(pixels.flip(), 64, 64, format, bits, BT601_FULL, 0, 0));
                encoder.frame(null);
                final Frame decoded = decode(encoder.track(), drain(encoder)).get(0);
                assertEquals(Colorimetry.BT709, decoded.color());
                final ByteBuffer rgba = resampler.frame(decoded, PixelFormat.RGBA, 64, 64, ByteBuffer.allocateDirect(64 * 64 * 4)).pixels();
                for (int c = 0; c < 3; c++) assertEquals(expected[c], rgba.get(8_000 + c) & 0xFF, 5, "channel " + c);
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Ten bits and HDR come back with their codes and tags, or as 8-bit BT.709 from a codec that cannot carry them")
        @CsvSource({ "HEVC", "AV1", "VP9", "H264", "PRORES" })
        void hdr(final String codec) throws IOException {
            skipWithout(codec);
            // MID GRAY OF 10-BIT PQ: 502 IS (502 - 64) / 876 OF THE SIGNAL
            final ByteBuffer pixels = ByteBuffer.allocateDirect((int) PixelFormat.YUV420P.frameBytes(128, 96, 10)).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; pixels.hasRemaining(); i++) pixels.putShort((short) (i < 128 * 96 ? 502 : 512));
            try (final FFEncoder encoder = new FFEncoder(video(codec, 128, 96, 25f, null, 10, HDR), Encoding.DEFAULT.quality(95), Muldex.MKV)) {
                final boolean deep = encoder.track().bits() == 10;
                assertTrue(deep || encoder.track().bits() == 8);
                if (codec.equals("H264")) assertFalse(deep, "H.264 stays where every device plays it");
                if (codec.equals("AV1") || codec.equals("PRORES")) assertTrue(deep, encoder.encoderName() + " has the bits");
                assertEquals(deep ? HDR : Colorimetry.BT709, encoder.track().color());
                encoder.frame(new Frame(pixels.flip(), 128, 96, PixelFormat.YUV420P, 10, HDR, 0, 0));
                encoder.frame(null);
                final Frame frame = decode(encoder.track(), drain(encoder)).get(0);
                assertEquals(deep ? 10 : 8, frame.bits());
                assertEquals(encoder.track().color(), frame.color(), "the stream itself carries the tags");
                final int luma = deep ? frame.pixels().getShort(6_000) & 0xFFFF : (frame.pixels().get(3_000) & 0xFF) << 2;
                assertEquals(502, luma, 6, "the signal is not tone mapped");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}, in the layout of the source {1}")
        @DisplayName("A lossless encode comes back exact, pixel by pixel")
        @CsvSource({ "VP9, false", "VP9, true", "AV1, true", "HEVC, true" })
        void lossless(final String codec, final boolean yuv) throws IOException {
            skipWithout(codec);
            final PixelFormat format = yuv ? PixelFormat.YUV420P : PixelFormat.BGRA;
            final ByteBuffer pixels = ByteBuffer.allocateDirect((int) format.frameBytes(64, 64, 8));
            for (int i = 0; pixels.hasRemaining(); i++) pixels.put((byte) (!yuv && i % 4 == 3 ? 255 : i * 31 + i / 77));
            final Colorimetry color = yuv ? Colorimetry.BT709 : Colorimetry.SRGB;
            final FFEncoder encoder;
            try {
                encoder = new FFEncoder(video(codec, 64, 64, 25f, yuv ? format : null, 8, color), Encoding.DEFAULT.lossless(true), Muldex.MKV);
            } catch (final UnsupportedFormatException refused) {
                assertTrue(refused.getMessage().contains("lossless"), refused.getMessage());
                assertFalse(codec.equals(Codec.VP9), "VP9 is exact in both");
                return;
            }
            try (encoder) {
                encoder.frame(new Frame(pixels.flip(), 64, 64, format, 8, color, 0, 0));
                encoder.frame(null);
                assertEquals(pixels, decode(encoder.track(), drain(encoder)).get(0).pixels(), encoder.encoderName() + " must be exact");
            }
        }

        @Test
        @DisplayName("Transparency survives in ProRes, and what cannot keep it or be exact is refused")
        void alpha() throws IOException {
            skipWithout(Codec.PRORES);
            final Encoding encoding = Encoding.DEFAULT.alpha(true);
            try (final FFEncoder encoder = new FFEncoder(video(Codec.PRORES, 64, 64, 25f, null, 8, Colorimetry.BT709), encoding, Muldex.MOV)) {
                assertTrue(encoder.track().alpha());
                encoder.frame(flat(64, 64, 200, 100, 50, 128, 0));
                encoder.frame(null);
                final Frame frame = decode(encoder.track(), drain(encoder)).get(0);
                assertEquals(PixelFormat.YUVA444P, frame.format());
                final int max = (1 << frame.bits()) - 1;
                assertEquals(128 / 255.0, (frame.pixels().getShort(3 * 64 * 64 * 2 + 1_000) & 0xFFFF) / (double) max, 0.01, "half transparent");
            }
            if (FFCodecs.encodes(Codec.VP9)) try (final FFEncoder encoder = new FFEncoder(video(Codec.VP9, 64, 64, 25f, null, 8, Colorimetry.BT709), encoding, Muldex.WEBM)) {
                assertEquals(PixelFormat.YUVA420P, encoder.track().format());
            }
            assertThrows(UnsupportedFormatException.class, () -> new FFEncoder(video(Codec.H264, 64, 64, 25f, null, 8, Colorimetry.BT709), encoding, Muldex.MP4));
            assertThrows(UnsupportedFormatException.class, () -> new FFEncoder(video(Codec.VP9, 64, 64, 25f, null, 8, Colorimetry.BT709), encoding, Muldex.MP4), "MP4 has no place for it");
            assertThrows(UnsupportedFormatException.class, () -> new FFEncoder(video(Codec.PRORES, 64, 64, 25f, null, 8, Colorimetry.BT709), Encoding.DEFAULT.lossless(true), Muldex.MOV));
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every effort opens on the first encoder of every codec, with a quality and with a bitrate")
        @EnumSource(Effort.class)
        void efforts(final Effort effort) throws IOException {
            for (final String codec: new String[] { Codec.H264, Codec.HEVC, Codec.AV1, Codec.VP9, Codec.VP8, Codec.PRORES }) {
                if (!FFCodecs.encodes(codec)) continue;
                String preferred = null;
                for (final String name: FFCodecs.names(codec)) if (preferred == null && avcodec.avcodec_find_encoder_by_name(name) != null) preferred = name;
                for (final Encoding encoding: new Encoding[] { Encoding.DEFAULT, Encoding.DEFAULT.bitrate(300_000) })
                    try (final FFEncoder encoder = new FFEncoder(video(codec, 128, 96, 30f, null, 8, Colorimetry.BT709), encoding.effort(effort), Muldex.MKV)) {
                        assertEquals(preferred, encoder.encoderName(), codec + " with " + effort + " must not fall to a slower one");
                    }
            }
        }

        @Test
        @DisplayName("Absurd sizes are refused, and absurd bitrates never turn negative")
        void limits() throws Exception {
            skipWithout(Codec.VP9);
            for (final int[] size: new int[][] { { Integer.MAX_VALUE, 2 }, { 2, Integer.MAX_VALUE }, { 70_000, 16 } })
                assertThrows(IllegalArgumentException.class, () -> new FFEncoder(video(Codec.VP9, size[0], size[1], 25f, null, 8, Colorimetry.BT709), null, Muldex.WEBM));
            final Field field = FFEncoder.class.getDeclaredField("context");
            field.setAccessible(true);
            // HALF AGAIN OVER THIS ONE WRAPS A long
            try (final FFEncoder encoder = new FFEncoder(video(Codec.PRORES, 64, 64, 25f, null, 8, Colorimetry.BT709), Encoding.DEFAULT.bitrate(Long.MAX_VALUE), Muldex.MOV)) {
                final AVCodecContext context = (AVCodecContext) field.get(encoder);
                assertTrue(context.rc_max_rate() > 0L && context.rc_buffer_size() > 0, context.rc_max_rate() + " and " + context.rc_buffer_size());
            }
        }

        @Test
        @DisplayName("Asking for the GPU always gives an encoder, one of the GPU when it takes the picture")
        void hardware() throws IOException {
            skipWithout(Codec.H264);
            for (final Encoding encoding: new Encoding[] { Encoding.DEFAULT.hardware(true), Encoding.DEFAULT.hardware(true).bitrate(2_000_000) })
                try (final FFEncoder encoder = new FFEncoder(video(Codec.H264, 640, 480, 30f, null, 8, Colorimetry.BT709), encoding, Muldex.MP4)) {
                    for (int i = 0; i < 10; i++) encoder.frame(flat(640, 480, 200, 100, 50, 255, Frame.NO_TIME));
                    encoder.frame(null);
                    final List<Frame> frames = decode(encoder.track(), drain(encoder));
                    assertEquals(10, frames.size(), encoder.encoderName());
                    assertEquals(121, frames.get(0).pixels().get(100_000) & 0xFF, 6, "the luma of " + encoder.encoderName());
                }
        }
    }

    @Nested
    @DisplayName("Sound")
    class Sound {
        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Every codec gives one second back from blocks of any size, counted from the time of the first")
        @CsvSource({ "PCM, 44100", "FLAC, 44100", "AAC, 44100", "MP3, 44100", "OPUS, 48000" })
        void codecs(final String codec, final int rate) throws IOException {
            skipWithout(codec);
            try (final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(1, codec, 44_100, 2), null, Muldex.MKV)) {
                assertEquals(rate, encoder.track().sampleRate(), "Opus only knows 48 kHz");
                assertEquals(1, encoder.track().index());
                final List<Packet> packets = new ArrayList<>();
                for (int sent = 0, i = 1; sent < 44_100; i++) {
                    final int count = Math.min(i * 137, 44_100 - sent);
                    encoder.samples(tone(44_100, 2, count, (short) 8_000, sent == 0 ? 2_000 : Frame.NO_TIME));
                    packets.addAll(drain(encoder));
                    sent += count;
                }
                encoder.samples(null);
                packets.addAll(drain(encoder));
                long samples = 0L, firstMs = Frame.NO_TIME;
                try (final FFDecoder decoder = FFDecoder.open(encoder.track())) {
                    for (int i = 0; i <= packets.size(); i++) {
                        decoder.packet(i == packets.size() ? null : packets.get(i));
                        for (Samples block; (block = decoder.samples()) != null; samples += block.count()) if (firstMs == Frame.NO_TIME) firstMs = block.timeMs();
                    }
                }
                assertTrue(samples >= rate && samples <= rate + 3 * 1_152, codec + " gave " + samples + " samples");
                assertEquals(2_000L, firstMs, 60L, "it starts where the first block said, less the priming of the codec");
                assertThrows(IllegalStateException.class, () -> encoder.frame(null), "sound has no frames");
            }
        }

        @Test
        @DisplayName("A hole over two frames turns into silence, a shorter one is rounding, and an input may change midway")
        void holes() throws IOException {
            skipWithout(Codec.PCM);
            try (final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(0, Codec.PCM, 48_000, 1), null, Muldex.MKV)) {
                encoder.samples(tone(48_000, 1, 24_000, (short) 5_000, 0));
                encoder.samples(tone(48_000, 1, 24_000, (short) 5_000, 520));  // 20 ms LATE: 960 SAMPLES, UNDER TWO FRAMES OF 1024
                encoder.samples(tone(24_000, 2, 24_000, (short) 5_000, 2_000)); // A SECOND OF HOLE, AT ANOTHER RATE AND IN STEREO
                encoder.samples(null);
                final ByteBuffer all = ByteBuffer.allocate(48_000 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (final Packet packet: drain(encoder)) try (packet) { all.put(packet.data()); }
                all.flip();
                assertEquals(3 * 48_000, all.remaining() / 2, 100, "one second, one of silence and another");
                assertEquals(5_000, all.getShort(2 * 47_000));
                assertEquals(0, all.getShort(2 * 60_000), "silence");
                assertEquals(0, all.getShort(2 * 95_000), "silence up to the end of the hole");
                assertEquals(5_000, all.getShort(2 * 110_000), 60);
            }
        }

        @Test
        @DisplayName("A hole of over ten minutes is not filled: the sound goes on at its time, and a crafted one neither wraps nor hangs")
        void endlessHole() throws IOException {
            skipWithout(Codec.PCM);
            try (final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(0, Codec.PCM, 8_000, 1), null, Muldex.MKV)) {
                encoder.samples(tone(8_000, 1, 8_000, (short) 5_000, 0));
                for (final long timeMs: new long[] { 3_600_000L * 1_000, Long.MAX_VALUE }) encoder.samples(tone(8_000, 1, 8_000, (short) 5_000, timeMs));
                encoder.samples(null);
                long samples = 0L;
                final List<Packet> packets = drain(encoder);
                for (final Packet packet: packets) samples += packet.data().remaining() / 2;
                assertEquals(24_000L, samples, "only the sound itself");
                assertTrue(packets.stream().anyMatch(packet -> packet.timeMs() >= 3_600_000L * 1_000 && packet.timeMs() < 3_600_000L * 1_000 + 1_000L), "it goes on at its time");
                packets.forEach(Packet::close);
            }
        }

        @Test
        @DisplayName("An abort stops the silence of a long hole")
        void abortedHole() throws IOException {
            skipWithout(Codec.PCM);
            try (final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(0, Codec.PCM, 8_000, 1), null, Muldex.MKV)) {
                encoder.abort = new FFAbort();
                encoder.samples(tone(8_000, 1, 8_000, (short) 5_000, 0));
                encoder.abort.abort();
                encoder.samples(tone(8_000, 1, 8_000, (short) 5_000, 500_000));
                assertTrue(drain(encoder).stream().mapToLong(packet -> packet.data().remaining() / 2).sum() < 20_000L, "nothing is filled");
            }
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("Four channels keep both backs apart, as they come")
        @CsvSource({ "PCM", "FLAC" })
        void quad(final String codec) throws IOException {
            skipWithout(codec);
            final ByteBuffer pcm = ByteBuffer.allocate(4_800 * 8).order(ByteOrder.LITTLE_ENDIAN);
            while (pcm.hasRemaining()) pcm.putShort((short) 1_000).putShort((short) 2_000).putShort((short) 3_000).putShort((short) 4_000);
            try (final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(0, codec, 48_000, 4), null, Muldex.MKV); final FFDecoder decoder = FFDecoder.open(encoder.track())) {
                encoder.samples(new Samples(pcm.flip(), SampleType.S16, 48_000, 4, 0));
                encoder.samples(null);
                for (final Packet packet: drain(encoder)) decoder.packet(packet);
                decoder.packet(null);
                final Samples block = decoder.samples();
                for (int c = 0; c < 4; c++) assertEquals((c + 1) * 1_000, block.pcm().getShort(800 + c * 2), 2, "channel " + c);
            }
        }

        @Test
        @DisplayName("A channel count the codec does not take is refused with the ones it does")
        void channels() {
            skipWithout(Codec.MP3);
            final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new FFEncoder(MediaInfo.Track.audio(0, Codec.MP3, 48_000, 6), null, Muldex.MKV));
            assertTrue(refused.getMessage().endsWith("MP3 encodes 1, 2 channels, not 6"), refused.getMessage());
        }

        @Test
        @DisplayName("A closed encoder refuses to work and closes twice, and one that never drained frees what it holds")
        void close() throws IOException {
            skipWithout(Codec.AAC);
            final FFEncoder encoder = new FFEncoder(MediaInfo.Track.audio(0, Codec.AAC, 48_000, 2), null, Muldex.MP4);
            assertNotNull(encoder.track().config(), "MP4 wants the config apart");
            encoder.samples(tone(48_000, 2, 9_000, (short) 1, 0));
            encoder.close();
            encoder.close();
            assertThrows(IllegalStateException.class, encoder::packet);
            assertNull(encoder.encoderName());
        }
    }
}
