package org.watermedia.api.codecs.dds;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.BcBlocks;
import org.watermedia.test.support.DdsFixture;
import org.watermedia.test.support.MediaBootstrap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link DdsMuxer} by reading back what it writes: header, blocks and delays of still and animated textures, the
 * copy of blocks made elsewhere, the limits of the reader, its contract, and a round trip from the pixels when ISPC is there.
 */
@DisplayName("DDS muxer")
public class DdsMuxerTest {

    // UTILITY
    // COPIES BLOCKS MADE ELSEWHERE THROUGH THE PUBLIC ROUTE
    private static byte[] copy(final PixelFormat format, final int width, final int height, final long[] delays, final byte[]... frames) throws IOException {
        final Target out = new Target();
        try (final DdsMuxer muxer = new DdsMuxer(out, null)) {
            final MediaInfo.Track track = muxer.track(MediaInfo.Track.video(0, format.name(), width, height, 30f));
            long timeMs = 0L;
            for (int f = 0; f < frames.length; f++) {
                muxer.packet(new Packet(track, ByteBuffer.wrap(frames[f]), timeMs, delays[f], true));
                timeMs += delays[f];
            }
            assertEquals(0, out.size(), "the header needs the count, so nothing is written before the end");
        }
        assertEquals(1, out.closes, "the stream closes once");
        return out.toByteArray();
    }

    private static byte[] noise(final PixelFormat format, final int width, final int height, final int seed) {
        final byte[] blocks = new byte[(int) format.frameBytes(width, height, 8)];
        new Random(seed).nextBytes(blocks);
        return blocks;
    }

    private static byte[] bytes(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.remaining()];
        buffer.duplicate().get(bytes);
        return bytes;
    }

    // THE HEADER OF THE FIXTURE PLUS THE BYTES OF ONE PICTURE, WHICH IT LEAVES AT ZERO
    private static byte[] header(final PixelFormat format, final int width, final int height, final int count) {
        final byte[] header = DdsFixture.write(width, height, format, count);
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(20, (int) format.frameBytes(width, height, 8));
        return header;
    }

    // TESTS
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = PixelFormat.class, names = { "BC1", "BC3", "BC7" })
    @DisplayName("An animation keeps its blocks and delays")
    void animation(final PixelFormat format) throws IOException {
        final byte[][] frames = { noise(format, 37, 22, 1), noise(format, 37, 22, 2), noise(format, 37, 22, 3) };
        final long[] delays = { 40L, 1_000_000L, 33L };
        final byte[] file = copy(format, 37, 22, delays, frames);
        assertArrayEquals(header(format, 37, 22, 3), Arrays.copyOf(file, DdsHeader.BYTES), "header");
        assertArrayEquals(DdsFixture.writeFooter(delays), Arrays.copyOfRange(file, file.length - 36, file.length), "footer");

        final ImageData image = CodecsAPI.decode(file);
        assertEquals("37x22 " + format + " 3", image.width() + "x" + image.height() + " " + image.format() + " " + image.frames().size());
        assertEquals(1_000_073L, image.durationMs());
        for (int f = 0; f < frames.length; f++) {
            assertArrayEquals(frames[f], bytes(image.frames().get(f).pixels()), "blocks of picture " + f);
            assertEquals(delays[f], image.frames().get(f).durationMs(), "delay of picture " + f);
        }
    }

    @Test
    @DisplayName("A still texture is a plain DDS without delays")
    void still() throws IOException {
        final byte[] blocks = noise(PixelFormat.BC7, 8, 8, 1);
        final byte[] file = copy(PixelFormat.BC7, 8, 8, new long[] { 33L }, blocks);
        assertEquals(DdsHeader.BYTES + blocks.length, file.length, "nothing follows the blocks");
        assertArrayEquals(header(PixelFormat.BC7, 8, 8, 1), Arrays.copyOf(file, DdsHeader.BYTES), "header");
        final ImageData image = CodecsAPI.decode(file);
        assertEquals(1, image.frames().size());
        assertEquals(0L, image.durationMs(), "a still picture has no delay");
    }

    @Test
    @DisplayName("A muxer over a file writes the same bytes as one over a stream, picture by picture, and an abort closes the file")
    void overFile(@TempDir final Path folder) throws IOException {
        for (int count = 1; count <= 3; count += 2) {
            final byte[][] frames = new byte[count][];
            final long[] delays = new long[count];
            for (int f = 0; f < count; f++) {
                frames[f] = noise(PixelFormat.BC3, 37, 22, f);
                delays[f] = 40L + f;
            }
            final Path file = folder.resolve(count + ".dds");
            try (final DdsMuxer muxer = new DdsMuxer(FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE), null)) {
                final MediaInfo.Track track = muxer.track(MediaInfo.Track.video(0, Codec.BC3, 37, 22, 30f));
                for (int f = 0; f < count; f++) {
                    muxer.packet(new Packet(track, ByteBuffer.wrap(frames[f]), f * 50L, delays[f], true));
                    assertEquals(DdsHeader.BYTES + (f + 1L) * frames[f].length, Files.size(file), "picture " + f + " is on disk");
                }
            }
            assertArrayEquals(copy(PixelFormat.BC3, 37, 22, delays, frames), Files.readAllBytes(file), count + " pictures");
        }
        final FileChannel dropped = FileChannel.open(folder.resolve("dropped.dds"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        new DdsMuxer(dropped, null).abort();
        assertFalse(dropped.isOpen(), "the caller can delete it");
        assertThrows(IllegalArgumentException.class, () -> new DdsMuxer((FileChannel) null, null));
    }

    @Test
    @DisplayName("Packets of another size, too many of them and a file past 512 MiB are refused")
    void limits() throws IOException {
        final DdsMuxer wrong = new DdsMuxer(new Target(), null);
        final MediaInfo.Track small = wrong.track(MediaInfo.Track.video(0, Codec.BC1, 4, 4, 30f));
        assertThrows(IllegalArgumentException.class, () -> wrong.packet(new Packet(small, ByteBuffer.allocate(16), 0L, 1L, true)), "two blocks for one");
        wrong.abort();

        final Target out = new Target();
        final DdsMuxer many = new DdsMuxer(out, null);
        final MediaInfo.Track track = many.track(MediaInfo.Track.video(0, Codec.BC1, 4, 4, 30f));
        for (int f = 0; f < 4_096; f++) many.packet(new Packet(track, ByteBuffer.allocate(8), f, 1L, true));
        assertThrows(CodecException.class, () -> many.packet(new Packet(track, ByteBuffer.allocate(8), 4_096L, 1L, true)), "picture 4097");
        many.close();
        assertEquals(0, out.size(), "the failed file is dropped");
        assertEquals(1, out.closes, "and its stream closed");

        final DdsMuxer refusing = new DdsMuxer(new Target(), null);
        assertThrows(IllegalArgumentException.class, () -> refusing.track(MediaInfo.Track.video(0, Codec.BC7, 16_385, 4, 30f)), "a side the reader refuses");
        assertThrows(IllegalArgumentException.class, () -> refusing.track(MediaInfo.Track.video(0, Codec.PNG, 4, 4, 30f)), "a codec that is not BCn");
        refusing.abort();

        assumeTrue(Runtime.getRuntime().maxMemory() > 800L << 20, "512 MiB of blocks need a larger heap");
        final DdsMuxer huge = new DdsMuxer(new Target(), null);
        final MediaInfo.Track wall = huge.track(MediaInfo.Track.video(0, Codec.BC7, 16_384, 4_096, 30f));
        final ByteBuffer blocks = ByteBuffer.allocateDirect(64 << 20);
        for (int f = 0; f < 8; f++) huge.packet(new Packet(wall, blocks, f, 1L, true));
        final String message = assertThrows(CodecException.class, () -> huge.packet(new Packet(wall, blocks, 8L, 1L, true)), "576 MiB").getMessage();
        assertTrue(message.contains("512 MiB"), message);
        huge.abort();
    }

    @Test
    @DisplayName("A null stream is refused, and closing without pictures throws and closes the stream")
    void empty() {
        assertThrows(IllegalArgumentException.class, () -> new DdsMuxer((OutputStream) null, null));
        final Target out = new Target();
        final DdsMuxer muxer = new DdsMuxer(out, null);
        muxer.track(MediaInfo.Track.video(0, Codec.BC1, 4, 4, 30f));
        assertThrows(IllegalStateException.class, muxer::close);
        assertThrows(IllegalStateException.class, muxer::finish);
        assertEquals(0, out.size());
        assertEquals(1, out.closes);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = PixelFormat.class, names = { "BC1", "BC3", "BC7" })
    @DisplayName("Two seconds of pixels at 60 fps come back close and with their exact length")
    void roundTrip(final PixelFormat format) throws IOException {
        MediaBootstrap.client();
        assumeTrue(Ispc.available(), "ISPC has no natives here");
        final Encoding encoding = Encoding.DEFAULT.effort(Encoding.Effort.ULTRAFAST);
        final Target out = new Target();
        final DdsMuxer muxer = new DdsMuxer(out, encoding);
        final byte[][] pictures = new byte[120][16 * 16 * 4];
        try (final BcEncoder encoder = new BcEncoder(MediaInfo.Track.video(0, format.name(), 16, 16, 60f), encoding)) {
            muxer.begin(List.of(encoder.track()));
            for (int f = 0; f <= pictures.length; f++) {
                if (f < pictures.length) for (int i = 0; i < pictures[f].length; i++) pictures[f][i] = (byte) (i % 4 == 3 ? 255 : i / 4 % 16 * 8 + f);
                encoder.frame(f < pictures.length ? Frame.of(ByteBuffer.wrap(pictures[f]), 16, 16, PixelFormat.RGBA) : null);
                for (Packet packet; (packet = encoder.packet()) != null; packet.close()) muxer.write(0, packet);
            }
        }
        muxer.finish();
        final ImageData image = CodecsAPI.decode(out.toByteArray());
        assertEquals(2_000L, image.durationMs(), "the rounding never drifts");
        for (int f = 0; f < pictures.length; f++) {
            assertEquals(Math.round(f * 1_000 / 60.0), image.frames().get(f).timeMs(), "time of picture " + f);
            final byte[] decoded = BcBlocks.decode(image.frames().get(f).pixels(), format, 16, 16);
            for (int i = 0; i < decoded.length; i++) assertEquals(pictures[f][i] & 0xFF, decoded[i] & 0xFF, 16, "picture " + f + " byte " + i);
        }
    }

    // NESTED TYPES
    private static final class Target extends ByteArrayOutputStream {
        private int closes;

        @Override
        public void close() { this.closes++; }
    }
}
