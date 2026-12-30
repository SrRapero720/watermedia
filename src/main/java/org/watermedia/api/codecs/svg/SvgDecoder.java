package org.watermedia.api.codecs.svg;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.CanvasDecoder;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.svg.SvgDemuxer.DocumentPacket;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/** Rasterizes SVG documents, one per packet, into BGRA at the size of the track. */
public final class SvgDecoder extends CanvasDecoder {
    private final ArrayDeque<Packet> pending = new ArrayDeque<>();
    private SvgDocument drawn; // WHAT out SHOWS: A DOCUMENT NEVER CHANGES, SO A REPLAY DOES NOT RASTERIZE IT AGAIN
    private ByteBuffer out;
    private boolean closed;

    /** Creates a decoder that needs nothing but the packets of the track. */
    public SvgDecoder(final MediaInfo.Track track) {
        super(track);
        if (!Limits.fits(track.width(), track.height()))
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SVGDECODER_DIMENSIONS) + "Failed to create the SVG decoder due to invalid size: " + track.width() + "x" + track.height());
    }

    // PUBLIC API
    @Override
    public synchronized void packet(final Packet packet) {
        if (this.closed) {
            if (packet != null) packet.close();
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_SVGDECODER_CLOSED) + "Failed to feed the SVG decoder, it is closed");
        }
        if (packet != null) this.pending.addLast(packet);
    }

    @Override
    public synchronized void flush() {
        for (final Packet packet: this.pending) packet.close();
        this.pending.clear();
    }

    @Override
    public synchronized void close() {
        super.close();
        this.closed = true;
        this.flush();
        this.drawn = null;
        this.out = null;
    }

    // PROTECTED HOOKS
    @Override
    protected synchronized ByteBuffer compose() throws IOException {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_SVGDECODER_CLOSED_READING) + "Failed to read the SVG picture, the decoder is closed");
        final Packet packet = this.pending.pollFirst();
        if (packet == null) return null;
        try {
            final DocumentPacket file = packet instanceof final DocumentPacket own ? own : (DocumentPacket) new SvgDemuxer(packet.data()).read();
            if (file.document != this.drawn) {
                final SvgRasterizer raster = new SvgRasterizer(this.track.width(), this.track.height());
                file.document.render(raster);
                this.out = DataTool.bgraToBuffer(raster.canvas());
                this.drawn = file.document;
            }
            this.shown(packet.timeMs(), packet.durationMs());
            return this.out;
        } finally {
            packet.close();
        }
    }
}
