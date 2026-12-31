package org.watermedia.api.player;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.ffmpeg.FFDecoder;
import org.watermedia.api.codecs.ffmpeg.FFDemuxer;
import org.watermedia.api.codecs.ffmpeg.FFPacket;
import org.watermedia.api.codecs.ffmpeg.FFSource;
import org.watermedia.api.codecs.ffmpeg.VkFrame;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.test.support.CountedMedia;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.ToyFormat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies that a {@link Pipeline} gives every picture and every sound sample backwards, once and in its place, whatever the source and its groups are like. */
@DisplayName("Pipeline backwards")
@Timeout(60)
public class PipelineReverseTest {

    private static final int WIDTH = 192;
    private static final int HEIGHT = 64;
    private static final int FPS = 25;

    @TempDir
    static Path media;

    // INTERNAL API

    @BeforeAll
    static void boot() {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable, skipping");
    }

    // PICTURES

    @ParameterizedTest(name = "{0}, a keyframe every {1} pictures, {2} B-frames")
    @CsvSource({ "mkv, 12, 2", "mp4, 12, 2", "mkv, 1, 0", "avi, 25, 0", "ts, 30, 2", "mp4, 600, 2" })
    @DisplayName("Every picture comes once, from the last to the first, each until the one before it starts")
    void everyPicture(final String format, final int gop, final int between) throws Exception {
        final int frames = 230;
        final Path file = CountedMedia.video(media.resolve("p" + gop + "." + format), WIDTH, HEIGHT, FPS, frames, gop, between, false);
        try (final Run run = new Run(file, true, false)) {
            run.back(Pipeline.END);
            assertEquals(IntStream.range(0, frames).map(i -> frames - 1 - i).boxed().toList(), run.pictures(WIDTH, HEIGHT));
            assertEquals(0, run.gaps, "a picture lasts until the next one shows");
        }
    }

    @Test
    @DisplayName("A group that does not fit in memory comes in parts, none longer than the limit")
    void longGroup() throws Exception {
        final int frames = 250;
        final int width = 1_280, height = 720;
        final Path file = CountedMedia.video(media.resolve("long.mp4"), width, height, FPS, frames, 600, 2, false);
        final int room = 128 * 1_024 * 1_024 / (width * height * 3 / 2);
        final FramePool pool;
        try (final Run run = new Run(file, true, false)) {
            run.back(Pipeline.END);
            assertEquals(IntStream.range(0, frames).map(i -> frames - 1 - i).boxed().toList(), run.pictures(width, height));
            assertTrue(run.most <= room * 2 + 1, () -> run.most + " pictures were kept at once, " + room * 2 + " fit");
            assertTrue(run.most > room, "the next part decodes while the last one shows");
            assertTrue(run.pipeline.videoDecoded() > frames, "the start of the group decoded more than once");
            pool = run.pool;
        }
        assertEquals(0, pool.used(), "every picture kept was given back");
    }

    @Test
    @DisplayName("Pictures an engine takes in a larger layout keep to the same limit from the first part")
    void largerLayout() throws Exception {
        final int frames = 120, width = 1_280, height = 720;
        final Path file = CountedMedia.video(media.resolve("larger.mp4"), width, height, FPS, frames, 600, 2, false);
        final int room = 128 * 1_024 * 1_024 / (width * height * 4);
        try (final Run run = new Run(file, true, false)) {
            run.expanded = true;
            run.back(Pipeline.END);
            assertEquals(IntStream.range(0, frames).map(i -> frames - 1 - i).boxed().toList(), run.pictures(width, height));
            assertTrue(run.most <= room * 2 + 1, () -> run.most + " pictures were kept at once, " + room * 2 + " fit");
        }
    }

    @Test
    @DisplayName("Pictures without a time come in their order in every part")
    void untimed() throws Exception {
        ToyFormat.register();
        ToyFormat.timeless = true;
        final Path file = ToyFormat.write(media.resolve("untimed.toy"), MediaType.VIDEO, 60, 40);
        try (final Run run = new Run(file, true, false)) {
            run.heavy = 32 * 1_024 * 1_024; // FOUR FIT, OF GROUPS OF TEN
            run.back(Pipeline.END);
            final List<Integer> shown = new ArrayList<>();
            for (int number; (number = run.gray()) >= 0;) shown.add(number);
            assertEquals(IntStream.range(0, 60).map(i -> 59 - i).boxed().toList(), shown);
        } finally {
            ToyFormat.reset();
        }
    }

    @Test
    @DisplayName("Pictures decoded on a Vulkan device leave it at once, so a group longer than its pool comes whole")
    void vulkanTarget() throws Exception {
        final int width = 640, height = 360, frames = 120;
        final AVBufferRef device = new AVBufferRef();
        assumeTrue(CodecsAPI.vulkanDecode() && avutil.av_hwdevice_ctx_create(device, avutil.AV_HWDEVICE_TYPE_VULKAN, (String) null, null, 0) >= 0, "no Vulkan device");
        final Path file = CountedMedia.h264(media.resolve("vulkan.mp4"), width, height, 60, frames);
        try (final Run run = new Run(file, true, false)) {
            run.device = device;
            run.back(Pipeline.END);
            final List<Integer> numbers = run.pictures(width, height);
            assumeTrue(run.pipeline.vulkan(), "the device does not decode H.264");
            assertTrue(run.virtual, "the pictures came from the device");
            assertEquals(IntStream.range(0, frames).map(i -> frames - 1 - i).boxed().toList(), numbers);
        } finally {
            avutil.av_buffer_unref(device);
        }
    }

    @ParameterizedTest(name = "at {0} ms")
    @CsvSource({ "4000, 100", "4039, 100", "3999, 99", "0, 0", "10, 0", "9199, 229" })
    @DisplayName("A seek starts with the picture of its instant and goes on from there")
    void seeks(final long targetMs, final int number) throws Exception {
        final Path file = media.resolve("seek.mp4");
        if (Files.notExists(file)) CountedMedia.video(file, WIDTH, HEIGHT, FPS, 230, 40, 2, false);
        try (final Run run = new Run(file, true, false)) {
            run.back(targetMs);
            assertEquals(IntStream.rangeClosed(0, number).map(i -> number - i).boxed().toList(), run.pictures(WIDTH, HEIGHT));
        }
    }

    @Test
    @DisplayName("What a floor passes is skipped, and behind a clock too fast only the keyframe closest to it shows")
    void floorAndRush() throws Exception {
        final Path file = CountedMedia.video(media.resolve("rush.mp4"), WIDTH, HEIGHT, FPS, 500, 20, 0, false);
        try (final Run run = new Run(file, true, false)) {
            run.back(19_000L);
            assertEquals(475, run.next(WIDTH, HEIGHT));
            run.pipeline.floor(run.generation, -10_000L);
            // A FEW OF THE ONES BEFORE WERE ALREADY QUEUED
            final List<Integer> rest = run.pictures(WIDTH, HEIGHT);
            assertTrue(rest.contains(250) && rest.indexOf(0) == rest.size() - 1, rest::toString);
            assertTrue(rest.stream().filter(number -> number > 250).count() < 225, () -> "nothing was skipped: " + rest);
            assertEquals(rest.stream().sorted(Comparator.reverseOrder()).distinct().toList(), rest, "each one once and in order");
        }
        try (final Run run = new Run(file, true, false)) {
            run.pipeline.rush(3_100L);
            run.generation = run.pipeline.seek(19_000L, true, true);
            run.pipeline.rush(3_100L);
            run.start();
            final List<Integer> shown = run.pictures(WIDTH, HEIGHT);
            assertTrue(shown.contains(77) || shown.contains(60), () -> "the clock is at 77: " + shown);
            assertTrue(shown.size() < 240, () -> "it leapt: " + shown);
        }
    }

    @Test
    @DisplayName("A group the clock jumps over while it decodes is left there, and the pictures go on where the clock is")
    void leavesWhatIsGone() throws Exception {
        ToyFormat.register();
        ToyFormat.reset();
        ToyFormat.decodeMs = 50L;
        final Path file = ToyFormat.write(media.resolve("gone.toy"), MediaType.VIDEO, 200, 40);
        try (final Run run = new Run(file, true, false)) {
            run.back(4_360L); // THE LAST OF THE TEN PICTURES FROM 4 000
            assertTrue(PlayerWait.awaitCondition(() -> ToyFormat.DECODED.get() > 0, 15_000L));
            run.pipeline.floor(run.generation, -1_160L);
            assertEquals(29, run.gray(), "the picture where the clock went");
            assertTrue(ToyFormat.DECODED.get() < 20, () -> ToyFormat.DECODED.get() + " pictures were decoded");
        } finally {
            ToyFormat.reset();
        }
    }

    @Test
    @DisplayName("Behind a clock it cannot keep up with, a part ends where its whole decode still gets first, or nowhere")
    void aimsAheadOfTheClock() {
        // TWO GROUPS OF TEN PICTURES OF 100 ms, KEYFRAMES AT 0 AND 1 000
        final List<Packet> packets = new ArrayList<>();
        for (int i = 0; i < 20; i++) packets.add(new Packet(MediaInfo.Track.video(0, "H264", 16, 16, 10f), ByteBuffer.allocate(1), i * 100L, 100L, i % 10 == 0));
        final long[] times = packets.stream().mapToLong(Packet::timeMs).toArray();
        assertEquals(1_901L, Pipeline.aim(times, packets, 2_000L, 3_100L, 100.0), "the last picture takes 11 packets, which leaves 1 200");
        assertEquals(1_801L, Pipeline.aim(times, packets, 1_900L, 3_100L, 100.0), "never past where the part had to end");
        // AT 1 900 THE PICTURE AT x00 OF THE SECOND GROUP COMES AT 1 900 - 100 * (x + 2)
        assertEquals(1_301L, Pipeline.aim(times, packets, 1_900L, 1_900L, 100.0));
        assertEquals(401L, Pipeline.aim(times, packets, 1_150L, 1_150L, 100.0), "when the second group has no time left the first one does");
        assertEquals(Pipeline.NONE, Pipeline.aim(times, packets, 500L, 500L, 1_000.0), "and the span before when neither does");
    }

    // SOUND

    @ParameterizedTest(name = "WAV at {0} Hz")
    @CsvSource({ "48000", "44100", "22050", "96000" })
    @DisplayName("Every sample of a WAV comes once, from the last to the first")
    void everySample(final int rate) throws Exception {
        final int samples = rate * 11 + 777;
        final Path file = media.resolve(rate + ".wav");
        Fixtures.wav(file, rate, 1, CountedMedia.ramp(0L, samples));
        try (final Run run = new Run(file, false, true)) {
            run.back(Pipeline.END);
            descends(run.sound(), samples);
            assertEquals(0, run.gaps, "a block starts where the one before it ends");
        }
    }

    @Test
    @DisplayName("Stereo keeps each channel in its place")
    void channelsStay() throws Exception {
        final int samples = 48_000 * 5;
        final ByteBuffer pcm = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) pcm.putShort((short) (i & 0x3FFF)).putShort((short) ((i & 0x3FFF) + 0x4000));
        final Path file = media.resolve("stereo.wav");
        Fixtures.wav(file, 48_000, 2, pcm.array());
        try (final Run run = new Run(file, false, true)) {
            run.back(Pipeline.END);
            final short[] heard = run.sound();
            assertEquals(samples * 2, heard.length);
            for (int i = 0; i < samples; i++) {
                assertEquals((short) (samples - 1 - i & 0x3FFF), heard[i * 2], "left at " + i);
                assertEquals((short) ((samples - 1 - i & 0x3FFF) + 0x4000), heard[i * 2 + 1], "right at " + i);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({ "mkv, 12", "mkv, 600", "mov, 40" })
    @DisplayName("The sound of a video comes whole however its groups cut it, and so do its pictures")
    void soundOfAVideo(final String format, final int gop) throws Exception {
        final int frames = 230;
        final Path file = CountedMedia.video(media.resolve("s" + gop + "." + format), WIDTH, HEIGHT, FPS, frames, gop, 2, true);
        try (final Run run = new Run(file, true, true)) {
            run.back(Pipeline.END);
            final List<Integer> pictures = new ArrayList<>();
            final Thread screen = new Thread(() -> pictures.addAll(run.pictures(WIDTH, HEIGHT)));
            screen.start();
            descends(run.sound(), frames * CountedMedia.RATE_HZ / FPS);
            screen.join();
            assertEquals(IntStream.range(0, frames).map(i -> frames - 1 - i).boxed().toList(), pictures);
        }
    }

    @ParameterizedTest(name = "{0} in {1}")
    @CsvSource({ "AAC, MP4", "OPUS, WEBM", "FLAC, MKV" })
    @DisplayName("Compressed sound backwards is the sound forward read from its end, without a click where its parts join")
    void compressedSound(final String codec, final String format) throws Exception {
        final Path file = media.resolve(codec + ".bin");
        Fixtures.clip(file, switch (format) { case "MP4" -> Muldex.MP4; case "WEBM" -> Muldex.WEBM; default -> Muldex.MKV; }, null, codec, 0, 0, FPS, 9);
        final short[] forward;
        try (final Run run = new Run(file, false, true)) {
            run.start();
            forward = run.sound();
        }
        try (final Run run = new Run(file, false, true)) {
            run.back(Pipeline.END);
            final short[] back = run.sound();
            // A SEEK TO 0 LANDS AFTER THE PACKET THAT ONLY PRIMES THE CODEC, SO THE FIRST 60 ms ARE NOT COMPARED
            final int primed = 60 * 48 * 2;
            assertTrue(Math.abs(forward.length - back.length) <= primed, () -> "the same sound, no more and no less: " + back.length + " of " + forward.length);
            int worst = 0;
            for (int i = 0; i < forward.length - primed; i += 2) worst = Math.max(worst, Math.abs(back[i] - forward[forward.length - 2 - i]));
            assertTrue(worst < 400, "the samples differ by " + worst + " of 8191");
        }
    }

    @Test
    @DisplayName("From the first instant until it is read the sound of a video counts as coming, and past where it ends it does not")
    void soundToCome() throws Exception {
        final Path file = CountedMedia.video(media.resolve("come.mkv"), WIDTH, HEIGHT, FPS, 230, 40, 0, true);
        try (final Run run = new Run(file, true, true)) {
            run.back(Pipeline.END);
            while (run.pipeline.audioFrames().empty()) {
                assertTrue(!run.pipeline.audio() || run.pipeline.audioComing() || !run.pipeline.audioFrames().empty(), "nobody waits for a sound that comes");
                assertEquals(null, run.failure);
            }
        }
    }

    @Test
    @DisplayName("Muted sound is not decoded and comes back in the place of the clock")
    void mutedSound() throws Exception {
        final Path file = media.resolve("muted.wav");
        Fixtures.wav(file, 48_000, 1, CountedMedia.ramp(0L, 48_000 * 11));
        try (final Run run = new Run(file, false, true)) {
            run.pipeline.mute(8_000L);
            run.back(10_000L);
            for (long at = 8_000L; at > 3_000L; at -= 100L) {
                run.pipeline.mute(at);
                Thread.sleep(5L);
            }
            assertTrue(run.pipeline.audioFrames().empty(), "nothing decodes while it is muted");
            run.pipeline.mute(Pipeline.NONE);
            final short[] heard = run.sound();
            final int first = heard.length;
            assertTrue(first <= 48_000 * 33 / 10 && first >= 48_000 * 29 / 10, () -> "the sound goes on from 3 s: " + first);
            assertEquals((short) (first - 1), heard[0]);
            descends(heard, first);
        }
    }

    // PACKETS

    @Test
    @DisplayName("Another handle over a packet of FFmpeg reads after the first one closes, and a closed one gives no more")
    void retainedPacket() throws Exception {
        final Path file = CountedMedia.video(media.resolve("retain.mp4"), WIDTH, HEIGHT, FPS, 10, 5, 2, false);
        try (final FFDemuxer demuxer = new FFDemuxer(FFSource.open(file, null))) {
            final FFPacket first = (FFPacket) demuxer.packet();
            final ByteBuffer bytes = ByteBuffer.allocate(first.data().remaining()).put(first.data()).flip();
            final FFPacket second = first.retain();
            first.close();
            assertThrows(IllegalStateException.class, first::retain);
            assertEquals(bytes, second.data());
            assertEquals(first.pts(), second.pts());
            assertEquals(first.dts(), second.dts());
            assertEquals(first.key(), second.key());
            assertNotEquals(0, bytes.remaining());
            second.close();
        }
    }

    // UTILITY

    private static void descends(final short[] heard, final int samples) {
        assertEquals(samples, heard.length, "every sample once");
        for (int i = 0; i < samples; i++) if (heard[i] != (short) (samples - 1 - i)) assertEquals((short) (samples - 1 - i), heard[i], "sample " + i + " of " + samples);
    }

    // NESTED TYPES

    // A PIPELINE AND THE PLAYER THAT DRAINS IT, AS FAST AS IT GIVES
    private static final class Run implements Pipeline.Host, AutoCloseable {
        private final Pipeline pipeline;
        private int generation;
        private int most;
        private FramePool pool;
        private int gaps;
        private boolean expanded; // THE ENGINE TAKES BGRA
        private int heavy;        // BYTES EACH PICTURE TAKES, WHATEVER IT HOLDS
        private AVBufferRef device;
        private volatile boolean virtual;
        private long endMs = Pipeline.NONE;
        private volatile Throwable failure;

        private Run(final Path file, final boolean video, final boolean audio) {
            this.pipeline = new Pipeline("reverse-test", file.toUri(), new HttpHeaders(), video, audio ? new Pipeline.AudioChoice(List.of(), Pipeline.AudioChoice.AUTO, -1, null) : null, this);
        }

        private void start() {
            this.pipeline.start();
        }

        private void back(final long targetMs) {
            this.generation = this.pipeline.seek(targetMs, true, true);
            this.start();
        }

        // THE NUMBER OF THE NEXT PICTURE, OR -1 AT THE END
        private int next(final int width, final int height) {
            while (true) {
                assertEquals(null, this.failure);
                final boolean ended = this.pipeline.ended();
                final FrameQueue.Slot<IFrame> slot = this.pipeline.videoFrames().peek();
                // THE LAST ONE STAYS UNTIL ANOTHER COMES, AS ON A SCREEN
                if (slot == null || !ended && this.pipeline.videoFrames().peekNext() == null) {
                    if (ended && slot == null) return -1;
                    Thread.onSpinWait();
                    continue;
                }
                try {
                    final Frame frame = slot.frame().download();
                    final ByteBuffer luma = frame.pixels().duplicate();
                    final int number = CountedMedia.number(luma.limit(luma.position() + width * height), width, height);
                    if (this.endMs != Pipeline.NONE && this.endMs != slot.ptsMs()) this.gaps++;
                    this.endMs = slot.ptsMs() + slot.durationMs();
                    this.pipeline.videoFrames().next();
                    return number;
                } catch (final IOException e) {
                    throw new AssertionError(e);
                }
            }
        }

        // THE LEVEL OF THE NEXT PICTURE OF THE TOY FORMAT, OR -1 AT THE END
        private int gray() throws IOException {
            while (true) {
                assertEquals(null, this.failure);
                final boolean ended = this.pipeline.ended();
                final FrameQueue.Slot<IFrame> slot = this.pipeline.videoFrames().peek();
                if (slot == null && ended) return -1;
                if (slot == null) {
                    Thread.onSpinWait();
                    continue;
                }
                final int gray = slot.frame().download().pixels().get(0) & 0xFF;
                this.pipeline.videoFrames().next();
                return gray;
            }
        }

        private List<Integer> pictures(final int width, final int height) {
            final List<Integer> numbers = new ArrayList<>();
            for (int number; (number = this.next(width, height)) >= 0;) numbers.add(number);
            return numbers;
        }

        private short[] sound() {
            final ByteArrayOutputStream heard = new ByteArrayOutputStream();
            long end = Pipeline.NONE;
            while (true) {
                assertEquals(null, this.failure);
                final boolean ended = this.pipeline.ended();
                final FrameQueue.Slot<Samples> slot = this.pipeline.audioFrames().peek();
                if (slot == null) {
                    if (ended) break;
                    Thread.onSpinWait();
                    continue;
                }
                final byte[] block = new byte[slot.frame().pcm().remaining()];
                slot.frame().pcm().duplicate().get(block);
                heard.writeBytes(block);
                if (end != Pipeline.NONE && Math.abs(end - slot.ptsMs()) > 1L) this.gaps++;
                end = slot.ptsMs() + slot.durationMs();
                this.pipeline.audioFrames().next();
            }
            final short[] samples = new short[heard.size() / 2];
            ByteBuffer.wrap(heard.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
            return samples;
        }

        @Override public Path cached(final URI uri) { return null; }
        @Override public FFDecoder.Device vulkan(final int codecId) { return this.device == null ? null : new FFDecoder.Device(avutil.av_buffer_ref(this.device), false); }
        @Override public Pipeline.Pcm audio(final SampleType type, final int channels, final int rate) { return new Pipeline.Pcm(SampleType.S16, channels); }
        @Override public void opened(final Pipeline pipeline) {}
        @Override public void failed(final Throwable cause) { this.failure = cause; }

        @Override
        public FramePool.Kept keep(final IFrame frame, final FramePool pool) throws IOException {
            this.virtual |= frame instanceof VkFrame;
            final Frame plain = frame.download();
            final ByteBuffer pixels = pool.take(this.expanded ? plain.width() * plain.height() * 4 : Math.max(this.heavy, plain.pixels().remaining()));
            pixels.put(0, plain.pixels(), 0, plain.pixels().remaining());
            this.pool = pool;
            this.most = Math.max(this.most, pool.used());
            return new FramePool.Kept(pool, new Frame(pixels, plain.width(), plain.height(), plain.format(), plain.bits(), plain.color(), plain.timeMs(), plain.durationMs()));
        }

        @Override public void close() { this.pipeline.close(); }
    }
}
