package org.watermedia;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies that the codec examples of the guide run against the public API alone: a picture and an animation without FFmpeg, and a
 * video that is recorded, described, read back by pictures, sound and packets, and changed of format.
 */
@DisplayName("API guide example")
public class ApiGuideExampleTest {
    @Test
    @DisplayName("A picture decodes in the layout asked for and its copy holds the same pixels")
    void picture(@TempDir final Path directory) throws IOException {
        // A 2x1 PPM OF ONE RED AND ONE GREEN PIXEL
        final byte[] header = "P6\n2 1\n255\n".getBytes(StandardCharsets.US_ASCII);
        final byte[] encoded = ByteBuffer.allocate(header.length + 6).put(header).put(new byte[] { -1, 0, 0, 0, -1, 0 }).array();
        final Path copy = directory.resolve("copy.png");
        final ImageData image = ApiGuideExample.picture(encoded, copy);
        assertEquals("2x1 RGBA of 1", image.width() + "x" + image.height() + " " + image.format() + " of " + image.frames().size());
        final byte[] red = new byte[4];
        image.frames().get(0).pixels().duplicate().get(red);
        assertEquals(0xFF0000FF, ByteBuffer.wrap(red).getInt());
        assertEquals(image.frames().get(0).pixels(), CodecsAPI.decode(copy, PixelFormat.RGBA).frames().get(0).pixels());
    }

    @Test
    @DisplayName("An animation keeps its frames, delays and repeats in its copy, and gives them by packets too")
    void animation(@TempDir final Path directory) throws IOException {
        // 2.png IS A 150x150 APNG OF 40 FRAMES
        final byte[] encoded = Fixtures.readAll(Fixtures.PNG_DIR.resolve("2.png"));
        final Path copy = directory.resolve("copy.png");
        final ImageData image = ApiGuideExample.picture(encoded, copy);
        final ImageData again = CodecsAPI.decode(copy);
        assertEquals(40, image.frames().size());
        assertEquals(40, again.frames().size());
        assertEquals(image.durationMs(), again.durationMs());
        assertEquals(image.repeat(), again.repeat());
        assertEquals(40, ApiGuideExample.packets(ByteBuffer.wrap(encoded)));
    }

    @Test
    @DisplayName("A recorded video tells its codecs, reads back and changes of format")
    void video(@TempDir final Path directory) throws IOException {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
        final List<ByteBuffer> pictures = new ArrayList<>();
        for (int i = 0; i < 30; i++) pictures.add(ByteBuffer.allocateDirect(320 * 180 * 4));
        final Path file = directory.resolve("clip.webm");
        assertEquals(List.of(), ApiGuideExample.record(file, pictures, ByteBuffer.allocateDirect(48_000 * 4)));
        assertEquals("VIDEO WEBM VP9 OPUS", ApiGuideExample.describe(file));

        final List<Frame> frames = new ArrayList<>();
        ApiGuideExample.frames(file, 500, frames::add);
        assertEquals("64x36 at 500", frames.get(0).width() + "x" + frames.get(0).height() + " at " + frames.get(0).timeMs());
        assertEquals(15, frames.size(), "the second half");

        final List<Samples> blocks = new ArrayList<>();
        ApiGuideExample.sound(Files.newInputStream(file), blocks::add);
        assertEquals(48_000, blocks.stream().mapToInt(Samples::count).sum(), 1_000.0);
        assertEquals(30, ApiGuideExample.packets(ByteBuffer.wrap(Files.readAllBytes(file))));

        final Path other = directory.resolve("clip.mkv");
        assertTrue(ApiGuideExample.convert(file, other));
        assertEquals("VIDEO MKV VP9 OPUS", ApiGuideExample.describe(other));
    }
}
