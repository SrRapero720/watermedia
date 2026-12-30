package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Warning;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies what travels between the codecs: packets, frames, sound, images, tracks, metadata and encoding settings. */
@DisplayName("Carriers")
public class CarriersTest {

    @Nested
    @DisplayName("Packet")
    class Packets {
        private final MediaInfo.Track track = MediaInfo.Track.video(0, Codec.VP8, 2, 2, 25f);

        @Test
        @DisplayName("It keeps what it was given and is decoded when it shows by default")
        void values() {
            final Packet packet = new Packet(this.track, ByteBuffer.allocate(3), 80L, 40L, true);
            assertSame(this.track, packet.track());
            assertEquals(80L, packet.timeMs());
            assertEquals(80L, packet.decodeMs());
            assertEquals(40L, packet.durationMs());
            assertTrue(packet.key());
            final Packet reordered = new Packet(this.track, ByteBuffer.allocate(3), 80L, 40L, 20L, false);
            assertEquals(80L, reordered.timeMs());
            assertEquals(40L, reordered.decodeMs());
            assertEquals(20L, reordered.durationMs());
            assertFalse(reordered.key());
            assertEquals(Frame.NO_TIME, new Packet(this.track, ByteBuffer.allocate(1), Frame.NO_TIME, 0L, true).decodeMs());
        }

        @Test
        @DisplayName("Its data is a read-only view of the same bytes, each call with its own position")
        void sharedView() {
            final ByteBuffer source = ByteBuffer.wrap(new byte[] { 9, 1, 2, 3 }).position(1);
            final Packet packet = new Packet(this.track, source, 0L, 0L, true);
            final ByteBuffer first = packet.data();
            assertTrue(first.isReadOnly());
            assertEquals(3, first.remaining());
            assertEquals(1, first.get());
            assertEquals(3, packet.data().remaining(), "moving one view must not move the next");
            assertEquals(1, source.position(), "the source must not move");
            source.put(2, (byte) 42);
            assertEquals(42, first.get(), "the bytes are shared, not copied");
        }

        @Test
        @DisplayName("Closing twice does nothing")
        void doubleClose() {
            final Packet packet = new Packet(this.track, ByteBuffer.allocate(1), 0L, 0L, true);
            packet.close();
            packet.close();
        }
    }

    @Nested
    @DisplayName("Frame and Samples")
    class Pictures {

        @Test
        @DisplayName("Frame.of is an 8-bit sRGB picture without time")
        void frameOf() {
            final ByteBuffer pixels = ByteBuffer.allocate(8);
            final Frame frame = Frame.of(pixels, 2, 1, PixelFormat.RGBA);
            assertEquals(2, frame.width());
            assertEquals(1, frame.height());
            assertEquals(PixelFormat.RGBA, frame.format());
            assertEquals(8, frame.bits());
            assertEquals(Colorimetry.SRGB, frame.color());
            assertEquals(Frame.NO_TIME, frame.timeMs());
            assertEquals(0L, frame.durationMs());
            assertEquals(8, frame.pixels().remaining());
        }

        @Test
        @DisplayName("A frame in RAM downloads to itself and -1 is a real time")
        void download() {
            final Frame frame = Frame.of(ByteBuffer.allocate(4), 1, 1, PixelFormat.BGRA);
            assertSame(frame, frame.download());
            assertEquals(Long.MIN_VALUE, Frame.NO_TIME);
        }

        @Test
        @DisplayName("Samples count per channel from the position of the buffer")
        void samplesCount() {
            final Samples samples = Samples.of(ByteBuffer.allocate(4 + 40).position(4), SampleType.S16, 48_000, 2);
            assertEquals(Frame.NO_TIME, samples.timeMs());
            assertEquals(10, samples.count());
            assertEquals(5, new Samples(ByteBuffer.allocate(40), SampleType.FLT, 48_000, 2, 7L).count());
            assertEquals(40, Samples.of(ByteBuffer.allocate(40), SampleType.U8, 8_000, 1).count());
            assertEquals(0, Samples.of(ByteBuffer.allocate(0), SampleType.DBL, 8_000, 8).count());
        }
    }

    @Nested
    @DisplayName("ImageData")
    class Images {

        @Test
        @DisplayName("of takes the size, the layout and the duration from the frames")
        void of() {
            final ImageData image = ImageData.of(List.of(frame(2, 1, PixelFormat.RGBA, 0L, 40L), frame(2, 1, PixelFormat.RGBA, 40L, 60L)), 3);
            assertEquals(2, image.width());
            assertEquals(1, image.height());
            assertEquals(PixelFormat.RGBA, image.format());
            assertEquals(100L, image.durationMs());
            assertEquals(3, image.repeat());
            assertEquals(0, ImageData.REPEAT_FOREVER);
        }

        @Test
        @DisplayName("It takes at least one frame, all of one size and layout")
        void refused() {
            assertThrows(IllegalArgumentException.class, () -> ImageData.of(List.of(), 1));
            final Frame first = frame(2, 1, PixelFormat.RGBA, 0L, 40L);
            assertThrows(IllegalArgumentException.class, () -> ImageData.of(List.of(first, frame(1, 2, PixelFormat.RGBA, 40L, 40L)), 1));
            assertThrows(IllegalArgumentException.class, () -> ImageData.of(List.of(first, frame(2, 1, PixelFormat.BGRA, 40L, 40L)), 1));
        }

        @Test
        @DisplayName("Null format, negative duration and negative play count are refused")
        void refusedValues() {
            final List<Frame> frames = List.of(frame(1, 1, PixelFormat.BGRA, 0L, 0L));
            assertThrows(IllegalArgumentException.class, () -> new ImageData(frames, 1, 1, null, 0L, 1));
            assertThrows(IllegalArgumentException.class, () -> new ImageData(frames, 1, 1, PixelFormat.BGRA, -1L, 1));
            assertThrows(IllegalArgumentException.class, () -> new ImageData(frames, 1, 1, PixelFormat.BGRA, 0L, -1));
        }

        @Test
        @DisplayName("Its list is its own")
        void ownList() {
            final List<Frame> frames = new ArrayList<>(List.of(frame(1, 1, PixelFormat.BGRA, 0L, 0L)));
            final ImageData image = ImageData.of(frames, 1);
            frames.clear();
            assertEquals(1, image.frames().size());
            assertThrows(UnsupportedOperationException.class, () -> image.frames().clear());
        }
    }

    @Nested
    @DisplayName("MediaInfo")
    class Info {

        @Test
        @DisplayName("video() skips covers and audio() gives the first sound")
        void mainTracks() {
            final MediaInfo.Track cover = new MediaInfo.Track(0, Codec.JPEG, MediaType.IMAGE, 9, 9, PixelFormat.BGRA, 8, Colorimetry.SRGB,
                    false, true, 0f, 1, 1, 0, 0, 0L, null, null);
            final MediaInfo.Track video = MediaInfo.Track.video(1, Codec.H264, 64, 48, 25f);
            final MediaInfo.Track audio = MediaInfo.Track.audio(2, Codec.AAC, 48_000, 2);
            final MediaInfo.Track dub = MediaInfo.Track.audio(3, Codec.AAC, 48_000, 2);
            final MediaInfo info = new MediaInfo(Muldex.MP4, 1_000L, List.of(cover, video, audio, dub), MediaMetadata.EMPTY);
            assertSame(video, info.video());
            assertSame(audio, info.audio());
            assertEquals(4, info.tracks().size());
            final MediaInfo song = new MediaInfo(Muldex.MP3, 0L, List.of(cover), MediaMetadata.EMPTY);
            assertNull(song.video(), "a cover is not the main picture");
            assertNull(song.audio());
        }

        @Test
        @DisplayName("An image track is a main picture too")
        void imageTrack() {
            final MediaInfo.Track image = new MediaInfo.Track(0, Codec.PNG, MediaType.IMAGE, 9, 9, PixelFormat.BGRA, 8, Colorimetry.SRGB,
                    true, false, 0f, 1, 1, 0, 0, 0L, null, null);
            assertSame(image, new MediaInfo(Muldex.PNG, 0L, List.of(image), MediaMetadata.EMPTY).video());
        }

        @Test
        @DisplayName("It keeps its own tracks and a frozen copy of the metadata")
        void snapshot() {
            final List<MediaInfo.Track> tracks = new ArrayList<>(List.of(MediaInfo.Track.audio(0, Codec.AAC, 48_000, 2)));
            final MediaMetadata metadata = new MediaMetadata().title("Before");
            final MediaInfo info = new MediaInfo(Muldex.M4A, 0L, tracks, metadata);
            tracks.clear();
            metadata.title("After");
            assertEquals(1, info.tracks().size());
            assertThrows(UnsupportedOperationException.class, () -> info.tracks().clear());
            assertEquals("Before", info.metadata().title());
            assertThrows(RuntimeException.class, () -> info.metadata().title("Mine"));
        }

        @Test
        @DisplayName("Track.video and Track.audio leave the other fields at zero")
        void shortTracks() {
            final MediaInfo.Track video = MediaInfo.Track.video(1, Codec.VP9, 64, 48, 29.97f);
            assertEquals(1, video.index());
            assertEquals(Codec.VP9, video.codec());
            assertEquals(MediaType.VIDEO, video.kind());
            assertEquals(64, video.width());
            assertEquals(48, video.height());
            assertEquals(29.97f, video.fps());
            assertEquals(8, video.bits());
            assertEquals(Colorimetry.SRGB, video.color());
            assertFalse(video.cover());
            assertEquals(0, video.sampleRate());
            assertEquals(0, video.channels());
            assertEquals(0L, video.bitrate());
            assertNull(video.config());

            final MediaInfo.Track audio = MediaInfo.Track.audio(2, Codec.OPUS, 48_000, 6);
            assertEquals(MediaType.AUDIO, audio.kind());
            assertEquals(48_000, audio.sampleRate());
            assertEquals(6, audio.channels());
            assertEquals(0, audio.width());
            assertEquals(0, audio.height());
            assertEquals(0f, audio.fps());
            assertNull(audio.format());
            assertNull(audio.color());
        }

        @Test
        @DisplayName("config() is a read-only view each caller may move")
        void config() {
            final byte[] bytes = { 1, 2, 3 };
            final MediaInfo.Track track = new MediaInfo.Track(0, Codec.H264, MediaType.VIDEO, 2, 2, PixelFormat.YUV420P, 8, Colorimetry.BT709,
                    false, false, 25f, 0, 0, 0, 0, 0L, "es", ByteBuffer.wrap(bytes));
            final ByteBuffer view = track.config();
            assertTrue(view.isReadOnly());
            view.position(3);
            assertEquals(3, track.config().remaining());
            bytes[0] = 7;
            assertEquals(7, track.config().get(), "config is shared, not copied");
            assertEquals("es", track.language());
        }
    }

    @Nested
    @DisplayName("Encoding")
    class Settings {

        @Test
        @DisplayName("DEFAULT is quality 50, software, VERYFAST and endless")
        void defaults() {
            assertEquals(50, Encoding.DEFAULT.qualityOrDefault());
            assertEquals(-1, Encoding.DEFAULT.quality());
            assertEquals(0L, Encoding.DEFAULT.bitrate());
            assertEquals(Encoding.Effort.VERYFAST, Encoding.DEFAULT.effort());
            assertFalse(Encoding.DEFAULT.hardware());
            assertFalse(Encoding.DEFAULT.lossless());
            assertFalse(Encoding.DEFAULT.alpha());
            assertEquals(-1, Encoding.DEFAULT.repeat());
            assertEquals(10, Encoding.Effort.values().length);
        }

        @Test
        @DisplayName("Quality and bitrate exclude each other, the last one wins")
        void lastWins() {
            final Encoding bitrate = Encoding.DEFAULT.quality(80).bitrate(2_000_000L);
            assertEquals(2_000_000L, bitrate.bitrate());
            assertEquals(-1, bitrate.quality());
            final Encoding quality = bitrate.quality(0);
            assertEquals(0, quality.quality());
            assertEquals(0, quality.qualityOrDefault());
            assertEquals(0L, quality.bitrate());
        }

        @Test
        @DisplayName("Every setting returns another instance and keeps the rest")
        void immutable() {
            final Encoding all = Encoding.DEFAULT.quality(70).audioBitrate(96_000L).fps(30f).effort(Encoding.Effort.SLOW)
                    .hardware(true).lossless(true).alpha(true).repeat(4);
            assertEquals(70, all.quality());
            assertEquals(96_000L, all.audioBitrate());
            assertEquals(30f, all.fps());
            assertEquals(Encoding.Effort.SLOW, all.effort());
            assertTrue(all.hardware());
            assertTrue(all.lossless());
            assertTrue(all.alpha());
            assertEquals(4, all.repeat());
            assertEquals(-1, Encoding.DEFAULT.quality());
            assertFalse(Encoding.DEFAULT.hardware());
        }

        @Test
        @DisplayName("Quality goes from 0 to 100")
        void range() {
            assertEquals(100, Encoding.DEFAULT.quality(100).quality());
            assertThrows(IllegalArgumentException.class, () -> Encoding.DEFAULT.quality(101));
            assertThrows(IllegalArgumentException.class, () -> Encoding.DEFAULT.quality(-1));
        }

        @Test
        @DisplayName("It keeps a frozen copy of the metadata")
        void metadata() {
            final MediaMetadata metadata = new MediaMetadata().title("Before");
            final Encoding encoding = Encoding.DEFAULT.metadata(metadata);
            metadata.title("After");
            assertEquals("Before", encoding.metadata().title());
            assertThrows(RuntimeException.class, () -> encoding.metadata().title("Mine"));
        }
    }

    @Nested
    @DisplayName("MediaMetadata")
    class Metadata {

        @Test
        @DisplayName("Album, genre and language are trimmed, and blank clears them")
        void text() {
            final MediaMetadata metadata = new MediaMetadata();
            assertTrue(metadata.empty());
            assertSame(metadata, metadata.album("  Disco "));
            metadata.genre(" Salsa").language("es ");
            assertEquals("Disco", metadata.album());
            assertEquals("Salsa", metadata.genre());
            assertEquals("es", metadata.language());
            assertFalse(metadata.empty());
            metadata.album(" ").genre(null).language("");
            assertNull(metadata.album());
            assertNull(metadata.genre());
            assertNull(metadata.language());
            assertTrue(metadata.empty());
        }

        @Test
        @DisplayName("Its lists and its map start empty, never null, and EMPTY refuses every change")
        void startsEmpty() {
            final MediaMetadata metadata = new MediaMetadata();
            assertEquals(List.of(), metadata.authors());
            assertEquals(List.of(), metadata.comments());
            assertEquals(Map.of(), metadata.values());
            assertThrows(UnsupportedOperationException.class, () -> MediaMetadata.EMPTY.title("x"));
            assertThrows(UnsupportedOperationException.class, () -> MediaMetadata.EMPTY.author("x"));
            assertThrows(UnsupportedOperationException.class, () -> MediaMetadata.EMPTY.put("k", "v"));
        }

        @Test
        @DisplayName("Blank and empty values are dropped and the ones kept are trimmed")
        void dropsBlanks() {
            final MediaMetadata metadata = new MediaMetadata().title("  ").author("  ").put("blank", "  ").put("bytes", new byte[0]).put("list", List.of());
            assertNull(metadata.title());
            assertEquals(List.of(), metadata.authors());
            assertEquals(Map.of(), metadata.values());
            assertTrue(metadata.empty());
            metadata.title(" Hello ").author("Jane").put("k", "v");
            assertEquals("Hello", metadata.title());
            assertEquals(List.of("Jane"), metadata.authors());
            assertEquals("v", metadata.value("k"));
            assertFalse(metadata.empty());
        }

        @Test
        @DisplayName("Control characters and direction overrides are dropped from the texts, tabs and line feeds stay")
        void dropsControls() {
            // BUILT FROM CODE POINTS SO THE SOURCE FILE ITSELF CARRIES NO DIRECTION OVERRIDE
            final char override = (char) 0x202E, pop = (char) 0x202C;
            final MediaMetadata metadata = new MediaMetadata().title("\u001B[31mRed\u001B[0m title\r").author(override + "evil" + pop + " name").comment("line one\nline\ttwo\u0085");
            assertEquals("[31mRed[0m title", metadata.title());
            assertEquals(List.of("evil name"), metadata.authors());
            assertEquals(List.of("line one\nline\ttwo"), metadata.comments());
            assertNull(new MediaMetadata().title("\u0000\u001B" + override).title());
            // DIRECTION MARKS (ARABIC LETTER MARK, LRM, RLM) AND THE LINE AND PARAGRAPH SEPARATORS A LOG WOULD BREAK ON
            final String marks = "" + (char) 0x061C + (char) 0x200E + (char) 0x200F + (char) 0x2028 + (char) 0x2029;
            assertEquals("ab", new MediaMetadata().description("a" + marks + "b").description());
        }

        @Test
        @DisplayName("Each new field alone makes it not empty")
        void notEmpty() {
            assertFalse(new MediaMetadata().album("a").empty());
            assertFalse(new MediaMetadata().genre("a").empty());
            assertFalse(new MediaMetadata().language("a").empty());
            assertFalse(new MediaMetadata().rotation(90).empty());
            assertFalse(new MediaMetadata().put(MediaMetadata.METAKEY_SPHERICAL, true).empty());
        }

        @Test
        @DisplayName("Rotation is a clockwise quarter from 0 to 270")
        void rotation() {
            final int[][] cases = { { 0, 0 }, { 90, 90 }, { 180, 180 }, { 270, 270 }, { 360, 0 }, { 450, 90 }, { -90, 270 }, { -180, 180 },
                    { 44, 0 }, { 46, 90 }, { 359, 0 }, { -1, 0 }, { -89, 270 } };
            for (final int[] pair: cases) assertEquals(pair[1], new MediaMetadata().rotation(pair[0]).rotation(), pair[0] + " degrees");
        }

        @Test
        @DisplayName("frozen() is a snapshot with every field that refuses changes")
        void frozen() {
            final MediaMetadata metadata = new MediaMetadata().album("a").genre("g").language("l").rotation(90).author("one")
                    .put(MediaMetadata.METAKEY_STEREO, "left_right");
            final MediaMetadata frozen = metadata.frozen();
            metadata.album("b").genre("b").language("b").rotation(180).author("two").put(MediaMetadata.METAKEY_STEREO, "top_bottom");
            assertEquals("a", frozen.album());
            assertEquals("g", frozen.genre());
            assertEquals("l", frozen.language());
            assertEquals(90, frozen.rotation());
            assertEquals(List.of("one"), frozen.authors());
            assertEquals("left_right", frozen.value(MediaMetadata.METAKEY_STEREO));
            assertThrows(RuntimeException.class, () -> frozen.album("x"));
            assertThrows(RuntimeException.class, () -> frozen.genre("x"));
            assertThrows(RuntimeException.class, () -> frozen.language("x"));
            assertThrows(RuntimeException.class, () -> frozen.rotation(90));
            assertThrows(RuntimeException.class, () -> frozen.put("k", "v"));
            assertThrows(RuntimeException.class, () -> MediaMetadata.EMPTY.album("x"));
            assertTrue(MediaMetadata.EMPTY.empty());
        }
    }

    @Nested
    @DisplayName("Colorimetry and Warning")
    class Utils {

        @Test
        @DisplayName("SRGB is full-range RGB and BT709 is limited-range video")
        void constants() {
            assertEquals(Colorimetry.Matrix.RGB, Colorimetry.SRGB.matrix());
            assertTrue(Colorimetry.SRGB.full());
            assertEquals(Colorimetry.Transfer.SDR, Colorimetry.SRGB.transfer());
            assertEquals(Colorimetry.Matrix.BT709, Colorimetry.BT709.matrix());
            assertFalse(Colorimetry.BT709.full());
            assertFalse(Colorimetry.BT709.wide());
        }

        @Test
        @DisplayName("An untagged RGB picture has the color of images")
        void guessRgb() {
            for (final PixelFormat format: List.of(PixelFormat.RGB, PixelFormat.RGBA, PixelFormat.BGRA))
                assertEquals(Colorimetry.SRGB, Colorimetry.guess(format, 640, 480), format.name());
        }

        @Test
        @DisplayName("An untagged YUV picture is BT.601 in SD and BT.709 in HD")
        void guess() {
            assertEquals(Colorimetry.Matrix.BT709, Colorimetry.guess(PixelFormat.YUV420P, 1_920, 1_080).matrix());
            assertEquals(Colorimetry.Matrix.BT601, Colorimetry.guess(PixelFormat.YUV420P, 640, 480).matrix());
            assertNotNull(Colorimetry.guess(null, 640, 480));
        }

        @Test
        @DisplayName("A warning is its code and its message")
        void warning() {
            final Warning warning = new Warning(4_000, "Odd size");
            assertEquals(4_000, warning.code());
            assertEquals("Odd size", warning.message());
        }
    }

    // UTILITY
    private static Frame frame(final int width, final int height, final PixelFormat format, final long timeMs, final long durationMs) {
        final ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
        return new Frame(pixels, width, height, format, 8, Colorimetry.SRGB, timeMs, durationMs);
    }
}
