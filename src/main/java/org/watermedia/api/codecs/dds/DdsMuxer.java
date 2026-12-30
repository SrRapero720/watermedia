package org.watermedia.api.codecs.dds;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/** Writes block-compressed pictures as a DDS texture, an array of them with their delays in a {@code WMTC} footer when there is more than one. */
public final class DdsMuxer extends Muxer {
    // THE LIMITS OF DdsReader AND DdsHeader, SO WHAT IS WRITTEN READS BACK
    private static final long MAX_TEXTURE_BYTES = 512L << 20;
    private static final int MAX_FRAMES = 4_096;

    // HEADER
    private static final int MAGIC = 0x20534444;         // "DDS "
    private static final int HEADER_SIZE = 124;
    private static final int FLAGS = 0x81007;            // CAPS, HEIGHT, WIDTH, PIXELFORMAT AND LINEARSIZE
    private static final int PIXEL_FORMAT_OFFSET = 76;
    private static final int PIXEL_FORMAT_SIZE = 32;
    private static final int DDPF_FOURCC = 0x4;
    private static final int FOURCC_DX10 = 0x30315844;   // "DX10"
    private static final int CAPS_OFFSET = 108;
    private static final int DDSCAPS_TEXTURE = 0x1000;
    private static final int DX10_OFFSET = 128;
    private static final int DIMENSION_TEXTURE2D = 3;

    // FOOTER
    private static final int FOOTER_MAGIC = 0x43544D57;  // "WMTC"
    private static final int FOOTER_VERSION = 1;
    private static final int FOOTER_HEAD_BYTES = 12;

    private final OutputStream out;
    private final FileChannel file;           // null FOR A STREAM. A FILE TAKES EACH PICTURE AS IT COMES AND ITS HEADER AT THE END
    private final List<byte[]> frames = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private MediaInfo.Track track;
    private int frameBytes;

    /** Creates a muxer into the stream, which it closes at the end. */
    public DdsMuxer(final OutputStream out, final Encoding encoding) {
        super(Muldex.DDS, encoding);
        if (out == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_NULL_OUT) + "Failed to create the muxer due to null output stream");
        this.out = out;
        this.file = null;
    }

    /** Creates a muxer into an empty file open for writing, which it closes at the end; it holds no picture in memory. */
    public DdsMuxer(final FileChannel file, final Encoding encoding) {
        super(Muldex.DDS, encoding);
        if (file == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_NULL_FILE) + "Failed to create the muxer due to null file");
        this.out = Channels.newOutputStream(file);
        this.file = file;
    }

    // PROTECTED HOOKS
    @Override
    protected void begin(final List<MediaInfo.Track> tracks) {
        this.track = tracks.get(0);
        this.frameBytes = (int) PixelFormat.valueOf(this.track.codec()).frameBytes(this.track.width(), this.track.height(), 8);
    }

    @Override
    protected void write(final int index, final Packet packet) throws IOException {
        // THE HEADER HOLDS THE FRAME COUNT, SO A STREAM IS ONLY WRITTEN AT THE END
        final ByteBuffer data = packet.data();
        if (data.remaining() != this.frameBytes) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_PACKET) + "Failed to write the packet, a " + this.track.width() + "x" + this.track.height() + " " + this.track.codec()
                + " picture takes " + this.frameBytes + " bytes: " + data.remaining());
        if (this.delays.size() == MAX_FRAMES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_FRAMES) + "Failed to write the packet, a DDS takes at most " + MAX_FRAMES + " pictures");
        if ((this.delays.size() + 1L) * this.frameBytes > MAX_TEXTURE_BYTES)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_BYTES) + "Failed to write the packet, the DDS would pass " + (MAX_TEXTURE_BYTES >> 20) + " MiB at picture " + (this.delays.size() + 1));
        if (this.file != null) {
            if (this.delays.isEmpty()) this.file.position(DdsHeader.BYTES);
            while (data.hasRemaining()) this.file.write(data);
        } else {
            final byte[] blocks = new byte[this.frameBytes];
            data.get(blocks);
            this.frames.add(blocks);
        }
        this.delays.add(packet.durationMs());
    }

    @Override
    protected void finish() throws IOException {
        if (this.delays.isEmpty()) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_DDSMUXER_NO_FRAMES) + "Failed to finish the DDS encoding due to no frames, at least one is needed");
        final int count = this.delays.size();
        final ByteBuffer header = ByteBuffer.allocate(DdsHeader.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(MAGIC).putInt(HEADER_SIZE).putInt(FLAGS).putInt(this.track.height()).putInt(this.track.width()).putInt(this.frameBytes).putInt(0).putInt(1);
        header.position(PIXEL_FORMAT_OFFSET).putInt(PIXEL_FORMAT_SIZE).putInt(DDPF_FOURCC).putInt(FOURCC_DX10);
        header.putInt(CAPS_OFFSET, DDSCAPS_TEXTURE);
        header.position(DX10_OFFSET).putInt(switch (this.track.codec()) {
            case Codec.BC1 -> 71; // DXGI_FORMAT_BC1_UNORM
            case Codec.BC3 -> 77; // DXGI_FORMAT_BC3_UNORM
            default -> 98;        // DXGI_FORMAT_BC7_UNORM
        }).putInt(DIMENSION_TEXTURE2D).putInt(0).putInt(count);
        if (this.file != null) for (int at = 0; at < DdsHeader.BYTES;) at += this.file.write(header.position(at), at);
        else this.out.write(header.array());
        for (final byte[] blocks: this.frames) this.out.write(blocks);

        // A STILL TEXTURE HAS NO DELAY AND ENDS AS ANY OTHER DDS
        if (count > 1) {
            final ByteBuffer footer = ByteBuffer.allocate(FOOTER_HEAD_BYTES + count * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            footer.putInt(FOOTER_MAGIC).putInt(FOOTER_VERSION).putInt(count);
            for (final long delay: this.delays) footer.putLong(delay);
            this.out.write(footer.array());
        }
        this.frames.clear();
        this.out.close();
    }

    @Override
    protected void discard() throws IOException {
        this.frames.clear();
        this.out.close();
    }

    // THE BLOCKS OF ANY SOURCE ARE THE SAME, AS LONG AS THEIR SIZE READS BACK
    @Override
    protected boolean carries(final MediaInfo.Track source) { return super.carries(source) && Limits.fits(source.width(), source.height()); }
}
