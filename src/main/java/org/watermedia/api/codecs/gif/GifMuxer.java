package org.watermedia.api.codecs.gif;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.gif.ScreenDescriptor;
import org.watermedia.tools.DataTool;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Writes the pictures of {@link GifEncoder} as a GIF89a, still or animated, as they come, up to 4096 of them. */
public final class GifMuxer extends Muxer {
    private static final byte[] SIGNATURE = "GIF89a".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NETSCAPE = "NETSCAPE2.0".getBytes(StandardCharsets.US_ASCII);
    private static final int EXTENSION_INTRODUCER = 0x21;
    private static final int APPLICATION_LABEL = 0xFF;
    private static final int COMMENT_LABEL = 0xFE;
    private static final int TRAILER = 0x3B;
    private static final int COLOR_RESOLUTION = 8;
    private static final int SUB_BLOCK_BYTES = 255;
    private static final int OUTPUT_BUFFER_BYTES = 64 << 10;

    private final OutputStream out;
    private final OutputStream sink;
    private MediaInfo.Track track;
    private int pictures;

    /** Creates a muxer into the stream, which it closes at the end. */
    public GifMuxer(final OutputStream out, final Encoding encoding) {
        super(Muldex.GIF, encoding);
        if (out == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_GIF_MUXER_NULL_OUT) + "Failed to create the muxer due to null output stream");
        this.out = out;
        this.sink = new BufferedOutputStream(out, OUTPUT_BUFFER_BYTES);
    }

    // PROTECTED HOOKS
    @Override
    protected void begin(final List<MediaInfo.Track> tracks) { this.track = tracks.get(0); }

    @Override
    protected void write(final int index, final Packet packet) throws IOException {
        if (!(packet instanceof final GifEncoder.Picture picture)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_GIF_MUXER_PACKET) + "Failed to write the packet, GIF only takes the ones of its own encoder");
        if (this.pictures == Limits.MAX_FRAMES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_MUXER_FRAMES) + "Failed to write the packet, a GIF takes at most " + Limits.MAX_FRAMES + " pictures");
        // THE HEADER WAITS FOR THE FIRST PICTURE, WHICH KNOWS WHETHER ANOTHER ONE FOLLOWS
        if (this.pictures++ == 0) this.header(!picture.still);
        this.sink.write(picture.bytes);
    }

    @Override
    protected void finish() throws IOException {
        if (this.pictures == 0) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_GIF_MUXER_NO_FRAMES) + "Failed to finish the GIF encoding due to no frames, at least one is needed");
        this.sink.write(TRAILER);
        this.sink.flush();
        this.out.close();
    }

    @Override
    protected void discard() throws IOException { this.out.close(); }

    // THE PACKETS OF A DEMUXER LEAN ON THE GLOBAL PALETTE OF THEIR FILE, WHICH THIS ONE DOES NOT WRITE
    @Override
    protected boolean carries(final MediaInfo.Track source) { return false; }

    // PRIVATE HELPERS
    // WRITES THE SIGNATURE AND THE LOGICAL SCREEN, THE NETSCAPE LOOP WHEN AN ANIMATION DOES NOT PLAY JUST ONCE AND THE METADATA
    private void header(final boolean animated) throws IOException {
        this.sink.write(SIGNATURE);
        this.sink.write(new ScreenDescriptor(this.track.width(), this.track.height(), false, COLOR_RESOLUTION, false, 0, 0, 0).toBytes());
        if (animated && this.encoding.repeat() != 1) {
            // NETSCAPE COUNTS THE LOOPS AFTER THE FIRST PLAY, 0 MEANING FOREVER AS IN repeat
            final int loops = Math.max(0, this.encoding.repeat() - 1);
            this.sink.write(EXTENSION_INTRODUCER);
            this.sink.write(APPLICATION_LABEL);
            this.sink.write(NETSCAPE.length);
            this.sink.write(NETSCAPE);
            this.sink.write(new byte[] { 3, 1, (byte) loops, (byte) (loops >> 8), 0 });
        }

        final MediaMetadata metadata = this.encoding.metadata();
        this.comment("Title: ", metadata.title());
        for (final String author: metadata.authors()) this.comment("Author: ", author);
        this.comment("Description: ", metadata.description());
        this.comment("Copyright: ", metadata.copyright());
        this.comment("Creation Time: ", metadata.creationTime());
        this.comment("Software: ", metadata.software());
        for (final String comment: metadata.comments()) this.comment("", comment);
    }

    // ONE COMMENT EXTENSION. GIF NAMES NO CHARSET: LATIN-1 IS WHAT READERS ASSUME, AND UTF-8 KEEPS WHAT IT CANNOT HOLD
    private void comment(final String label, final String value) throws IOException {
        if (value == null) return;
        final String text = label + value;
        final byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1.newEncoder().canEncode(text) ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
        this.sink.write(EXTENSION_INTRODUCER);
        this.sink.write(COMMENT_LABEL);
        for (int at = 0; at < bytes.length; at += SUB_BLOCK_BYTES) {
            final int length = Math.min(SUB_BLOCK_BYTES, bytes.length - at);
            this.sink.write(length);
            this.sink.write(bytes, at, length);
        }
        this.sink.write(0);
    }
}
