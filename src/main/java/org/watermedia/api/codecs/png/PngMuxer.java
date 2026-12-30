package org.watermedia.api.codecs.png;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.png.ACTL;
import org.watermedia.api.codecs.common.png.FCTL;
import org.watermedia.api.codecs.common.png.FDAT;
import org.watermedia.api.codecs.common.png.IChunk;
import org.watermedia.api.codecs.common.png.IDAT;
import org.watermedia.api.codecs.common.png.IEND;
import org.watermedia.api.codecs.common.png.ITXT;
import org.watermedia.api.codecs.common.png.PngChunk;
import org.watermedia.api.codecs.common.png.TEXT;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Writes the pictures of {@link PngEncoder} as a PNG, or as an APNG when there is more than one, up to 4096 pictures and 512 MiB. */
public final class PngMuxer extends Muxer {
    private static final byte[] SIGNATURE = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
    private static final int BLOCK_BYTES = 65_536;      // DEFLATE OUTPUT CARRIED BY ONE IDAT OR fdAT
    private static final int CHUNK_OVERHEAD_BYTES = 12; // LENGTH, TYPE AND CRC
    private static final int SEQUENCE_BYTES = 4;        // LEADS THE DATA OF AN fdAT
    private static final long MAX_BYTES = 512L << 20;   // COMPRESSED PICTURES HELD UNTIL THE END

    private final OutputStream out;
    private final List<PngEncoder.Picture> pictures = new ArrayList<>();
    private long bytes; // HELD BY pictures
    private ByteBuffer scratch = ByteBuffer.allocate(BLOCK_BYTES + SEQUENCE_BYTES + CHUNK_OVERHEAD_BYTES);

    /** Creates a muxer into the stream, which it closes at the end. */
    public PngMuxer(final OutputStream out, final Encoding encoding) {
        super(Muldex.PNG, encoding);
        if (out == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_PNG_MUXER_NULL_OUT) + "Failed to create the muxer due to null output stream");
        this.out = out;
    }

    // PROTECTED HOOKS
    @Override
    protected void write(final int index, final Packet packet) throws CodecException {
        // acTL MUST PRECEDE THE IMAGE DATA, SO THE FILE IS ONLY WRITTEN ONCE THE FRAME COUNT IS KNOWN
        if (!(packet instanceof final PngEncoder.Picture picture)) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_PNG_MUXER_PACKET) + "Failed to write the packet, PNG only takes the ones of its own encoder");
        if (this.pictures.size() == Limits.MAX_FRAMES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNG_MUXER_FRAMES) + "Failed to write the packet, a PNG takes at most " + Limits.MAX_FRAMES + " pictures");
        this.bytes += picture.region.data().length;
        if (this.bytes > MAX_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNG_MUXER_BYTES) + "Failed to write the packet, the PNG would pass " + (MAX_BYTES >> 20) + " MiB at picture " + (this.pictures.size() + 1));
        this.pictures.add(picture);
    }

    @Override
    protected void finish() throws IOException {
        if (this.pictures.isEmpty()) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_PNG_MUXER_NO_FRAMES) + "Failed to finish the PNG encoding due to no frames, at least one is needed");
        final boolean animated = this.pictures.size() > 1;
        this.out.write(SIGNATURE);
        this.chunk(this.pictures.get(0).header);
        if (animated) this.chunk(new ACTL(this.pictures.size(), this.encoding.repeat()));

        final MediaMetadata metadata = this.encoding.metadata();
        this.text(TEXT.KEYWORD_TITLE, metadata.title());
        for (final String author: metadata.authors()) this.text(TEXT.KEYWORD_AUTHOR, author);
        this.text(TEXT.KEYWORD_DESCRIPTION, metadata.description());
        this.text(TEXT.KEYWORD_COPYRIGHT, metadata.copyright());
        this.text(TEXT.KEYWORD_CREATION_TIME, metadata.creationTime());
        this.text(TEXT.KEYWORD_SOFTWARE, metadata.software());
        for (final String comment: metadata.comments()) this.text(TEXT.KEYWORD_COMMENT, comment);

        // THE FIRST PICTURE IS THE IDAT DEFAULT IMAGE, WHICH TAKES NO SEQUENCE NUMBERS; EVERY fcTL AND fdAT SHARES ONE COUNT
        int sequence = 0;
        for (int i = 0; i < this.pictures.size(); i++) {
            final PngEncoder.Picture picture = this.pictures.get(i);
            final PngEncoder.Held region = picture.region;
            if (animated) this.chunk(new FCTL(sequence++, region.width(), region.height(), region.left(), region.top(), picture.delay, picture.unit, FCTL.DISPOSE_OP_NONE, FCTL.BLEND_OP_SOURCE));
            for (int at = 0; at < region.data().length; at += BLOCK_BYTES) {
                final byte[] block = Arrays.copyOfRange(region.data(), at, Math.min(at + BLOCK_BYTES, region.data().length));
                this.chunk(i == 0 ? new IDAT(block) : new FDAT(sequence++, block));
            }
        }
        this.chunk(new IEND());
        this.pictures.clear();
        this.out.close();
    }

    @Override
    protected void discard() throws IOException {
        this.pictures.clear();
        this.out.close();
    }

    // THE PACKETS OF A DEMUXER BLEND AND DISPOSE IN WAYS THIS FILE DOES NOT WRITE
    @Override
    protected boolean carries(final MediaInfo.Track source) { return false; }

    // PRIVATE HELPERS
    // LATIN-1 GOES AS tEXt, WHICH EVERY READER KNOWS, AND THE REST AS UTF-8 iTXt
    private void text(final String keyword, final String value) throws IOException {
        if (value == null) return;
        this.chunk(StandardCharsets.ISO_8859_1.newEncoder().canEncode(value) ? new TEXT(keyword, value) : new ITXT(keyword, false, 0, "", "", value.getBytes(StandardCharsets.UTF_8)));
    }

    private void chunk(final IChunk source) throws IOException {
        final PngChunk chunk = source.toChunk();
        // ONLY A LONG TEXT IS LARGER THAN AN fdAT OF A FULL BLOCK
        if (this.scratch.capacity() < chunk.length() + CHUNK_OVERHEAD_BYTES) this.scratch = ByteBuffer.allocate(chunk.length() + CHUNK_OVERHEAD_BYTES);
        chunk.write(this.scratch.clear());
        this.out.write(this.scratch.array(), 0, this.scratch.position());
    }
}
