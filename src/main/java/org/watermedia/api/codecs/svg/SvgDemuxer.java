package org.watermedia.api.codecs.svg;

import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Reads an SVG document, which is one packet. Its size is the intrinsic one downscaled until the larger side fits
 * {@link WaterMediaConfig.Codecs.Svg#maxSize}, never upscaled.
 */
public final class SvgDemuxer extends Demuxer {
    private ByteBuffer source;
    private SvgDocument document;
    private final MediaInfo info;
    private boolean delivered;

    /** Opens the SVG document that starts at the buffer's position, which is not moved. */
    public SvgDemuxer(final ByteBuffer source) throws IOException {
        this.source = source.slice();
        final SvgNode root = SvgParser.parse(new BufferStream(this.source.duplicate()));
        if (root == null || !root.tag().equals("svg")) throw new CodecException(DataTool.errCode(WaterMedia.ERR_SVGDEMUXER_ROOT) + "Failed to read the SVG document due to root that is not <svg>");
        this.document = new SvgDocument(root);

        final double iw = this.document.intrinsicWidth(), ih = this.document.intrinsicHeight();
        if (!(iw > 0 && ih > 0 && iw < Double.POSITIVE_INFINITY && ih < Double.POSITIVE_INFINITY)) throw new CodecException(DataTool.errCode(WaterMedia.ERR_SVGDEMUXER_SIZE) + "Failed to read the SVG document due to no resolvable size");
        // THE CONFIGURED SIDE CAN GO PAST WHAT A PICTURE MAY TAKE, SO THE PIXEL LIMIT SHRINKS IT FURTHER
        final double cap = Math.min(Limits.MAX_DIM, Math.max(1, WaterMediaConfig.codecs.svg.maxSize));
        final double fitted = Math.min(Math.max(iw, ih), cap) / Math.max(iw, ih);
        final double s = Math.min(fitted, Math.sqrt((Limits.MAX_PIXELS - 2.0 * Limits.MAX_DIM) / (iw * ih)));
        this.info = new MediaInfo(Muldex.SVG, 0L, List.of(new MediaInfo.Track(0, Codec.SVG, MediaType.IMAGE,
                Math.max(1, (int) Math.round(iw * s)), Math.max(1, (int) Math.round(ih * s)), PixelFormat.BGRA, 8,
                Colorimetry.SRGB, true, false, 0f, 1, 1, 0, 0, 0L, null, null)), null);
    }

    // PUBLIC API
    @Override public MediaInfo info() { return this.info; }

    // PROTECTED HOOKS
    @Override
    protected Packet read() {
        if (this.delivered) return null;
        this.delivered = true;
        return new DocumentPacket(this.info.video(), this.source, this.document);
    }

    @Override
    protected boolean move(final long timeMs) {
        this.delivered = false;
        return true;
    }

    // A CALLER THAT KEEPS THE CLOSED DEMUXER FOR ITS info() KEEPS NO FILE ALIVE
    @Override
    protected void free() {
        this.source = null;
        this.document = null;
    }

    // NESTED TYPES
    // THE WHOLE FILE WITH ITS PARSED DOCUMENT, SO THE DECODER NEVER PARSES IT AGAIN
    static final class DocumentPacket extends Packet {
        final SvgDocument document;

        private DocumentPacket(final MediaInfo.Track track, final ByteBuffer source, final SvgDocument document) {
            super(track, source, 0L, 0L, true);
            this.document = document;
        }
    }

    // MINIMAL InputStream VIEW OVER A ByteBuffer SO StAX READS THE DOCUMENT WITHOUT COPYING IT TO A byte[]
    private static final class BufferStream extends InputStream {
        private final ByteBuffer buffer;

        private BufferStream(final ByteBuffer buffer) { this.buffer = buffer; }

        @Override
        public int read() { return this.buffer.hasRemaining() ? this.buffer.get() & 0xFF : -1; }

        @Override
        public int read(final byte[] dst, final int off, final int len) {
            if (!this.buffer.hasRemaining()) return -1;
            final int n = Math.min(len, this.buffer.remaining());
            this.buffer.get(dst, off, n);
            return n;
        }
    }
}
