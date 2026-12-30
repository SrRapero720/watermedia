package org.watermedia.api.codecs;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.watermedia.WaterMedia;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.test.support.MediaBootstrap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies the contract of {@link Demuxer} over an in-memory source: selection, packets against pictures and sound, seek,
 * the backlog of the track nobody reads, the close from another thread and that every packet and {@link VirtualFrame} is
 * closed exactly once in every path.
 */
@DisplayName("Demuxer contract")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class DemuxerContractTest {
    private static final String PICTURE = "PRUEBADMX_PIC", SOUND = "PRUEBADMX_SND";
    private static final Muldex FORMAT = new Muldex("PRUEBADMX", PICTURE, SOUND);
    private static final MediaInfo.Track VIDEO = MediaInfo.Track.video(0, PICTURE, 2, 1, 25f);
    private static final MediaInfo.Track AUDIO = MediaInfo.Track.audio(1, SOUND, 4_000, 2); // FOUR SAMPLES PER MILLISECOND
    private static final MediaInfo.Track DUB = MediaInfo.Track.audio(2, SOUND, 4_000, 2);
    private static final int MIB_BYTES = 1_048_576, CAP_BYTES = 32 * MIB_BYTES;
    private static final ByteBuffer DATA = ByteBuffer.allocateDirect(MIB_BYTES);

    // WHAT THE FAKES OF ONE TEST MADE AND HOW THEY BEHAVE
    private static final List<TrackedPacket> PACKETS = Collections.synchronizedList(new ArrayList<>());
    private static final List<TrackedPicture> PICTURES = Collections.synchronizedList(new ArrayList<>());
    private static final List<PictureDecoder> DECODERS = Collections.synchronizedList(new ArrayList<>());
    private static final List<SoundDecoder> SOUND_DECODERS = Collections.synchronizedList(new ArrayList<>());
    private static volatile int delay;
    private static volatile boolean remote, brokenDownload;
    private static volatile long brokenPacketMs, brokenFrameMs;

    @BeforeAll
    static void register() {
        CodecsAPI.register(PICTURE, MediaType.VIDEO, PictureDecoder.class, null);
        CodecsAPI.register(SOUND, MediaType.AUDIO, SoundDecoder.class, null);
        CodecsAPI.register(FORMAT, MediaType.VIDEO, new byte[0], MemoryDemuxer.class, null);
    }

    @BeforeEach
    void reset() {
        PACKETS.clear();
        PICTURES.clear();
        DECODERS.clear();
        SOUND_DECODERS.clear();
        delay = 0;
        remote = brokenDownload = false;
        brokenPacketMs = brokenFrameMs = Frame.NO_TIME;
    }

    @Nested
    @DisplayName("Selection")
    class Selection {

        @Test
        @DisplayName("By default packet() gives the main video and audio, and closes the rest")
        void defaults() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO, DUB), clip(3, 3, 10, true));
            final List<Integer> tracks = new ArrayList<>();
            for (Packet packet; (packet = demuxer.packet()) != null; packet.close()) tracks.add(packet.track().index());
            assertEquals(List.of(0, 1, 0, 1, 0, 1), tracks);
            assertNull(demuxer.packet(), "the end stays the end");
            demuxer.close();
            assertClosedOnce();
            assertEquals(1, demuxer.selections.size(), "selected() is called once");
            assertEquals(Set.of(VIDEO, AUDIO), Set.copyOf(demuxer.selections.get(0)));
        }

        @Test
        @DisplayName("select picks one track, a secondary one too")
        void one() throws IOException {
            for (final MediaInfo.Track track: List.of(VIDEO, AUDIO, DUB)) {
                final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO, DUB), clip(3, 3, 10, true));
                demuxer.select(track);
                int count = 0;
                for (Packet packet; (packet = demuxer.packet()) != null; packet.close(), count++) assertSame(track, packet.track());
                assertEquals(3, count);
                demuxer.close();
                assertEquals(List.of(List.of(track)), demuxer.selections);
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("select after the first read is refused, and so is a track of another source")
        void refused() throws IOException {
            final MemoryDemuxer demuxer = clip();
            assertThrows(IllegalArgumentException.class, () -> demuxer.select(MediaInfo.Track.audio(7, SOUND, 8_000, 1)));
            demuxer.packet().close();
            assertThrows(IllegalStateException.class, () -> demuxer.select(VIDEO));
            demuxer.close();
            final MemoryDemuxer pictures = clip();
            pictures.frame();
            assertThrows(IllegalStateException.class, () -> pictures.select(VIDEO));
            pictures.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Without the track, pictures or sound are null and the other one still reads")
        void missing() throws IOException {
            final MemoryDemuxer song = new MemoryDemuxer(List.of(MediaInfo.Track.audio(0, SOUND, 4_000, 2)), List.of(new Unit(0, 0L, 40L, true, 8)));
            assertNull(song.frame());
            assertEquals(160, song.samples().count());
            song.close();
            final MemoryDemuxer mute = new MemoryDemuxer(List.of(VIDEO), List.of(new Unit(0, 0L, 40L, true, 8)));
            assertNull(mute.samples());
            assertEquals(0L, mute.frame().timeMs());
            mute.close();
            final MemoryDemuxer unselected = clip();
            unselected.select(VIDEO);
            assertNull(unselected.samples());
            assertEquals(0L, unselected.frame().timeMs());
            unselected.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("A cover is not a picture to read")
        void cover() throws IOException {
            final MediaInfo.Track cover = new MediaInfo.Track(0, PICTURE, MediaType.IMAGE, 2, 1, PixelFormat.BGRA, 8, Colorimetry.SRGB,
                    false, true, 0f, 1, 1, 0, 0, 0L, null, null);
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(cover, AUDIO), List.of(new Unit(0, 0L, 0L, true, 8), new Unit(1, 0L, 40L, true, 8)));
            assertNull(demuxer.frame());
            assertEquals(160, demuxer.samples().count());
            demuxer.close();
            assertClosedOnce();
        }
    }

    @Nested
    @DisplayName("Reading")
    class Reading {

        @Test
        @DisplayName("Packets do not mix with pictures or sound, in any order")
        void mixing() throws IOException {
            final MemoryDemuxer packets = clip();
            packets.packet().close();
            assertThrows(IllegalStateException.class, packets::frame);
            assertThrows(IllegalStateException.class, () -> packets.frame(ByteBuffer.allocateDirect(8)));
            assertThrows(IllegalStateException.class, packets::samples);
            assertEquals(1, packets.packet().track().index(), "a refused call costs nothing");
            PACKETS.get(1).close();
            packets.close();
            final MemoryDemuxer pictures = clip();
            pictures.frame();
            assertThrows(IllegalStateException.class, pictures::packet);
            pictures.close();
            final MemoryDemuxer sound = clip();
            sound.samples();
            assertThrows(IllegalStateException.class, sound::packet);
            sound.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Pictures and sound come complete and in order, one by one or one after the other")
        void complete() throws IOException {
            for (final boolean together: new boolean[] { true, false }) {
                final MemoryDemuxer demuxer = clip();
                for (int i = 0; i < 10; i++) {
                    assertPicture(i * 40L, demuxer.frame());
                    if (together) assertSound(i * 40L, 40, demuxer.samples());
                }
                assertNull(demuxer.frame());
                if (!together) for (int i = 0; i < 10; i++) assertSound(i * 40L, 40, demuxer.samples());
                assertNull(demuxer.samples());
                assertNull(demuxer.frame());
                assertNull(demuxer.samples());
                assertTrue(demuxer.warnings().isEmpty());
                demuxer.close();
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("The pictures a decoder holds come at the end, which it hears once")
        void drained() throws IOException {
            delay = 3;
            final MemoryDemuxer demuxer = clip();
            for (int i = 0; i < 10; i++) assertPicture(i * 40L, demuxer.frame());
            for (int i = 0; i < 3; i++) assertNull(demuxer.frame());
            assertEquals(1, DECODERS.get(0).drains);
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Each picture has its own buffer")
        void ownBuffers() throws IOException {
            try (final MemoryDemuxer demuxer = clip()) {
                final Frame first = demuxer.frame(), second = demuxer.frame();
                assertPicture(0L, first);
                assertPicture(40L, second);
            }
        }

        @Test
        @DisplayName("frame(ByteBuffer) writes from the position and nowhere else")
        void into() throws IOException {
            try (final MemoryDemuxer demuxer = clip()) {
                final ByteBuffer into = ByteBuffer.allocateDirect(20);
                for (int i = 0; i < 20; i++) into.put(i, (byte) 0x55);
                into.position(5);
                assertPicture(0L, demuxer.frame(into));
                assertEquals(0x55, into.get(4));
                assertEquals(pixel(0L), into.get(5) & 0xFF);
                assertEquals(0x55, into.get(13));
                into.position(5);
                assertPicture(40L, demuxer.frame(into));
                assertEquals(pixel(40L), into.get(5) & 0xFF);
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("frame(Frame) reuses the memory of the old one, its own or a foreign one, and gives the whole picture")
        void over() throws IOException {
            try (final MemoryDemuxer demuxer = clip()) {
                Frame back = demuxer.frame(), front = demuxer.frame();
                for (int i = 2; i < 6; i++) {
                    final Frame next = demuxer.frame(back);
                    assertPicture(i * 40L, next);
                    assertEquals(pixel(i * 40L), back.pixels().get(back.pixels().position()) & 0xFF, "the memory is reused");
                    back = front;
                    front = next;
                }
                final ByteBuffer garbage = ByteBuffer.allocateDirect(8);
                for (int i = 0; i < 8; i++) garbage.put(i, (byte) 0x55);
                assertPicture(240L, demuxer.frame(Frame.of(garbage, 2, 1, PixelFormat.BGRA)));
                final ByteBuffer mine = ByteBuffer.allocateDirect(8);
                assertPicture(320L, demuxer.frame(demuxer.frame(mine)));
                assertEquals(pixel(320L), mine.get(0) & 0xFF);
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("The warnings cannot be changed by the caller")
        void warnings() {
            try (final MemoryDemuxer demuxer = clip()) {
                assertThrows(UnsupportedOperationException.class, () -> demuxer.warnings().add(null));
            }
        }
    }

    @Nested
    @DisplayName("Decoders")
    class Decoders {

        @Test
        @DisplayName("decoder(track) gives a new one each time, and it outlives the demuxer")
        void independent() throws IOException {
            final MemoryDemuxer demuxer = clip();
            final Decoder one = demuxer.decoder(VIDEO), two = demuxer.decoder(VIDEO), sound = demuxer.decoder(AUDIO);
            assertNotSame(one, two);
            assertSame(VIDEO, one.track());
            assertSame(AUDIO, sound.track());
            final Packet packet = demuxer.packet();
            demuxer.close();
            for (final PictureDecoder decoder: DECODERS) assertEquals(0, decoder.closes, "the caller closes it");
            one.packet(packet);
            assertEquals(0L, one.frame().timeMs());
            assertThrows(IllegalStateException.class, one::samples);
            assertThrows(IllegalStateException.class, sound::frame);
            one.close();
            two.close();
            sound.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("A codec nobody decodes is unsupported")
        void unsupported() {
            final MediaInfo.Track track = MediaInfo.Track.video(0, "PRUEBADMX_NOBODY", 2, 1, 25f);
            try (final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(track), List.of(new Unit(0, 0L, 40L, true, 8)))) {
                assertThrows(UnsupportedFormatException.class, () -> demuxer.decoder(track));
                assertThrows(UnsupportedFormatException.class, demuxer::frame);
            }
            assertClosedOnce();
        }
    }

    @Nested
    @DisplayName("Resampling")
    class Resampling {

        @Test
        @DisplayName("Pictures come in the layout and size asked for, also into your buffer")
        void pictures() throws IOException {
            try (final MemoryDemuxer demuxer = clip()) {
                demuxer.resample(Resampler.frames(PixelFormat.RGBA));
                final Frame frame = demuxer.frame();
                assertEquals(PixelFormat.RGBA, frame.format());
                assertEquals(0L, frame.timeMs());
                assertEquals(40L, frame.durationMs());
                assertEquals(pixel(0L), frame.pixels().get(frame.pixels().position() + 2) & 0xFF, "blue goes third");
                final ByteBuffer into = ByteBuffer.allocateDirect(12).position(4);
                assertEquals(PixelFormat.RGBA, demuxer.frame(into).format());
                assertEquals(pixel(40L), into.get(6) & 0xFF);
                final Frame over = demuxer.frame(frame);
                assertEquals(80L, over.timeMs());
                assertEquals(pixel(80L), over.pixels().get(over.pixels().position() + 2) & 0xFF);
            }
            try (final MemoryDemuxer demuxer = clip()) {
                demuxer.resample(Resampler.frames(PixelFormat.BGRA, 1, 1));
                assertEquals(1, demuxer.frame().width());
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("It is refused after the first read")
        void late() throws IOException {
            try (final MemoryDemuxer demuxer = clip(); final Resampler resampler = Resampler.frames(PixelFormat.RGBA)) {
                demuxer.frame();
                assertThrows(IllegalStateException.class, () -> demuxer.resample(resampler));
            }
        }

        @Test
        @DisplayName("The tail of the sound comes at the end")
        void tail() throws IOException {
            assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
            final MediaInfo.Track track = MediaInfo.Track.audio(0, SOUND, 48_000, 2);
            final List<Unit> units = new ArrayList<>();
            for (int i = 0; i < 10; i++) units.add(new Unit(0, i * 100L, 100L, true, 8));
            try (final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(track), units)) {
                demuxer.resample(Resampler.samples(SampleType.S16, 44_100, 2));
                int count = 0;
                for (Samples samples; (samples = demuxer.samples()) != null; count += samples.count()) assertEquals(44_100, samples.sampleRate());
                assertEquals(44_100, count, 2);
                assertNull(demuxer.samples());
                // A SEEK DROPS WHAT THE RESAMPLER HELD AND THE TAIL COMES AGAIN
                assertTrue(demuxer.seek(500L));
                count = 0;
                for (Samples samples; (samples = demuxer.samples()) != null;) count += samples.count();
                assertEquals(22_050, count, 2);
            }
            assertClosedOnce();
        }
    }

    @Nested
    @DisplayName("Seek")
    class Seeking {

        @Test
        @DisplayName("Pictures resume at the one on screen at that time and sound exactly there")
        void exact() throws IOException {
            for (final boolean soundFirst: new boolean[] { true, false }) {
                final MemoryDemuxer demuxer = clip();
                demuxer.frame();
                demuxer.samples();
                assertTrue(demuxer.seek(130L));
                if (soundFirst) assertSound(130L, 30, demuxer.samples());
                for (long timeMs = 120L; timeMs < 400L; timeMs += 40L) assertPicture(timeMs, demuxer.frame());
                if (!soundFirst) assertSound(130L, 30, demuxer.samples());
                for (long timeMs = 160L; timeMs < 400L; timeMs += 40L) assertSound(timeMs, 40, demuxer.samples());
                assertNull(demuxer.frame());
                assertNull(demuxer.samples());
                demuxer.close();
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("What ends exactly at the target is dropped")
        void boundary() throws IOException {
            final MemoryDemuxer demuxer = clip();
            assertTrue(demuxer.seek(160L), "before the first read too");
            assertPicture(160L, demuxer.frame());
            assertSound(160L, 40, demuxer.samples());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Packets resume at the keyframe before it")
        void packets() throws IOException {
            final MemoryDemuxer demuxer = clip();
            demuxer.packet().close();
            assertTrue(demuxer.seek(290L));
            final Packet packet = demuxer.packet();
            assertEquals(200L, packet.timeMs());
            assertTrue(packet.key());
            packet.close();
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("It reads again after the end, back and forth")
        void afterEnd() throws IOException {
            delay = 2;
            final MemoryDemuxer demuxer = clip();
            while (demuxer.frame() != null) ;
            while (demuxer.samples() != null) ;
            for (final long target: new long[] { 0L, 320L, 80L }) {
                assertTrue(demuxer.seek(target));
                for (long timeMs = target; timeMs < 400L; timeMs += 40L) {
                    assertPicture(timeMs, demuxer.frame());
                    assertSound(timeMs, 40, demuxer.samples());
                }
                assertNull(demuxer.frame());
                assertNull(demuxer.samples());
            }
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("A source that cannot seek says so and goes on from where it was")
        void unseekable() throws IOException {
            final MemoryDemuxer demuxer = clip();
            demuxer.seekable = false;
            assertPicture(0L, demuxer.frame());
            assertPicture(40L, demuxer.frame());
            assertFalse(demuxer.seek(200L));
            assertPicture(80L, demuxer.frame());
            assertSound(0L, 40, demuxer.samples());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("The packets that waited are closed by the seek itself")
        void backlogClosed() throws IOException {
            final MemoryDemuxer demuxer = clip();
            while (demuxer.samples() != null) ;
            assertTrue(open(0) > 0, "the pictures wait");
            assertTrue(demuxer.seek(200L));
            assertEquals(0, open(0));
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("A failed seek reaches the caller")
        void failed() throws IOException {
            final MemoryDemuxer demuxer = clip();
            demuxer.frame();
            demuxer.brokenMove = true;
            assertThrows(IOException.class, () -> demuxer.seek(200L));
            demuxer.close();
            assertClosedOnce();
        }
    }

    @Nested
    @DisplayName("Backlog")
    class Backlog {

        @Test
        @DisplayName("Reading only sound holds 32 MiB at most, and pictures resume at a keyframe with a warning")
        void dropped() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(0, 40, 10));
            for (int i = 0; i < 40; i++) {
                assertSound(i * 40L, 40, demuxer.samples());
                assertTrue(open(0) * (long) MIB_BYTES <= CAP_BYTES, open(0) + " MiB wait");
            }
            assertNull(demuxer.samples());
            assertTrue(demuxer.warnings().isEmpty(), "nobody asked for the pictures yet");
            for (long timeMs = 400L; timeMs < 1_600L; timeMs += 40L) assertPicture(timeMs, demuxer.frame());
            assertNull(demuxer.frame());
            assertEquals(1, demuxer.warnings().size());
            assertEquals(WaterMedia.WARN_DEMUXER_DROPPED, demuxer.warnings().get(0).code());
            assertFalse(demuxer.warnings().get(0).message().isBlank());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Without a keyframe in what waits, pictures resume at the next one that comes")
        void noKeyframe() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(0, 50, 45));
            while (demuxer.samples() != null) assertTrue(open(0) * (long) MIB_BYTES <= CAP_BYTES);
            for (long timeMs = 1_800L; timeMs < 2_000L; timeMs += 40L) assertPicture(timeMs, demuxer.frame());
            assertNull(demuxer.frame());
            assertEquals(1, demuxer.warnings().size());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Pictures already started resume at a keyframe too")
        void started() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(0, 60, 10));
            assertPicture(0L, demuxer.frame());
            assertPicture(40L, demuxer.frame());
            while (demuxer.samples() != null) ;
            final Frame next = demuxer.frame();
            assertTrue(next.timeMs() > 80L && next.timeMs() % 400L == 0L, "resumed at " + next.timeMs());
            for (long timeMs = next.timeMs() + 40L; timeMs < 2_400L; timeMs += 40L) assertPicture(timeMs, demuxer.frame());
            assertNull(demuxer.frame());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Below the cap nothing is lost and nothing is warned")
        void kept() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(0, 31, 10));
            while (demuxer.samples() != null) ;
            for (int i = 0; i < 31; i++) assertPicture(i * 40L, demuxer.frame());
            assertNull(demuxer.frame());
            assertTrue(demuxer.warnings().isEmpty());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Reading only pictures drops the oldest sound, warned when it is read")
        void sound() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(1, 40, 10));
            while (demuxer.frame() != null) assertTrue(open(1) * (long) MIB_BYTES <= CAP_BYTES);
            assertTrue(demuxer.warnings().isEmpty(), "nobody asked for the sound yet");
            final Samples first = demuxer.samples();
            assertTrue(first.timeMs() > 0L, "the oldest is gone");
            for (long timeMs = first.timeMs() + 40L; timeMs < 1_600L; timeMs += 40L) assertSound(timeMs, 40, demuxer.samples());
            assertNull(demuxer.samples());
            assertEquals(WaterMedia.WARN_DEMUXER_DROPPED, demuxer.warnings().get(0).code());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Closing with packets waiting frees them without a warning")
        void closed() throws IOException {
            final MemoryDemuxer demuxer = new MemoryDemuxer(List.of(VIDEO, AUDIO), heavy(0, 40, 10));
            while (demuxer.samples() != null) ;
            demuxer.close();
            assertClosedOnce();
            assertTrue(demuxer.warnings().isEmpty());
        }
    }

    @Nested
    @DisplayName("Pictures outside RAM")
    class Remote {

        @Test
        @DisplayName("They come downloaded and go back to their pool once, also the ones a seek skips")
        void closed() throws IOException {
            remote = true;
            final MemoryDemuxer demuxer = clip();
            assertPicture(0L, demuxer.frame());
            assertPicture(40L, demuxer.frame(ByteBuffer.allocateDirect(8)));
            assertTrue(demuxer.seek(360L));
            assertPicture(360L, demuxer.frame());
            assertNull(demuxer.frame());
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("They are resampled and go back too")
        void resampled() throws IOException {
            remote = true;
            final MemoryDemuxer demuxer = clip();
            demuxer.resample(Resampler.frames(PixelFormat.RGBA));
            while (demuxer.frame() != null) ;
            demuxer.close();
            assertEquals(10, PICTURES.size());
            assertClosedOnce();
        }

        @Test
        @DisplayName("They go back when your buffer is too small")
        void smallBuffer() throws IOException {
            remote = true;
            final MemoryDemuxer demuxer = clip();
            assertThrows(IllegalArgumentException.class, () -> demuxer.frame(ByteBuffer.allocateDirect(10).position(4)));
            demuxer.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("They go back when the download fails")
        void brokenDownload() throws IOException {
            remote = brokenDownload = true;
            for (final boolean resampled: new boolean[] { false, true }) {
                final MemoryDemuxer demuxer = clip();
                if (resampled) demuxer.resample(Resampler.frames(PixelFormat.RGBA));
                assertThrows(IOException.class, demuxer::frame);
                demuxer.close();
            }
            assertEquals(2, PICTURES.size());
            assertClosedOnce();
        }
    }

    @Nested
    @DisplayName("Failures")
    class Failures {

        @Test
        @DisplayName("A read cut short throws, it is not the end")
        void read() throws IOException {
            for (int mode = 0; mode < 3; mode++) {
                final MemoryDemuxer demuxer = clip();
                demuxer.brokenRead = 6;
                final int kind = mode;
                assertThrows(IOException.class, () -> {
                    while (true) {
                        if (kind == 0) try (final Packet packet = demuxer.packet()) { assertNotNull(packet); }
                        else assertNotNull(kind == 1 ? demuxer.frame() : demuxer.samples());
                    }
                });
                demuxer.close();
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("A decoder that fails with a packet or a picture reaches the caller and leaks nothing")
        void decoder() throws IOException {
            brokenPacketMs = 80L;
            final MemoryDemuxer packet = clip();
            packet.frame();
            packet.frame();
            assertThrows(CodecException.class, packet::frame);
            packet.close();
            brokenPacketMs = Frame.NO_TIME;
            brokenFrameMs = 80L;
            final MemoryDemuxer frame = clip();
            frame.frame();
            frame.frame();
            assertThrows(CodecException.class, frame::frame);
            frame.close();
            // THE REFUSED PACKET MAY BE CLOSED BY BOTH THE DECODER AND THE DEMUXER, WHICH A PACKET ALLOWS
            synchronized (PACKETS) {
                for (final TrackedPacket sent: PACKETS) assertTrue(sent.closes.get() > 0, "the packet at " + sent.timeMs() + " was never closed");
            }
            synchronized (PICTURES) {
                for (final TrackedPicture picture: PICTURES) assertEquals(1, picture.closes.get(), "closes of the picture at " + picture.timeMs());
            }
        }
    }

    @Nested
    @DisplayName("Close")
    class Closing {

        @Test
        @DisplayName("It frees the source and its decoders once, and info() stays")
        void once() throws IOException {
            final MemoryDemuxer demuxer = clip();
            demuxer.frame();
            demuxer.samples();
            demuxer.close();
            demuxer.close();
            assertEquals(1, demuxer.frees.get());
            assertTrue(DECODERS.get(0).closes > 0);
            assertTrue(SOUND_DECODERS.get(0).closes > 0);
            assertSame(VIDEO, demuxer.info().video());
            assertThrows(Exception.class, demuxer::frame, "null would mean the end of the source");
            assertClosedOnce();
            final MemoryDemuxer untouched = clip();
            untouched.close();
            assertEquals(1, untouched.frees.get());
        }

        @Test
        @DisplayName("From another thread it cuts a read that waits, and frees after it")
        void blocked() throws Exception {
            for (int mode = 0; mode < 3; mode++) {
                for (final boolean late: new boolean[] { false, true }) {
                    final MemoryDemuxer demuxer = clip();
                    demuxer.blockedRead = 5;
                    demuxer.lateRead = late;
                    final int kind = mode;
                    final AtomicReference<Throwable> failure = new AtomicReference<>();
                    final Thread reader = new Thread(() -> {
                        try {
                            while (true) {
                                if (kind == 0) try (final Packet packet = demuxer.packet()) { if (packet == null) return; }
                                else if ((kind == 1 ? demuxer.frame() : demuxer.samples()) == null) return;
                            }
                        } catch (final Throwable e) { failure.set(e); }
                    });
                    reader.start();
                    assertTrue(demuxer.entered.await(10L, TimeUnit.SECONDS));
                    demuxer.close();
                    assertEquals(1, demuxer.frees.get(), "close() returns with everything free");
                    assertFalse(demuxer.freedWhileReading);
                    assertTrue(demuxer.interrupts.get() > 0);
                    reader.join(10_000L);
                    assertFalse(reader.isAlive());
                    assertNotNull(failure.get(), "null would mean the end of the source");
                    if (!late) assertTrue(failure.get() instanceof IOException, failure.get().toString());
                }
            }
            assertClosedOnce();
        }
    }

    // UTILITY
    private static MemoryDemuxer clip() { return new MemoryDemuxer(List.of(VIDEO, AUDIO), clip(10, 5, 8, false)); }

    // PICTURES AND SOUND OF 40 MS EACH, INTERLEAVED
    private static List<Unit> clip(final int count, final int keys, final int bytes, final boolean dub) {
        final List<Unit> units = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            units.add(new Unit(0, i * 40L, 40L, i % keys == 0, bytes));
            units.add(new Unit(1, i * 40L, 40L, true, bytes));
            if (dub) units.add(new Unit(2, i * 40L, 40L, true, bytes));
        }
        return units;
    }

    // THE SAME WITH 1 MIB PACKETS IN ONE TRACK
    private static List<Unit> heavy(final int track, final int count, final int keys) {
        final List<Unit> units = new ArrayList<>();
        for (final Unit unit: clip(count, keys, 8, false))
            units.add(unit.track == track ? new Unit(track, unit.timeMs, unit.durationMs, unit.key, MIB_BYTES) : unit);
        return units;
    }

    private static int open(final int track) {
        int open = 0;
        synchronized (PACKETS) { for (final TrackedPacket packet: PACKETS) if (packet.track().index() == track && packet.closes.get() == 0) open++; }
        return open;
    }

    private static int pixel(final long timeMs) { return (int) (timeMs / 10L % 200L) + 1; }

    private static void assertPicture(final long timeMs, final Frame frame) {
        assertNotNull(frame, "picture at " + timeMs);
        assertEquals(timeMs, frame.timeMs());
        assertEquals(40L, frame.durationMs());
        assertEquals(2, frame.width());
        assertEquals(PixelFormat.BGRA, frame.format());
        final byte[] expected = new byte[8], actual = new byte[8];
        for (int i = 0; i < 8; i++) expected[i] = (byte) (pixel(timeMs) + i);
        assertEquals(8, frame.pixels().remaining());
        frame.pixels().duplicate().get(actual);
        assertArrayEquals(expected, actual, "picture at " + timeMs);
    }

    private static void assertSound(final long timeMs, final int durationMs, final Samples samples) {
        assertNotNull(samples, "sound at " + timeMs);
        assertEquals(timeMs, samples.timeMs());
        assertEquals(durationMs * 4, samples.count());
        final ByteBuffer pcm = samples.pcm().duplicate().order(ByteOrder.nativeOrder());
        for (int i = 0; i < durationMs * 4; i++) {
            assertEquals((short) (timeMs * 4L + i), pcm.getShort(), "left sample " + i);
            assertEquals((short) -(timeMs * 4L + i), pcm.getShort(), "right sample " + i);
        }
    }

    private static void assertClosedOnce() {
        synchronized (PACKETS) {
            for (final TrackedPacket packet: PACKETS)
                assertEquals(1, packet.closes.get(), "closes of the packet of track " + packet.track().index() + " at " + packet.timeMs());
        }
        synchronized (PICTURES) {
            for (final TrackedPicture picture: PICTURES) assertEquals(1, picture.closes.get(), "closes of the picture at " + picture.timeMs());
        }
    }

    // FAKES
    public record Unit(int track, long timeMs, long durationMs, boolean key, int bytes) {}

    public static final class TrackedPacket extends Packet {
        final AtomicInteger closes = new AtomicInteger();

        public TrackedPacket(final MediaInfo.Track track, final Unit unit) {
            super(track, DATA.duplicate().limit(unit.bytes), unit.timeMs, unit.durationMs, unit.key);
            PACKETS.add(this);
        }

        @Override public void close() { this.closes.incrementAndGet(); }
    }

    public static final class TrackedPicture implements VirtualFrame {
        final AtomicInteger closes = new AtomicInteger();
        private final Frame ram;

        public TrackedPicture(final Frame ram) {
            this.ram = ram;
            PICTURES.add(this);
        }

        @Override public int width() { return this.ram.width(); }
        @Override public int height() { return this.ram.height(); }
        @Override public PixelFormat format() { return this.ram.format(); }
        @Override public int bits() { return this.ram.bits(); }
        @Override public Colorimetry color() { return this.ram.color(); }
        @Override public long timeMs() { return this.ram.timeMs(); }
        @Override public long durationMs() { return this.ram.durationMs(); }
        @Override public void close() { this.closes.incrementAndGet(); }

        @Override
        public Frame download() throws IOException {
            if (brokenDownload) throw new IOException("Broken download");
            return this.ram;
        }
    }

    /** Gives a 2x1 BGRA picture per packet, whose bytes tell its time. */
    public static final class PictureDecoder extends Decoder {
        private final ArrayDeque<Frame> ready = new ArrayDeque<>();
        volatile int drains, closes;

        public PictureDecoder(final MediaInfo.Track track) {
            super(track);
            DECODERS.add(this);
        }

        @Override
        public void packet(final Packet packet) throws IOException {
            if (packet == null) {
                this.drains++;
                return;
            }
            try (packet) {
                if (packet.timeMs() == brokenPacketMs) throw new CodecException("Broken packet");
                final ByteBuffer pixels = ByteBuffer.allocateDirect(8);
                for (int i = 0; i < 8; i++) pixels.put(i, (byte) (pixel(packet.timeMs()) + i));
                this.ready.add(new Frame(pixels, 2, 1, PixelFormat.BGRA, 8, Colorimetry.SRGB, packet.timeMs(), packet.durationMs()));
            }
        }

        @Override
        public IFrame frame() throws IOException {
            if (this.ready.isEmpty() || (this.drains == 0 && this.ready.size() <= delay)) return null;
            final Frame frame = this.ready.poll();
            if (frame.timeMs() == brokenFrameMs) throw new CodecException("Broken picture");
            return remote ? new TrackedPicture(frame) : frame;
        }

        @Override
        public void flush() {
            this.ready.clear();
            this.drains = 0;
        }

        @Override public void close() { this.closes++; }
    }

    /** Gives a block of stereo S16 per packet, whose samples tell their position. */
    public static final class SoundDecoder extends Decoder {
        private final ArrayDeque<Samples> ready = new ArrayDeque<>();
        volatile int closes;

        public SoundDecoder(final MediaInfo.Track track) {
            super(track);
            SOUND_DECODERS.add(this);
        }

        @Override
        public void packet(final Packet packet) {
            if (packet == null) return;
            try (packet) {
                final int rate = this.track.sampleRate(), count = (int) (packet.durationMs() * rate / 1_000L);
                final long first = packet.timeMs() * rate / 1_000L;
                final ByteBuffer pcm = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder());
                for (int i = 0; i < count; i++) pcm.putShort((short) (first + i)).putShort((short) -(first + i));
                this.ready.add(new Samples(pcm.flip(), SampleType.S16, 2, rate, packet.timeMs()));
            }
        }

        @Override public Samples samples() { return this.ready.poll(); }
        @Override public void flush() { this.ready.clear(); }
        @Override public void close() { this.closes++; }
    }

    /** Reads a list of units, with a failure, a wait or no seek where a test asks for it. */
    public static final class MemoryDemuxer extends Demuxer {
        final List<List<MediaInfo.Track>> selections = new ArrayList<>();
        final AtomicInteger frees = new AtomicInteger(), interrupts = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1), cut = new CountDownLatch(1);
        volatile boolean seekable = true, brokenMove, lateRead, reading, freedWhileReading;
        volatile int brokenRead = -1, blockedRead = -1;
        private final MediaInfo info;
        private final List<Unit> units;
        private int cursor;

        public MemoryDemuxer(final ByteBuffer source) { this(List.of(VIDEO, AUDIO), clip(10, 5, 8, false)); }

        public MemoryDemuxer(final List<MediaInfo.Track> tracks, final List<Unit> units) {
            this.info = new MediaInfo(FORMAT, 0L, tracks, MediaMetadata.EMPTY);
            this.units = units;
        }

        @Override public MediaInfo info() { return this.info; }

        @Override
        protected Packet read() throws IOException {
            this.reading = true;
            try {
                if (this.cursor == this.brokenRead) throw new IOException("Broken read");
                if (this.cursor == this.blockedRead) {
                    this.entered.countDown();
                    try { this.cut.await(); } catch (final InterruptedException e) { throw new IOException("Interrupted", e); }
                    if (!this.lateRead) throw new IOException("Cut");
                }
                if (this.cursor == this.units.size()) return null;
                final Unit unit = this.units.get(this.cursor++);
                return new TrackedPacket(this.info.tracks().get(unit.track), unit);
            } finally { this.reading = false; }
        }

        @Override
        protected boolean move(final long timeMs) throws IOException {
            if (this.brokenMove) throw new IOException("Broken seek");
            if (!this.seekable) return false;
            this.cursor = 0;
            for (int i = 0; i < this.units.size(); i++) {
                final Unit unit = this.units.get(i);
                if (unit.track == 0 && unit.key && unit.timeMs <= timeMs) this.cursor = i;
            }
            return true;
        }

        @Override protected void selected(final List<MediaInfo.Track> tracks) { this.selections.add(List.copyOf(tracks)); }

        @Override
        protected void interrupt() {
            this.interrupts.incrementAndGet();
            this.cut.countDown();
        }

        @Override
        protected void free() {
            if (this.reading) this.freedWhileReading = true;
            this.frees.incrementAndGet();
        }
    }
}
