package org.watermedia.api.codecs.gif;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.gif.ColorTable;
import org.watermedia.api.codecs.common.gif.GraphicExtension;
import org.watermedia.api.codecs.common.gif.ImageDescriptor;
import org.watermedia.api.codecs.common.gif.ScreenDescriptor;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Reads a GIF87a or GIF89a file held whole in memory: one packet per frame, from its graphic control extension to the end
 * of its LZW data. A frame the file breaks travels as a packet its decoder refuses, so the ones before it still show.
 */
public final class GifDemuxer extends Demuxer {
    private static final Marker IT = MarkerManager.getMarker(GifDemuxer.class.getSimpleName());

    private static final byte[] GIF87_SIGNATURE = { 'G', 'I', 'F', '8', '7', 'a' };
    private static final byte[] GIF89_SIGNATURE = { 'G', 'I', 'F', '8', '9', 'a' };

    // SECURITY CAPS
    // COMMENTS AND APPLICATION EXTENSIONS LIVE AS LONG AS THE DEMUXER: RECORDS PAST EITHER CAP ARE SKIPPED
    private static final int MAX_METADATA_RECORDS = 1_024;
    private static final int MAX_METADATA_BYTES = 8 << 20;
    private static final int MAX_SUBBLOCK_BYTES = Integer.MAX_VALUE - 8; // LZW PAYLOAD OF ONE FRAME, SO ITS int TOTAL NEVER OVERFLOWS

    // BLOCK INTRODUCERS AND EXTENSION LABELS
    private static final int IMAGE_SEPARATOR = 0x2C;
    private static final int EXTENSION_INTRODUCER = 0x21;
    private static final int TRAILER = 0x3B;
    private static final int APPLICATION_EXTENSION_LABEL = 0xFF;
    private static final int COMMENT_EXTENSION_LABEL = 0xFE;
    private static final int APPLICATION_HEADER_BYTES = 11;
    // LOOPING APPLICATION EXTENSIONS (NETSCAPE AND ITS ADOBE TWIN): SUB-ID 1, THEN A LITTLE-ENDIAN LOOP COUNT
    private static final String NETSCAPE_LOOP = "NETSCAPE2.0";
    private static final String ANIMEXTS_LOOP = "ANIMEXTS1.0";

    private static final int MIN_LZW_CODE_SIZE = 2;
    private static final int MAX_LZW_CODE_SIZE = 8;
    private static final long DELAY_UNIT_MS = 10L; // GCE DELAYS COUNT CENTISECONDS
    private static final int OPAQUE_BLACK = 0xFF000000;

    private final ScreenDescriptor lsd;
    private final ColorTable globalColorTable;
    private final int background;
    private final int bodyStart;    // FIRST BLOCK AFTER THE GLOBAL COLOR TABLE, WHERE EVERY PASS STARTS
    private final MediaInfo info;
    private final MediaInfo.Track track;
    private ByteBuffer data;
    // WALK OF THE CURRENT PASS
    private int frames;
    private long timeMs;
    private boolean done;           // THE WALK REACHED THE TRAILER, THE END OF THE DATA OR A BROKEN BLOCK

    /** Opens the GIF that starts at the buffer's position, which does not move, sharing its bytes without a copy. */
    public GifDemuxer(final ByteBuffer source) throws CodecException {
        this.data = source.slice();
        if (!DataTool.startsWith(this.data, 0, GIF87_SIGNATURE) && !DataTool.startsWith(this.data, 0, GIF89_SIGNATURE))
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_SIGNATURE) + "Failed to read GIF due to missing signature");
        this.data.position(GIF89_SIGNATURE.length);
        this.lsd = ScreenDescriptor.read(this.data);
        // CAP THE CANVAS BEFORE ANYTHING IS ALLOCATED: A 7-BYTE SCREEN DESCRIPTOR DECLARING 16K x 16K BUYS 1 GiB OF
        // CANVAS, 1 GiB OF DIRECT BUFFER AND 1 GiB OF DISPOSAL-3 SNAPSHOT BEFORE ANY FRAME BYTE IS PARSED
        if (!Limits.fits(this.lsd.width(), this.lsd.height()))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_CANVAS_SIZE) + "Failed to read GIF due to oversized canvas: " + this.lsd.width() + "x" + this.lsd.height()
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.globalColorTable = this.lsd.globalColorTableFlag() ? ColorTable.read(this.lsd.globalColorCount(), this.data) : null;
        this.background = this.globalColorTable != null && this.lsd.backgroundColorIndex() < this.globalColorTable.size()
                ? this.globalColorTable.colors()[this.lsd.backgroundColorIndex()] : OPAQUE_BLACK;
        this.bodyStart = this.data.position();
        this.info = this.scan(this.data.duplicate());
        this.track = this.info.video();
    }

    // PUBLIC API
    @Override
    public MediaInfo info() { return this.info; }

    // PROTECTED HOOKS
    @Override
    protected Packet read() {
        if (this.done) return null;
        final ByteBuffer data = this.data;
        GraphicExtension gce = null;
        int from = -1; // WHERE THE FRAME STARTS, ITS CONTROL EXTENSION INCLUDED
        try {
            while (true) {
                final int at = data.position();
                final int b = data.hasRemaining() ? data.get() & 0xFF : TRAILER;
                if (b == TRAILER) {
                    this.done = true;
                    return null;
                }
                if (b == IMAGE_SEPARATOR) {
                    if (from < 0) from = at;
                    break;
                }
                if (b == EXTENSION_INTRODUCER) {
                    // THE GRAPHIC CONTROL EXTENSION DRIVES THE NEXT FRAME, AND scan() ALREADY READ EVERY OTHER EXTENSION
                    final int label = data.hasRemaining() ? data.get() & 0xFF : -1;
                    if (label == GraphicExtension.GCE_LABEL) {
                        gce = GraphicExtension.read(data);
                        from = at;
                    } else skipBlocks(data);
                }
                // ANY OTHER BYTE IS SKIPPED, EXACTLY AS scan() SKIPS IT
            }
            if (this.frames == Limits.MAX_FRAMES)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_FRAME_LIMIT) + "Failed to read GIF due to frame count over the limit: " + (this.frames + 1) + " (max " + Limits.MAX_FRAMES + ")");
        } catch (final CodecException e) {
            // A BROKEN BLOCK WALK ENDS THE PASS WITH THE ERROR, WHICH WAITS IN LINE BEHIND THE FRAMES BEFORE IT
            this.done = true;
            return new GifPacket(this.track, this.timeMs, 0L, this.frames == 0, e);
        }

        // A SINGLE-FRAME GIF IS A STILL IMAGE: ITS GCE DELAY TIMES NOTHING
        final boolean key = this.frames++ == 0;
        final long timeMs = this.timeMs;
        final long durationMs = this.track.frameCount() > 1 ? Limits.delay((gce != null ? gce.delayTime() : 0) * DELAY_UNIT_MS) : 0L;
        this.timeMs += durationMs;

        // EVERYTHING UP TO THE END OF THE FRAME'S SUB-BLOCK CHAIN IS CHECKED HERE, AND A FAILURE BELONGS TO THE FRAME
        final ImageDescriptor id;
        final ColorTable colors;
        final int minCode;
        final int start;
        int payload = 0;
        try {
            id = ImageDescriptor.read(data);
            // A DESCRIPTOR MAY HANG PAST THE CANVAS (REAL ENCODERS DO IT): THE RASTER DECODES AT ITS OWN SIZE AND THE
            // DECODER CLIPS IT, SO ONLY ITS AREA NEEDS A BUDGET. 16-BIT AXES MULTIPLY TO 4 GIGAPIXELS OF LZW SCRATCH
            if ((long) id.width() * id.height() > Limits.MAX_PIXELS)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_FRAME_SIZE) + "Failed to read the GIF frame due to oversized dimensions: " + id.width() + "x" + id.height() + " (max " + Limits.MAX_PIXELS + " pixels)");
            colors = id.localColorTableFlag() ? ColorTable.read(id.localColorCount(), data) : this.globalColorTable;
            if (colors == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_NO_COLOR_TABLE) + "Failed to read the GIF frame due to missing color table");

            // LZW: 1 BYTE MIN CODE SIZE + SUB-BLOCKS, WALKED HERE AND DECODED IN PLACE BY THE DECODER. UNLIKE METADATA, A BROKEN
            // CHAIN HERE FAILS THE FRAME
            if (!data.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_LZW_EOF) + "Failed to read the LZW minimum code size due to unexpected end of data");
            minCode = data.get() & 0xFF;
            if (minCode < MIN_LZW_CODE_SIZE || minCode > MAX_LZW_CODE_SIZE)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_LZW_MIN_CODE) + "Failed to read the LZW minimum code size due to invalid value: " + minCode);
            start = data.position();
            while (true) {
                if (!data.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_SUBBLOCK_EOF) + "Failed to read the GIF sub-block chain due to unexpected end of data");
                final int size = data.get() & 0xFF;
                if (size == 0) break;
                if (data.remaining() < size)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_SUBBLOCK_TRUNCATED) + "Failed to read the GIF sub-block due to truncated data: " + size + " bytes declared, " + data.remaining() + " available");
                final int total = payload + size;
                if (total < 0 || total > MAX_SUBBLOCK_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_GIF_DEMUXER_SUBBLOCK_SIZE) + "Failed to read the GIF sub-block due to oversized data: " + total);
                data.position(data.position() + size);
                payload = total;
            }
        } catch (final CodecException e) {
            return new GifPacket(this.track, timeMs, durationMs, key, e);
        }

        // ONLY THE ROWS THAT LAND ON THE CANVAS ARE DECODED: LZW IS SEQUENTIAL, SO THE STREAM STOPS AFTER THE LAST
        // VISIBLE ROW (IN PASS ORDER FOR INTERLACED FRAMES) AND A FRAME HANGING BELOW THE CANVAS COSTS NOTHING
        final int visibleRows = Math.max(0, Math.min(this.lsd.height() - id.top(), id.height()));
        int needed = visibleRows;
        if (id.interlacedFlag()) {
            int count = 0;
            needed = 0;
            for (int pass = 0; pass < GifDecoder.PASS_STARTS.length; pass++) {
                for (int y = GifDecoder.PASS_STARTS[pass]; y < id.height(); y += GifDecoder.PASS_INCREMENTS[pass]) {
                    count++;
                    if (y < visibleRows) needed = count;
                }
            }
        }
        needed *= id.width();
        // A CODE SPENDS AT LEAST minCode + 1 BITS AND EMITS AT MOST MAX_CODES INDICES, SO THE SCRATCH NEVER OUTGROWS THE DATA
        final int capacity = (int) Math.min(needed, (long) payload * 8 / (minCode + 1) * GifDecoder.MAX_CODES);
        return new GifPacket(this.track, data.slice(from, data.position() - from), timeMs, durationMs, key,
                gce, id, colors, minCode, data.slice(start, data.position() - start).asReadOnlyBuffer(), capacity, this.background);
    }

    @Override
    protected boolean move(final long timeMs) {
        // EVERY FRAME DEPENDS ON THE ONES BEFORE IT, SO ONLY THE FIRST ONE IS A PLACE TO START
        this.data.position(this.bodyStart);
        this.frames = 0;
        this.timeMs = 0L;
        this.done = false;
        return true;
    }

    @Override
    protected void free() { this.data = null; }

    // PRIVATE HELPERS
    // WALKS THE BLOCK STREAM ONCE WITHOUT DECODING: FRAME DELAYS, THE LOOP COUNT, COMMENTS AND APPLICATION EXTENSIONS.
    // IT SKIPS EXACTLY WHAT read() SKIPS, SO BOTH AGREE ON THE FRAME COUNT, AND A MALFORMED BLOCK ENDS THE WALK
    private MediaInfo scan(final ByteBuffer buffer) {
        final MediaMetadata metadata = new MediaMetadata();
        final Map<String, List<byte[]>> extensions = new LinkedHashMap<>();
        long delay = Limits.delay(0L); // A FRAME WITHOUT A GCE PLAYS AT THE BROWSER FLOOR
        long durationMs = 0L;
        boolean alpha = false;
        int count = 0;
        int loops = -1;
        int records = 0;
        int bytes = 0;
        int dropped = 0;
        try {
            // ONE FRAME PAST THE CAP IS ENOUGH: read() REFUSES THAT FRAME ANYWAY
            while (buffer.hasRemaining() && count <= Limits.MAX_FRAMES) {
                final int introducer = buffer.get() & 0xFF;
                if (introducer == TRAILER) break;
                if (introducer == IMAGE_SEPARATOR) {
                    final ImageDescriptor id = ImageDescriptor.read(buffer);
                    // THE LOCAL COLOR TABLE AND THE LZW MINIMUM CODE SIZE PRECEDE THE IMAGE DATA SUB-BLOCKS
                    final int skip = (id.localColorTableFlag() ? id.localColorCount() * 3 : 0) + 1;
                    if (buffer.remaining() < skip) break;
                    buffer.position(buffer.position() + skip);
                    skipBlocks(buffer);
                    count++;
                    durationMs += delay;
                    delay = Limits.delay(0L);
                } else if (introducer == EXTENSION_INTRODUCER && buffer.hasRemaining()) {
                    final int label = buffer.get() & 0xFF;
                    if (label == GraphicExtension.GCE_LABEL) {
                        final GraphicExtension gce = GraphicExtension.read(buffer);
                        delay = Limits.delay(gce.delayTime() * DELAY_UNIT_MS);
                        // ONLY A FRAME WITH A TRANSPARENT INDEX LEAVES THE CANVAS TRANSPARENT ANYWHERE
                        alpha |= gce.transparentColorFlag();
                        continue;
                    }
                    final int start = buffer.position();
                    final int total = skipBlocks(buffer);
                    if (total < 0) break;
                    if (label != COMMENT_EXTENSION_LABEL && label != APPLICATION_EXTENSION_LABEL) continue;
                    // AN APPLICATION EXTENSION OPENS WITH ITS 11-BYTE HEADER BLOCK (8-BYTE IDENTIFIER + 3-BYTE
                    // AUTHENTICATION CODE). ONE WITHOUT IT NAMES NOTHING AND IS SKIPPED LIKE AN UNKNOWN EXTENSION
                    final int header = label == APPLICATION_EXTENSION_LABEL ? buffer.get(start) & 0xFF : 0;
                    if (label == APPLICATION_EXTENSION_LABEL && header != APPLICATION_HEADER_BYTES) continue;
                    final int payloadStart = start + (header == 0 ? 0 : 1 + header);
                    final String identifier = new String(blocks(buffer, start, header), StandardCharsets.ISO_8859_1);
                    if (loops < 0 && (identifier.equals(NETSCAPE_LOOP) || identifier.equals(ANIMEXTS_LOOP))
                            && total - header >= 3 && (buffer.get(payloadStart) & 0xFF) >= 3 && buffer.get(payloadStart + 1) == 1)
                        loops = DataTool.u16(buffer, payloadStart + 2, ByteOrder.LITTLE_ENDIAN);
                    if (records >= MAX_METADATA_RECORDS || total - header > MAX_METADATA_BYTES - bytes) {
                        dropped++;
                        continue;
                    }
                    records++;
                    bytes += total - header;
                    final byte[] payload = blocks(buffer, payloadStart, total - header);
                    if (label == COMMENT_EXTENSION_LABEL) metadata.comment(new String(payload, StandardCharsets.ISO_8859_1));
                    else extensions.computeIfAbsent(identifier, key -> new ArrayList<>()).add(payload);
                }
                // ANY OTHER BYTE IS SKIPPED, EXACTLY AS read() SKIPS IT
            }
        } catch (final CodecException malformed) {
            // THE FRAMES BEFORE THE DAMAGE STILL COUNT. read() REPORTS THE DAMAGE WHEN IT GETS THERE
        }

        if (dropped > 0)
            LOGGER.warn(IT, "Skipped {} GIF metadata records past the cap of {} records or {} bytes", dropped, MAX_METADATA_RECORDS, MAX_METADATA_BYTES);
        if (loops >= 0) metadata.put(MediaMetadata.METAKEY_LOOP_COUNT, loops);
        metadata.put(MediaMetadata.GIF_METAKEY_APPLICATION_EXTENSION, extensions);
        LOGGER.debug(IT, "GIF scanned: {} frames, loop count {}, {} metadata records", count, loops, records);

        // ONE FRAME IS A STILL IMAGE WHATEVER ITS GCE OR LOOPING EXTENSION DECLARE. NETSCAPE COUNTS EXTRA LOOPS AFTER THE FIRST
        // PLAY WHILE THE API COUNTS PLAYS. 0 LOOPS FOREVER IN BOTH
        final boolean animated = count > 1;
        final MediaInfo.Track track = new MediaInfo.Track(0, Codec.GIF, MediaType.IMAGE, this.lsd.width(), this.lsd.height(), PixelFormat.BGRA,
                8, Colorimetry.SRGB, alpha, false, animated ? count * 1_000f / durationMs : 0f, Math.max(1, count),
                !animated || loops < 0 ? 1 : loops == 0 ? 0 : loops + 1, 0, 0, 0L, null, null);
        return new MediaInfo(Muldex.GIF, animated ? durationMs : 0L, List.of(track), metadata);
    }

    // UTILITY
    // WALKS THE SUB-BLOCK CHAIN AT THE BUFFER POSITION PAST ITS TERMINATOR AND RETURNS ITS PAYLOAD SIZE, OR -1
    // WHEN THE CHAIN RUNS PAST THE BUFFER, LEAVING THE POSITION AT THE LIMIT
    private static int skipBlocks(final ByteBuffer buffer) {
        int total = 0;
        while (buffer.hasRemaining()) {
            final int size = buffer.get() & 0xFF;
            if (size == 0) return total;
            if (buffer.remaining() < size) break;
            buffer.position(buffer.position() + size);
            total += size;
        }
        buffer.position(buffer.limit());
        return -1;
    }

    // COPIES total PAYLOAD BYTES OF AN ALREADY WALKED SUB-BLOCK CHAIN STARTING AT from, DROPPING THE SIZE BYTES
    private static byte[] blocks(final ByteBuffer buffer, final int from, final int total) {
        final byte[] payload = new byte[total];
        for (int p = from, o = 0; o < total; ) {
            final int size = Math.min(buffer.get(p) & 0xFF, total - o);
            buffer.get(p + 1, payload, o, size);
            o += size;
            p += size + 1;
        }
        return payload;
    }

    // NESTED TYPES
    // ONE FRAME ALREADY PARSED: ITS CONTROL BLOCKS, PALETTE, SUB-BLOCK CHAIN AND THE MOST INDICES IT MAY DECODE, OR ONLY THE
    // ERROR ITS DECODER THROWS WHEN THE FRAME IS DUE
    static final class GifPacket extends Packet {
        final GraphicExtension gce;
        final ImageDescriptor id;
        final ColorTable colors;
        final int minCode;
        final ByteBuffer chain;
        final int capacity;
        final int background;
        final CodecException error;

        GifPacket(final MediaInfo.Track track, final ByteBuffer data, final long timeMs, final long durationMs, final boolean key, final GraphicExtension gce,
                  final ImageDescriptor id, final ColorTable colors, final int minCode, final ByteBuffer chain, final int capacity, final int background) {
            super(track, data, timeMs, durationMs, key);
            this.gce = gce;
            this.id = id;
            this.colors = colors;
            this.minCode = minCode;
            this.chain = chain;
            this.capacity = capacity;
            this.background = background;
            this.error = null;
        }

        GifPacket(final MediaInfo.Track track, final long timeMs, final long durationMs, final boolean key, final CodecException error) {
            super(track, ByteBuffer.allocate(0), timeMs, durationMs, key);
            this.gce = null;
            this.id = null;
            this.colors = null;
            this.minCode = 0;
            this.chain = null;
            this.capacity = 0;
            this.background = 0;
            this.error = error;
        }
    }
}
