package org.watermedia.api.codecs;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.watermedia.WaterMedia;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the contract of {@link Muxer} and the timing of {@link Encoder} over an in-memory file: declaration, choice of
 * codec, header, drain, failures, discard and that every packet is closed exactly once.
 */
@DisplayName("Muxer contract")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class MuxerContractTest {
    private static final String READ_ONLY = "PRUEBAMUX_READ", PICTURE = "PRUEBAMUX_PIC", PICTURE_2 = "PRUEBAMUX_PIC2",
            SOUND = "PRUEBAMUX_SND", SOUND_READ_ONLY = "PRUEBAMUX_SNDREAD", FOREIGN = "PRUEBAMUX_FOREIGN";
    private static final Muldex FORMAT = new Muldex("PRUEBAMUX", READ_ONLY, SOUND_READ_ONLY, PICTURE, PICTURE_2, SOUND);
    private static final Colorimetry HDR = new Colorimetry(Colorimetry.Matrix.BT2020, false, true, true, Colorimetry.Transfer.PQ, true);

    // WHAT THE FAKES OF ONE TEST MADE AND HOW THEY BEHAVE
    private static final List<TrackedPacket> PACKETS = Collections.synchronizedList(new ArrayList<>());
    private static final List<PictureEncoder> PICTURES = new ArrayList<>();
    private static final List<SoundEncoder> SOUNDS = new ArrayList<>();
    private static int hold;
    private static boolean shallow, even, refusing, brokenEncoderClose, brokenDrain;

    @BeforeAll
    static void register() {
        CodecsAPI.register(READ_ONLY, MediaType.VIDEO, IdleDecoder.class, null);
        CodecsAPI.register(SOUND_READ_ONLY, MediaType.AUDIO, IdleDecoder.class, null);
        CodecsAPI.register(PICTURE, MediaType.VIDEO, null, PictureEncoder.class);
        CodecsAPI.register(PICTURE_2, MediaType.VIDEO, null, PictureEncoder.class);
        CodecsAPI.register(FOREIGN, MediaType.VIDEO, null, PictureEncoder.class);
        CodecsAPI.register(SOUND, MediaType.AUDIO, null, SoundEncoder.class);
        CodecsAPI.register(FORMAT, MediaType.VIDEO, new byte[0], null, MemoryMuxer.class);
    }

    @BeforeEach
    void reset() {
        PACKETS.clear();
        PICTURES.clear();
        SOUNDS.clear();
        hold = 0;
        shallow = even = refusing = brokenEncoderClose = brokenDrain = false;
    }

    @Nested
    @DisplayName("Declaring")
    class Declaring {

        @Test
        @DisplayName("Writing without declaring the track is refused, and the packet closed")
        void undeclared() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            assertThrows(IllegalStateException.class, () -> muxer.frame(picture(Frame.NO_TIME)));
            assertThrows(IllegalStateException.class, () -> muxer.samples(sound()));
            assertThrows(IllegalStateException.class, () -> muxer.packet(new TrackedPacket(MediaInfo.Track.video(0, PICTURE, 2, 1, 25f), 0L)));
            muxer.video(2, 1, 25f);
            assertThrows(IllegalStateException.class, () -> muxer.samples(sound()));
            assertThrows(IllegalStateException.class, () -> muxer.packet(new TrackedPacket(MediaInfo.Track.audio(1, SOUND, 48_000, 2), 0L)));
            muxer.abort();
            assertClosedOnce();
        }

        @Test
        @DisplayName("Declaring after the first data is refused")
        void late() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.frame(picture(Frame.NO_TIME));
            assertThrows(IllegalStateException.class, () -> muxer.audio(48_000, 2));
            assertThrows(IllegalStateException.class, () -> muxer.track(MediaInfo.Track.audio(1, SOUND, 48_000, 2)));
            muxer.frame(picture(Frame.NO_TIME));
            muxer.close();
            assertEquals(List.of("begin", "write", "write", "finish"), muxer.calls);
        }

        @Test
        @DisplayName("There is one track of each kind, copies included")
        void onePerKind() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.track(MediaInfo.Track.audio(5, SOUND, 48_000, 2));
            assertMisuse(() -> muxer.video(2, 1, 25f));
            assertMisuse(() -> muxer.track(MediaInfo.Track.video(6, PICTURE, 2, 1, 25f)));
            assertMisuse(() -> muxer.audio(48_000, 2));
            muxer.abort();
        }

        @Test
        @DisplayName("The declared track is returned with what was asked")
        void values() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track video = muxer.video(4, 2, 29.97f, 10, HDR, PICTURE), audio = muxer.audio(44_100, 1, SOUND);
            assertEquals(PICTURE, video.codec());
            assertEquals(MediaType.VIDEO, video.kind());
            assertEquals(4, video.width());
            assertEquals(2, video.height());
            assertEquals(29.97f, video.fps());
            assertEquals(10, video.bits());
            assertEquals(HDR, video.color());
            assertEquals(SOUND, audio.codec());
            assertEquals(MediaType.AUDIO, audio.kind());
            assertEquals(44_100, audio.sampleRate());
            assertEquals(1, audio.channels());
            assertTrue(muxer.warnings().isEmpty());
            muxer.abort();
        }

        @Test
        @DisplayName("The short form is 8-bit BT.709")
        void shortForm() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track video = muxer.video(4, 2, 25f);
            assertEquals(8, video.bits());
            assertEquals(Colorimetry.BT709, video.color());
            muxer.abort();
        }

        @Test
        @DisplayName("An encoder without the depth leaves a warning, once and before recording")
        void depth() throws IOException {
            shallow = true;
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track video = muxer.video(4, 2, 25f, 10, HDR);
            assertEquals(8, video.bits());
            assertEquals(Colorimetry.BT709, video.color());
            assertEquals(1, muxer.warnings().size());
            assertEquals(WaterMedia.WARN_MUXER_DEPTH, muxer.warnings().get(0).code());
            assertThrows(UnsupportedOperationException.class, () -> muxer.warnings().clear());
            muxer.abort();
        }

        @Test
        @DisplayName("An encoder that rounds an odd size leaves a warning before recording")
        void oddSize() throws IOException {
            even = true;
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(3, 2, 25f);
            assertEquals(1, muxer.warnings().size());
            assertEquals(WaterMedia.WARN_MUXER_ODD_SIZE, muxer.warnings().get(0).code());
            muxer.abort();
        }
    }

    @Nested
    @DisplayName("Choosing the codec")
    class Choosing {

        @Test
        @DisplayName("The first available one wins, ignoring case")
        void first() throws IOException {
            assertEquals(PICTURE_2, chosen(READ_ONLY, PICTURE_2, PICTURE));
            assertEquals(PICTURE, chosen(PICTURE.toLowerCase(), PICTURE_2));
        }

        @Test
        @DisplayName("Without names, the first available of the format wins")
        void unnamed() throws IOException {
            assertEquals(PICTURE, chosen());
            final MemoryMuxer muxer = new MemoryMuxer();
            assertEquals(SOUND, muxer.audio(48_000, 2).codec());
            muxer.abort();
        }

        @Test
        @DisplayName("One the format does not carry, or of the other kind, is refused")
        void foreign() {
            final MemoryMuxer muxer = new MemoryMuxer();
            assertThrows(IllegalArgumentException.class, () -> muxer.video(2, 1, 25f, FOREIGN));
            assertThrows(IllegalArgumentException.class, () -> muxer.video(2, 1, 25f, SOUND));
            assertThrows(IllegalArgumentException.class, () -> muxer.audio(48_000, 2, PICTURE));
            muxer.abort();
        }

        @Test
        @DisplayName("An unknown one is refused with the list of the valid ones")
        void unknown() {
            final MemoryMuxer muxer = new MemoryMuxer();
            final String message = assertThrows(IllegalArgumentException.class, () -> muxer.video(2, 1, 25f, "PRUEBAMUX_NOBODY")).getMessage();
            assertTrue(message.contains(PICTURE), message);
            muxer.abort();
        }

        @Test
        @DisplayName("None available is unsupported, and the error lists what there is")
        void unavailable() {
            final MemoryMuxer muxer = new MemoryMuxer();
            final String message = assertThrows(UnsupportedFormatException.class, () -> muxer.video(2, 1, 25f, READ_ONLY)).getMessage();
            assertTrue(message.contains(PICTURE) && message.contains(PICTURE_2), message);
            final String audio = assertThrows(UnsupportedFormatException.class, () -> muxer.audio(48_000, 2, SOUND_READ_ONLY)).getMessage();
            assertTrue(audio.contains(SOUND), audio);
            muxer.abort();
        }

        @Test
        @DisplayName("The refusal of an encoder comes out when declaring, as it was thrown")
        void refused() {
            refusing = true;
            final MemoryMuxer muxer = new MemoryMuxer();
            assertEquals("No alpha", assertThrows(UnsupportedFormatException.class, () -> muxer.video(2, 1, 25f, PICTURE)).getMessage());
            muxer.abort();
        }

        @Test
        @DisplayName("The encoder gets the settings of the muxer")
        void settings() throws IOException {
            final Encoding encoding = Encoding.DEFAULT.quality(81);
            final MemoryMuxer muxer = new MemoryMuxer(null, encoding);
            muxer.video(2, 1, 25f);
            assertEquals(81, PICTURES.get(0).encoding.quality());
            muxer.abort();
        }
    }

    @Nested
    @DisplayName("Writing")
    class Writing {

        @Test
        @DisplayName("The header goes once, before the first packet, with the tracks and their config")
        void header() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.audio(48_000, 2);
            muxer.video(2, 1, 25f);
            assertEquals(List.of(), muxer.calls, "declaring writes nothing");
            muxer.frame(picture(Frame.NO_TIME));
            muxer.samples(sound());
            muxer.frame(picture(Frame.NO_TIME));
            muxer.close();
            assertEquals(List.of("begin", "write", "write", "write", "finish"), muxer.calls);
            assertEquals(2, muxer.header.size());
            for (final MediaInfo.Track track: muxer.header) assertEquals(3, track.config().remaining());
            for (int i = 0; i < 3; i++)
                assertEquals(i == 1 ? MediaType.AUDIO : MediaType.VIDEO, muxer.header.get(muxer.indexes.get(i)).kind(), "packet " + i);
            assertClosedOnce();
        }

        @Test
        @DisplayName("close drains the encoders before finishing, once, and frees them")
        void drained() throws IOException {
            hold = 3;
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.audio(48_000, 2);
            for (int i = 0; i < 5; i++) {
                muxer.frame(picture(Frame.NO_TIME));
                muxer.samples(sound());
            }
            muxer.close();
            assertEquals(10, Collections.frequency(muxer.calls, "write"));
            assertEquals("finish", muxer.calls.get(muxer.calls.size() - 1));
            assertEquals(1, PICTURES.get(0).drains);
            assertEquals(1, SOUNDS.get(0).drains);
            assertTrue(PICTURES.get(0).closes > 0 && SOUNDS.get(0).closes > 0);
            muxer.close();
            assertEquals(1, Collections.frequency(muxer.calls, "finish"));
            assertFalse(muxer.calls.contains("discard"));
            assertClosedOnce();
        }

        @Test
        @DisplayName("A held picture is data: the file is finished though nothing was written before the drain")
        void heldOnly() throws IOException {
            hold = 3;
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.frame(picture(Frame.NO_TIME));
            muxer.close();
            assertEquals(List.of("begin", "write", "finish"), muxer.calls);
        }

        @Test
        @DisplayName("Packets do not mix with pictures or sound in one track, but do across tracks")
        void mixing() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track video = muxer.video(2, 1, 25f), audio = muxer.audio(48_000, 2);
            muxer.frame(picture(Frame.NO_TIME));
            assertThrows(IllegalStateException.class, () -> muxer.packet(new TrackedPacket(video, 40L)));
            muxer.packet(new TrackedPacket(audio, 0L));
            assertThrows(IllegalStateException.class, () -> muxer.samples(sound()));
            muxer.abort();
            assertClosedOnce();
        }

        @Test
        @DisplayName("encoder(track) works on its own and feeds packet()")
        void ownEncoder() throws IOException {
            hold = 1;
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track video = muxer.video(2, 1, 25f);
            final Encoder encoder = muxer.encoder(video);
            assertSame(PICTURES.get(0), encoder);
            for (int i = 0; i < 4; i++) {
                encoder.frame(i == 3 ? null : picture(Frame.NO_TIME));
                for (Packet packet; (packet = encoder.packet()) != null;) muxer.packet(packet);
            }
            muxer.close();
            assertEquals(List.of("begin", "write", "write", "write", "finish"), muxer.calls);
            assertEquals(List.of(0L, 40L, 80L), muxer.times);
            assertEquals(0, PICTURES.get(0).closes, "only its holder frees it, it may run on another thread");
            encoder.close();
            assertClosedOnce();
        }

        @Test
        @DisplayName("encoder(track) needs a declared track that is encoded here")
        void noEncoder() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            assertMisuse(() -> muxer.encoder(MediaInfo.Track.video(0, PICTURE, 2, 1, 25f)));
            final MediaInfo.Track copy = muxer.track(MediaInfo.Track.video(0, PICTURE, 2, 1, 25f));
            assertMisuse(() -> muxer.encoder(copy));
            muxer.abort();
        }

        @Test
        @DisplayName("A copied track takes the packets of its source and nothing else")
        void copy() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track source = MediaInfo.Track.video(7, READ_ONLY, 2, 1, 25f);
            assertThrows(IllegalArgumentException.class, () -> muxer.track(MediaInfo.Track.video(0, FOREIGN, 2, 1, 25f)));
            assertEquals(READ_ONLY, muxer.track(source).codec());
            muxer.packet(new TrackedPacket(source, 0L));
            muxer.packet(new TrackedPacket(source, 40L));
            assertThrows(IllegalStateException.class, () -> muxer.frame(picture(Frame.NO_TIME)));
            muxer.close();
            assertEquals(List.of("begin", "write", "write", "finish"), muxer.calls);
            assertEquals(List.of(0, 0), muxer.indexes);
            assertClosedOnce();
        }

        @Test
        @DisplayName("A picture is only read: its buffer does not move and one outside RAM stays of the caller")
        void readOnly() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            final Frame frame = picture(0L);
            final AtomicInteger closes = new AtomicInteger();
            muxer.frame(frame);
            muxer.frame(new ResamplerTest.Remote(picture(40L), closes));
            assertEquals(0, frame.pixels().position());
            assertEquals(0, closes.get());
            muxer.close();
        }
    }

    @Nested
    @DisplayName("Ending")
    class Ending {

        @Test
        @DisplayName("Closing without data is refused, leaves no file and frees the encoders")
        void empty() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            assertThrows(IllegalStateException.class, muxer::close);
            assertEquals(List.of("discard"), muxer.calls);
            assertTrue(PICTURES.get(0).closes > 0);
            muxer.close();
            assertEquals(List.of("discard"), muxer.calls);
            final MemoryMuxer undeclared = new MemoryMuxer();
            assertThrows(IllegalStateException.class, undeclared::close);
            assertEquals(List.of("discard"), undeclared.calls);
        }

        @Test
        @DisplayName("A failure while writing reaches the caller and makes close discard")
        void brokenWrite() throws IOException {
            for (final String broken: List.of("begin", "write")) {
                final MemoryMuxer muxer = new MemoryMuxer();
                muxer.video(2, 1, 25f);
                if (broken.equals("write")) muxer.frame(picture(Frame.NO_TIME));
                muxer.broken = broken;
                assertThrows(IOException.class, () -> muxer.frame(picture(Frame.NO_TIME)));
                muxer.broken = "";
                try { muxer.close(); } catch (final IOException e) { /* THE CONTRACT ALLOWS IT TO REPEAT THE FAILURE */ }
                assertFalse(muxer.calls.contains("finish"), broken);
                assertEquals(1, Collections.frequency(muxer.calls, "discard"), broken);
            }
            assertClosedOnce();
        }

        @Test
        @DisplayName("A packet is closed when its write fails, and after close")
        void brokenPacket() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            final MediaInfo.Track source = muxer.track(MediaInfo.Track.video(0, PICTURE, 2, 1, 25f));
            muxer.packet(new TrackedPacket(source, 0L));
            muxer.broken = "write";
            assertThrows(IOException.class, () -> muxer.packet(new TrackedPacket(source, 40L)));
            muxer.abort();
            assertThrows(Exception.class, () -> muxer.packet(new TrackedPacket(source, 80L)));
            assertClosedOnce();
        }

        @Test
        @DisplayName("A failure while draining or finishing comes out of close and leaves no file")
        void brokenFinish() throws IOException {
            final MemoryMuxer finish = new MemoryMuxer();
            finish.video(2, 1, 25f);
            finish.frame(picture(Frame.NO_TIME));
            finish.broken = "finish";
            assertThrows(IOException.class, finish::close);
            assertEquals("discard", finish.calls.get(finish.calls.size() - 1));
            assertTrue(PICTURES.get(0).closes > 0);

            hold = 3;
            final MemoryMuxer drain = new MemoryMuxer();
            drain.video(2, 1, 25f);
            drain.frame(picture(Frame.NO_TIME));
            brokenDrain = true;
            assertThrows(IOException.class, drain::close);
            assertEquals(1, Collections.frequency(drain.calls, "discard"));
            assertFalse(drain.calls.contains("finish"));
            assertClosedOnce();
        }

        @Test
        @DisplayName("abort never throws, drops the file and lets close do nothing")
        void abort() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.audio(48_000, 2);
            muxer.frame(picture(Frame.NO_TIME));
            muxer.broken = "discard";
            assertDoesNotThrow(muxer::abort);
            assertDoesNotThrow(muxer::abort);
            assertDoesNotThrow(muxer::close);
            assertEquals(List.of("begin", "write", "discard"), muxer.calls);
            assertTrue(PICTURES.get(0).closes > 0 && SOUNDS.get(0).closes > 0);
            assertClosedOnce();
        }

        @Test
        @DisplayName("abort does not throw either when an encoder fails to close, and still frees the rest")
        void abortBrokenEncoder() throws IOException {
            brokenEncoderClose = true;
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.audio(48_000, 2);
            assertDoesNotThrow(muxer::abort);
            assertEquals(List.of("discard"), muxer.calls);
            assertTrue(PICTURES.get(0).closes > 0 && SOUNDS.get(0).closes > 0, "one that fails does not keep the other");
        }

        @Test
        @DisplayName("abort after close does nothing")
        void abortAfterClose() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.frame(picture(Frame.NO_TIME));
            muxer.close();
            muxer.abort();
            assertEquals(List.of("begin", "write", "finish"), muxer.calls);
        }

        @Test
        @DisplayName("From another thread, close waits for the write in progress")
        void waits() throws Exception {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.release = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread writer = new Thread(() -> {
                try { muxer.frame(picture(Frame.NO_TIME)); } catch (final Throwable e) { failure.set(e); }
            });
            final Thread closer = new Thread(() -> {
                try { muxer.close(); } catch (final Throwable e) { failure.set(e); }
            });
            writer.start();
            assertTrue(muxer.entered.await(10L, TimeUnit.SECONDS));
            closer.start();
            closer.join(200L);
            assertTrue(closer.isAlive(), "it must wait");
            muxer.release.countDown();
            writer.join(10_000L);
            closer.join(10_000L);
            assertNull(failure.get());
            assertEquals(List.of("begin", "write", "finish"), muxer.calls);
        }
    }

    @Nested
    @DisplayName("Timing")
    class Timing {

        @Test
        @DisplayName("Untimed picture N goes at N / fps, with the exact rate behind the rounded ones")
        void exact() throws IOException {
            final float[] rates = { 25f, 60f, 23.976f, 29.97f, 59.94f, 12.5f };
            final double[] exact = { 25d, 60d, 24_000d / 1_001d, 30_000d / 1_001d, 60_000d / 1_001d, 12.5d };
            for (int i = 0; i < rates.length; i++) {
                final PictureEncoder encoder = encoder(rates[i]);
                for (int n = 0; n <= 30_000; n++) {
                    final long timeUs = encoder.timeUs(picture(Frame.NO_TIME));
                    assertEquals(n * 1_000_000d / exact[i], timeUs, 1d, "picture " + n + " at " + rates[i]);
                }
            }
        }

        @Test
        @DisplayName("The exact rates are fractions of 1001 and the rest stay")
        void rates() {
            assertEquals(24_000d / 1_001d, Encoder.rate(23.976f), 1e-9);
            assertEquals(30_000d / 1_001d, Encoder.rate(29.97f), 1e-9);
            assertEquals(60_000d / 1_001d, Encoder.rate(59.94f), 1e-9);
            assertEquals(120_000d / 1_001d, Encoder.rate(119.88f), 1e-9);
            for (final float fps: new float[] { 1f, 10f, 12.5f, 15f, 24f, 25f, 30f, 50f, 60f, 144f }) assertEquals(fps, Encoder.rate(fps), 1e-9);
        }

        @Test
        @DisplayName("A timed picture keeps its time and the untimed ones follow it exactly")
        void mixed() {
            final PictureEncoder encoder = encoder(29.97f);
            assertEquals(1_000_000L, encoder.timeUs(picture(1_000L)));
            for (int n = 1; n <= 300; n++)
                assertEquals(1_000_000d + n * 1_001_000_000d / 30_000d, encoder.timeUs(picture(Frame.NO_TIME)), 1d, "untimed " + n);
            assertEquals(50_000_000L, encoder.timeUs(picture(50_000L)));
            assertEquals(50_033_367d, encoder.timeUs(picture(Frame.NO_TIME)), 1d);
            final PictureEncoder late = encoder(25f);
            assertEquals(0L, late.timeUs(picture(Frame.NO_TIME)));
            assertEquals(40_000L, late.timeUs(picture(Frame.NO_TIME)));
            assertEquals(100_000L, late.timeUs(picture(100L)));
            assertEquals(140_000L, late.timeUs(picture(Frame.NO_TIME)));
        }

        @Test
        @DisplayName("A time that does not grow is refused, after timed and untimed pictures")
        void notGrowing() {
            for (final long timeMs: new long[] { 100L, 99L, 0L }) {
                final PictureEncoder encoder = encoder(25f);
                encoder.timeUs(picture(100L));
                assertMisuse(() -> encoder.timeUs(picture(timeMs)));
            }
            for (final long timeMs: new long[] { 40L, 10L }) {
                final PictureEncoder encoder = encoder(25f);
                encoder.timeUs(picture(Frame.NO_TIME));
                encoder.timeUs(picture(Frame.NO_TIME));
                assertMisuse(() -> encoder.timeUs(picture(timeMs)));
            }
        }

        @Test
        @DisplayName("Through the muxer the refusal reaches the caller")
        void throughMuxer() throws IOException {
            final MemoryMuxer muxer = new MemoryMuxer();
            muxer.video(2, 1, 25f);
            muxer.frame(picture(Frame.NO_TIME));
            muxer.frame(picture(500L));
            muxer.frame(picture(Frame.NO_TIME));
            assertMisuse(() -> muxer.frame(picture(500L)));
            assertEquals(List.of(0L, 500L, 540L), muxer.times);
            muxer.abort();
            assertClosedOnce();
        }

        @Test
        @DisplayName("The method of the other kind is refused by an encoder")
        void wrongKind() {
            assertThrows(IllegalStateException.class, () -> encoder(25f).samples(sound()));
            assertThrows(IllegalStateException.class, () -> new SoundEncoder(MediaInfo.Track.audio(0, SOUND, 48_000, 2), Encoding.DEFAULT).frame(picture(0L)));
        }
    }

    // UTILITY
    private static Frame picture(final long timeMs) {
        return new Frame(ByteBuffer.allocate(8), 2, 1, PixelFormat.BGRA, 8, Colorimetry.SRGB, timeMs, 0L);
    }

    private static Samples sound() { return Samples.of(ByteBuffer.allocate(960 * 4), SampleType.S16, 48_000, 2); }

    private static PictureEncoder encoder(final float fps) { return new PictureEncoder(MediaInfo.Track.video(0, PICTURE, 2, 1, fps)); }

    private static String chosen(final String... codecs) throws IOException {
        final MemoryMuxer muxer = new MemoryMuxer();
        final String codec = muxer.video(2, 1, 25f, codecs).codec();
        muxer.abort();
        return codec;
    }

    // THE CONTRACT DOES NOT SAY WHICH OF THE TWO
    private static void assertMisuse(final Executable call) {
        final RuntimeException error = assertThrows(RuntimeException.class, call);
        assertTrue(error instanceof IllegalStateException || error instanceof IllegalArgumentException, error.toString());
    }

    private static void assertClosedOnce() {
        synchronized (PACKETS) {
            for (final TrackedPacket packet: PACKETS) assertEquals(1, packet.closes.get(), "closes of the packet at " + packet.timeMs());
        }
    }

    // THE SAME TRACK WITH A CONFIG, AND WITH WHAT AN ENCODER MAY CHANGE
    private static MediaInfo.Track configured(final MediaInfo.Track track) {
        final boolean flat = shallow && track.kind() != MediaType.AUDIO;
        return new MediaInfo.Track(track.index(), track.codec(), track.kind(), even ? track.width() + (track.width() & 1) : track.width(), track.height(), track.format(),
                flat ? 8 : track.bits(), flat ? Colorimetry.BT709 : track.color(), track.alpha(), track.cover(), track.fps(), track.frameCount(), track.repeat(),
                track.sampleRate(), track.channels(), track.bitrate(), track.language(), ByteBuffer.wrap(new byte[] { 1, 2, 3 }));
    }

    // FAKES
    public static final class TrackedPacket extends Packet {
        final AtomicInteger closes = new AtomicInteger();

        public TrackedPacket(final MediaInfo.Track track, final long timeMs) {
            super(track, ByteBuffer.allocate(1), timeMs, 0L, true);
            PACKETS.add(this);
        }

        @Override public void close() { this.closes.incrementAndGet(); }
    }

    public static final class IdleDecoder extends Decoder {
        public IdleDecoder(final MediaInfo.Track track) { super(track); }
        @Override public void packet(final Packet packet) { if (packet != null) packet.close(); }
        @Override public void flush() {}
        @Override public void close() {}
    }

    /** Gives a packet per picture, holding back as many as the test asks. */
    public static final class PictureEncoder extends Encoder {
        private final ArrayDeque<Long> times = new ArrayDeque<>();
        int drains, closes;

        PictureEncoder(final MediaInfo.Track track) { super(track, Encoding.DEFAULT); }

        public PictureEncoder(final MediaInfo.Track track, final Encoding encoding) throws IOException {
            super(track, encoding);
            if (refusing) throw new UnsupportedFormatException("No alpha");
            this.track = configured(track);
            PICTURES.add(this);
        }

        @Override
        public void frame(final IFrame frame) throws IOException {
            if (frame != null) this.times.add(this.timeUs(frame) / 1_000L);
            else {
                if (brokenDrain) throw new IOException("Broken drain");
                this.drains++;
            }
        }

        @Override
        public Packet packet() {
            return this.times.isEmpty() || (this.drains == 0 && this.times.size() <= hold) ? null : new TrackedPacket(this.track, this.times.poll());
        }

        @Override
        public void close() {
            this.closes++;
            if (brokenEncoderClose) throw new IllegalStateException("Broken close");
        }
    }

    public static final class SoundEncoder extends Encoder {
        private int held;
        int drains, closes;

        public SoundEncoder(final MediaInfo.Track track, final Encoding encoding) {
            super(track, encoding);
            this.track = configured(track);
            SOUNDS.add(this);
        }

        @Override
        public void samples(final Samples samples) {
            if (samples == null) this.drains++;
            else this.held++;
        }

        @Override
        public Packet packet() {
            if (this.held == 0 || (this.drains == 0 && this.held <= hold)) return null;
            this.held--;
            return new TrackedPacket(this.track, 0L);
        }

        @Override
        public void close() {
            this.closes++;
            if (brokenEncoderClose) throw new IllegalStateException("Broken close");
        }
    }

    /** Notes the calls of the base, failing in the one the test names. */
    public static final class MemoryMuxer extends Muxer {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> indexes = new ArrayList<>();
        final List<Long> times = new ArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch release;
        volatile String broken = "";
        List<MediaInfo.Track> header;

        public MemoryMuxer() { this(null, Encoding.DEFAULT); }
        public MemoryMuxer(final OutputStream target, final Encoding encoding) { super(FORMAT, encoding); }

        @Override
        protected void begin(final List<MediaInfo.Track> tracks) throws IOException {
            this.note("begin");
            this.header = List.copyOf(tracks);
        }

        @Override
        protected void write(final int index, final Packet packet) throws IOException {
            this.entered.countDown();
            if (this.release != null) try { this.release.await(); } catch (final InterruptedException e) { throw new IOException("Interrupted", e); }
            assertNotNull(this.header, "the header goes first");
            assertEquals(0, ((TrackedPacket) packet).closes.get(), "written before it is closed");
            this.note("write");
            this.indexes.add(index);
            this.times.add(packet.timeMs());
        }

        @Override protected void finish() throws IOException { this.note("finish"); }
        @Override protected void discard() throws IOException { this.note("discard"); }

        private void note(final String call) throws IOException {
            this.calls.add(call);
            if (!this.broken.equals(call)) return;
            if (call.equals("discard")) throw new IllegalStateException("Broken discard");
            throw new IOException("Broken " + call);
        }
    }
}
