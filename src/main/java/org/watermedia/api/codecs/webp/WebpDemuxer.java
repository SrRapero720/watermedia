package org.watermedia.api.codecs.webp;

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
import org.watermedia.api.codecs.common.Tiff;
import org.watermedia.api.codecs.common.Xmp;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Reads a WebP file held whole in memory: simple lossy and lossless stills, extended stills and animations, one packet
 * per frame with its VP8 or VP8L bitstream and, inside, its alpha plane. A frame the file breaks travels as a packet its
 * decoder refuses, so the ones before it still show.
 */
public final class WebpDemuxer extends Demuxer {
    private static final Marker IT = MarkerManager.getMarker(WebpDemuxer.class.getSimpleName());
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    // SECURITY CAPS
    // METADATA LIVES AS LONG AS THE DEMUXER: A LARGER ICCP, EXIF OR XMP CHUNK IS SKIPPED, NOT REJECTED
    private static final int MAX_METADATA_BYTES = 8 << 20;

    // CONTAINER LAYOUT
    private static final byte[] RIFF_SIGNATURE = { 'R', 'I', 'F', 'F' };
    private static final byte[] WEBP_SIGNATURE = { 'W', 'E', 'B', 'P' };
    private static final int PREAMBLE_BYTES = 12;
    private static final int CHUNK_HEADER_BYTES = 8;
    private static final int VP8X_BYTES = 10;
    private static final int ANIM_BYTES = 6;
    private static final int ANMF_HEADER_BYTES = 16;
    private static final int VP8L_HEADER_BYTES = 5;
    private static final int VP8L_SIGNATURE = 0x2F;
    private static final int ANIMATION_FLAG = 0x02;
    private static final int ALPHA_FLAG = 0x10;
    private static final byte[] EXIF_PREFIX = { 'E', 'x', 'i', 'f', 0, 0 };

    // RIFF CHUNK IDENTIFIERS AS LITTLE-ENDIAN INTS
    static final int VP8 = 0x20385056;  // 'VP8 '
    static final int VP8L = 0x4C385056; // 'VP8L'
    static final int VP8X = 0x58385056; // 'VP8X'
    static final int ANIM = 0x4D494E41; // 'ANIM'
    static final int ANMF = 0x464D4E41; // 'ANMF'
    static final int ALPH = 0x48504C41; // 'ALPH'
    static final int ICCP = 0x50434349; // 'ICCP'
    static final int EXIF = 0x46495845; // 'EXIF'
    static final int XMP = 0x20504D58;  // 'XMP '

    private final int canvasWidth;
    private final int canvasHeight;
    private final boolean animated;
    private final int orientation;
    private final int bodyStart;           // FIRST CHUNK AFTER THE HEADER CHUNK, WHERE EVERY PASS STARTS
    private final MediaInfo info;
    private final MediaInfo.Track track;
    private ByteBuffer data;
    // STILLS: THE BITSTREAM AND OPTIONAL ALPH CHUNKS
    private ByteBuffer bitstream;
    private int bitstreamFourCC;
    private ByteBuffer alpha;
    // WALK OF THE CURRENT PASS
    private int frames;
    private long timeMs;
    private boolean done;

    /** Opens the WebP that starts at the buffer's position, which does not move, sharing its bytes without a copy. */
    public WebpDemuxer(final ByteBuffer source) throws CodecException {
        this.data = source.slice().order(LE);
        if (!DataTool.startsWith(this.data, 0, RIFF_SIGNATURE) || !DataTool.startsWith(this.data, 8, WEBP_SIGNATURE))
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_SIGNATURE) + "Failed to read WEBP due to missing signature");
        // THE RIFF SIZE BOUNDS THE FILE: BYTES BEYOND IT (TRAILING JUNK, A CONCATENATED FILE) ARE NOT CHUNKS
        this.data.limit((int) Math.min(this.data.limit(), 8L + DataTool.u32(this.data, 4, LE)));
        this.data.position(Math.min(this.data.limit(), PREAMBLE_BYTES));

        final Chunk header = chunk(this.data);
        final int width, height, flags;
        switch (header.fourCC()) {
            case VP8 -> {
                this.bitstreamFourCC = VP8;
                this.bitstream = this.data.slice(header.at(), header.size());
                // A WEBP STILL IS ONE VP8 KEY FRAME: TAG BIT 0 CLEAR, THE 9D 01 2A START CODE, THEN TWO 14-BIT SIZES
                if (header.size() < 10) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8_SMALL) + "Failed to read the VP8 chunk due to small size: " + header.size());
                if ((this.bitstream.get(0) & 1) != 0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8_INTERFRAME) + "Failed to read the VP8 chunk due to unsupported interframes, only key frames are supported");
                if ((this.bitstream.get(3) & 0xFF) != 0x9D || (this.bitstream.get(4) & 0xFF) != 0x01 || (this.bitstream.get(5) & 0xFF) != 0x2A)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8_START_CODE) + "Failed to read the VP8 chunk due to invalid start code");
                width = DataTool.u16(this.bitstream, 6, LE) & 0x3FFF;
                height = DataTool.u16(this.bitstream, 8, LE) & 0x3FFF;
                flags = 0;
            }
            case VP8L -> {
                this.bitstreamFourCC = VP8L;
                this.bitstream = this.data.slice(header.at(), header.size());
                final int bits = vp8lHeader(this.bitstream);
                width = (bits & 0x3FFF) + 1;
                height = ((bits >> 14) & 0x3FFF) + 1;
                flags = ((bits >>> 28) & 1) != 0 ? ALPHA_FLAG : 0;
            }
            case VP8X -> {
                if (header.size() < VP8X_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8X_SMALL) + "Failed to read the VP8X chunk due to small size: " + header.size());
                flags = this.data.get(header.at()) & 0xFF;
                width = DataTool.u24(this.data, header.at() + 4, LE) + 1;
                height = DataTool.u24(this.data, header.at() + 7, LE) + 1;
            }
            default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_FIRST_CHUNK) + "Failed to read the WebP header due to unknown first chunk: " + name(header.fourCC()));
        }

        // CENTRAL SIZE CHECK BEFORE ANY ALLOCATION: SIMPLE VP8 CAN DECLARE 0, AND THE 24-BIT VP8X AXES
        // MULTIPLY INTO GB-SCALE BUFFERS FROM A FEW-BYTE FILE
        if (!Limits.fits(width, height))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_DIMENSIONS) + "Failed to read the WEBP header due to invalid dimensions: " + width + "x" + height
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.canvasWidth = width;
        this.canvasHeight = height;
        this.animated = header.fourCC() == VP8X && (flags & ANIMATION_FLAG) != 0;
        this.bodyStart = this.data.position();

        // THE CHUNKS AFTER VP8X, ONCE: ANMF DURATIONS, THE ANIM LOOP COUNT AND THE ICCP, EXIF AND XMP METADATA, EACH KEPT ONCE
        // (THE FIRST CHUNK WINS). A MALFORMED CHUNK ENDS THE WALK AND IS LEFT FOR THE STRICT WALKS TO REPORT
        final MediaMetadata metadata = new MediaMetadata();
        long durationMs = 0L;
        int count = 0;
        int loops = -1;
        int dropped = 0;
        if (header.fourCC() == VP8X) {
            final ByteBuffer buffer = this.data.duplicate().order(LE);
            try {
                // ONE FRAME PAST THE CAP IS ENOUGH: read() REFUSES THAT FRAME ANYWAY
                while (buffer.hasRemaining() && count <= Limits.MAX_FRAMES) {
                    final Chunk c = chunk(buffer);
                    final String key = switch (c.fourCC()) {
                        case ICCP -> MediaMetadata.METAKEY_ICC_PROFILE;
                        case EXIF -> MediaMetadata.METAKEY_EXIF;
                        case XMP -> MediaMetadata.METAKEY_XMP;
                        default -> null;
                    };
                    if (c.fourCC() == ANMF) {
                        // EVERY ANMF COUNTS, EVEN A SHORT ONE THE DECODER WILL REFUSE, SO BOTH WALKS AGREE ON THE FRAME COUNT
                        count++;
                        durationMs += Limits.delay(c.size() >= ANMF_HEADER_BYTES ? DataTool.u24(buffer, c.at() + 12, LE) : 0L);
                        // THE FIRST FRAME NAMES THE CODEC OF THE TRACK, THOUGH LATER ONES MAY USE THE OTHER
                        if (count == 1 && this.animated) this.bitstreamFourCC = bitstream(buffer.slice(c.at(), c.size())).fourCC();
                    } else if (c.fourCC() == ANIM && this.animated && loops < 0 && c.size() >= ANIM_BYTES) {
                        // THE SPEC IGNORES AN ANIM CHUNK WHEN THE VP8X ANIMATION FLAG IS CLEAR
                        loops = DataTool.u16(buffer, c.at() + 4, LE);
                    } else if (key != null && metadata.value(key) == null) {
                        if (c.size() > MAX_METADATA_BYTES) {
                            dropped++;
                            continue;
                        }
                        // SOME WRITERS KEEP JPEG'S "Exif\0\0" PREFIX, WHILE THE PUBLISHED EXIF STARTS AT ITS TIFF HEADER. THE PREFIX MUST LIE
                        // INSIDE THE CHUNK: A SHORTER CHUNK WOULD MATCH ACROSS ITS PAD BYTE AND LEAVE A NEGATIVE PAYLOAD
                        final int skip = c.fourCC() == EXIF && c.size() >= EXIF_PREFIX.length && DataTool.startsWith(buffer, c.at(), EXIF_PREFIX) ? EXIF_PREFIX.length : 0;
                        final byte[] payload = new byte[c.size() - skip];
                        buffer.get(c.at() + skip, payload);
                        metadata.put(key, payload);
                        if (c.fourCC() == EXIF) metadata.put(MediaMetadata.METAKEY_ORIENTATION, Tiff.orientation(payload));
                        else if (c.fourCC() == XMP) {
                            Xmp.read(metadata, payload);
                        }
                    }
                }
            } catch (final CodecException malformed) {
                // THE CHUNKS BEFORE THE DAMAGE STILL COUNT. THE STRICT WALKS REPORT THE DAMAGE WHEN THEY GET THERE
            }
            if (dropped > 0) LOGGER.warn(IT, "Skipped {} WEBP metadata chunks larger than {} bytes", dropped, MAX_METADATA_BYTES);
            if (loops >= 0) metadata.put(MediaMetadata.METAKEY_LOOP_COUNT, loops);

            if (!this.animated) {
                // AN EXTENDED STILL: KEEP THE BITSTREAM AND ITS OPTIONAL ALPH
                while (this.data.hasRemaining()) {
                    final Chunk c = chunk(this.data);
                    if (c.fourCC() == VP8 || c.fourCC() == VP8L) {
                        this.bitstreamFourCC = c.fourCC();
                        this.bitstream = this.data.slice(c.at(), c.size());
                    } else if (c.fourCC() == ALPH) {
                        this.alpha = this.data.slice(c.at(), c.size());
                    }
                }
                if (this.bitstream == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_NO_BITSTREAM) + "Failed to read the extended WEBP due to truncated data, no bitstream chunk");
            }
        }

        // ONLY VP8X CARRIES EXIF, AND THE TRACK STATES THE SIZE ALREADY TURNED. AN ANIMATION STARTS OVER A TRANSPARENT CANVAS, SO ANY
        // OF THEM CAN SHOW IT. ONE FRAME IS A STILL IMAGE WHATEVER ITS ANMF DURATION OR ANIM LOOP COUNT DECLARE
        this.orientation = metadata.value(MediaMetadata.METAKEY_ORIENTATION) instanceof final Integer tag ? tag : 1;
        final boolean turned = this.orientation >= 5;
        final boolean several = this.animated && count > 1;
        final boolean transparent = this.animated || (flags & ALPHA_FLAG) != 0 || this.bitstreamFourCC == VP8 && this.alpha != null && this.alpha.hasRemaining();
        // THE ANIM LOOP COUNT ALREADY COUNTS PLAYS (0 LOOPS FOREVER). WITHOUT AN ANIM CHUNK THE ANIMATION PLAYS ONCE
        this.track = new MediaInfo.Track(0, this.bitstreamFourCC == VP8L ? Codec.VP8L : Codec.VP8, MediaType.IMAGE, turned ? height : width, turned ? width : height,
                PixelFormat.BGRA, 8, Colorimetry.SRGB, transparent, false, several ? count * 1_000f / durationMs : 0f, several ? count : 1,
                several && loops >= 0 ? loops : 1, 0, 0, 0L, null, null);
        this.info = new MediaInfo(Muldex.WEBP, several ? durationMs : 0L, List.of(this.track), metadata);
        LOGGER.debug(IT, "WEBP opened: {}x{} codec={} animated={} alpha={} frames={} orientation={}",
                width, height, this.track.codec(), this.animated, transparent, this.track.frameCount(), this.orientation);
    }

    // PUBLIC API
    @Override
    public MediaInfo info() { return this.info; }

    // PROTECTED HOOKS
    @Override
    protected Packet read() {
        if (this.done) return null;
        if (!this.animated) {
            this.done = true;
            return new WebpPacket(this.track, this.bitstream, this.alpha, this.bitstreamFourCC, 0L, 0L, true, this.orientation,
                    0, 0, this.canvasWidth, this.canvasHeight, false, false, true);
        }

        // ANIM, METADATA AND UNKNOWN CHUNKS WERE ALREADY READ BY THE CONSTRUCTOR
        final ByteBuffer anmf;
        try {
            Chunk c;
            do {
                if (!this.data.hasRemaining()) {
                    this.done = true;
                    return null;
                }
                c = chunk(this.data);
            } while (c.fourCC() != ANMF);
            if (this.frames == Limits.MAX_FRAMES)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_FRAME_LIMIT) + "Failed to read the WEBP animation due to frame count over the limit: " + (this.frames + 1) + " (max " + Limits.MAX_FRAMES + ")");
            anmf = this.data.slice(c.at(), c.size());
        } catch (final CodecException e) {
            // A BROKEN CHUNK WALK ENDS THE PASS WITH THE ERROR, WHICH WAITS IN LINE BEHIND THE FRAMES BEFORE IT
            this.done = true;
            return new WebpPacket(this.track, this.timeMs, 0L, this.frames == 0, e);
        }

        final boolean key = this.frames++ == 0;
        final int length = anmf.limit();
        final long timeMs = this.timeMs;
        // AN ANIMATION OF ONE FRAME IS A STILL IMAGE: ITS ANMF DURATION TIMES NOTHING
        final long durationMs = this.track.frameCount() > 1 ? Limits.delay(length >= ANMF_HEADER_BYTES ? DataTool.u24(anmf, 12, LE) : 0L) : 0L;
        this.timeMs += durationMs;
        try {
            if (length < ANMF_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_ANMF_TRUNCATED) + "Failed to read ANMF due to truncated data");
            // HALVED X/Y OFFSETS, MINUS-ONE SIZES AND THE DURATION AS 24-BIT FIELDS, THEN THE FLAGS
            final int x = DataTool.u24(anmf, 0, LE) * 2;
            final int y = DataTool.u24(anmf, 3, LE) * 2;
            final int width = DataTool.u24(anmf, 6, LE) + 1;
            final int height = DataTool.u24(anmf, 9, LE) + 1;
            // SPEC: THE FRAME RECTANGLE MUST LIE FULLY INSIDE THE CANVAS. THIS ALSO BOUNDS THE
            // PER-FRAME PIXEL ALLOCATION BY THE ALREADY-VALIDATED CANVAS SIZE
            if (x + width > this.canvasWidth || y + height > this.canvasHeight)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_ANMF_OUTSIDE) + "Failed to read ANMF due to frame outside canvas: " + width + "x" + height + " at (" + x + "," + y
                        + ") on " + this.canvasWidth + "x" + this.canvasHeight);
            final int flags = anmf.get(15) & 0xFF;
            final Bitstream found = bitstream(anmf);
            if (found.bits() == null || !found.bits().hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_ANMF_NO_SUBCHUNK) + "Failed to read ANMF due to missing VP8/VP8L sub-chunk");
            return new WebpPacket(this.track, found.bits(), found.alpha(), found.fourCC(), timeMs, durationMs, key, this.orientation,
                    x, y, width, height, (flags & 0x02) == 0, (flags & 0x01) != 0, false);
        } catch (final CodecException e) {
            return new WebpPacket(this.track, timeMs, durationMs, key, e);
        }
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
    protected void free() {
        this.data = null;
        this.bitstream = null;
        this.alpha = null;
    }

    // UTILITY
    // READS THE CHUNK HEADER AT THE POSITION AND MOVES PAST THE BODY AND ITS PAD BYTE, WHICH THE LAST CHUNK MAY
    // OMIT. A BODY RUNNING PAST THE BUFFER (THE RIFF SIZE BOUNDS IT) IS TRUNCATION
    private static Chunk chunk(final ByteBuffer in) throws CodecException {
        if (in.remaining() < CHUNK_HEADER_BYTES)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_CHUNK_HEADER) + "Failed to read the WEBP chunk header due to truncated data: " + in.remaining() + " of " + CHUNK_HEADER_BYTES + " bytes");
        final int fourCC = in.getInt();
        final int size = in.getInt();
        if (size < 0 || size > in.remaining())
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_CHUNK_BODY) + "Failed to read the WEBP chunk due to truncated data: " + name(fourCC) + " declared "
                    + Integer.toUnsignedString(size) + " bytes, " + in.remaining() + " available");
        final int at = in.position();
        in.position(Math.min(at + size + (size & 1), in.limit()));
        return new Chunk(fourCC, at, size);
    }

    // THE SUB-CHUNKS OF AN ANMF: OPTIONAL ALPH, THEN VP8 OR VP8L. SIZES ARE UNSIGNED AND ATTACKER-CONTROLLED: ONE PAST THE BODY
    // ENDS THE WALK
    private static Bitstream bitstream(final ByteBuffer anmf) {
        int found = 0;
        ByteBuffer bits = null;
        ByteBuffer alpha = null;
        int off = ANMF_HEADER_BYTES;
        while (off + CHUNK_HEADER_BYTES <= anmf.limit()) {
            final int fourCC = (int) DataTool.u32(anmf, off, LE);
            final long size = DataTool.u32(anmf, off + 4, LE);
            final int body = off + CHUNK_HEADER_BYTES;
            if (size > anmf.limit() - body) break;
            if (fourCC == VP8 || fourCC == VP8L) {
                found = fourCC;
                bits = anmf.slice(body, (int) size);
            } else if (fourCC == ALPH) {
                alpha = anmf.slice(body, (int) size);
            }
            off = body + (int) size + (int) (size & 1);
        }
        return new Bitstream(found, bits, alpha);
    }

    // VALIDATES THE 5-BYTE VP8L HEADER (SIGNATURE, VERSION 0) AND RETURNS ITS PACKED 14-BIT SIZES AND ALPHA HINT
    private static int vp8lHeader(final ByteBuffer bitstream) throws CodecException {
        if (bitstream.limit() < VP8L_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8L_SMALL) + "Failed to read the VP8L header due to small bitstream: " + bitstream.limit());
        if ((bitstream.get(0) & 0xFF) != VP8L_SIGNATURE) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8L_SIGNATURE) + "Failed to read the VP8L header due to invalid signature");
        final int bits = (int) DataTool.u32(bitstream, 1, LE);
        if (bits >>> 29 != 0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8L_VERSION) + "Failed to read the VP8L header due to unsupported version: " + (bits >>> 29));
        return bits;
    }

    // HANDS BACK THE BITSTREAM PAST THE VP8L HEADER. OUTPUT BUFFERS ARE SIZED FROM THE CONTAINER WHILE THE HEADER
    // CARRIES ITS OWN SIZE, SO THE SPEC REQUIRES BOTH TO AGREE: A MISMATCH WOULD OVER/UNDERRUN THEM
    static ByteBuffer vp8lBody(final ByteBuffer bitstream, final int w, final int h) throws CodecException {
        final int bits = vp8lHeader(bitstream);
        final int bw = (bits & 0x3FFF) + 1;
        final int bh = ((bits >> 14) & 0x3FFF) + 1;
        if (bw != w || bh != h) throw new CodecException(DataTool.errCode(WaterMedia.ERR_WEBP_DEMUXER_VP8L_MISMATCH) + "Failed to read the VP8L bitstream due to size mismatch with the container: bitstream is " + bw + "x" + bh + ", container declares " + w + "x" + h);
        return bitstream.slice(VP8L_HEADER_BYTES, bitstream.limit() - VP8L_HEADER_BYTES);
    }

    // THE FOUR ASCII BYTES OF A CHUNK IDENTIFIER. A BYTE OUTSIDE PRINTABLE ASCII BECOMES '?' SO A CRAFTED IDENTIFIER CANNOT
    // BREAK A LOG LINE OR AN EXCEPTION MESSAGE
    private static String name(final int fourCC) {
        final char[] name = new char[4];
        for (int i = 0; i < 4; i++) {
            final int b = (fourCC >> (i * 8)) & 0xFF;
            name[i] = b >= 0x20 && b <= 0x7E ? (char) b : '?';
        }
        return new String(name);
    }

    // NESTED TYPES
    // A RIFF CHUNK: ITS IDENTIFIER AND WHERE ITS BODY LIES IN THE SOURCE
    private record Chunk(int fourCC, int at, int size) {}

    // THE BITSTREAM OF AN ANMF AND ITS ALPHA PLANE, NULL WHEN IT HAS NONE
    private record Bitstream(int fourCC, ByteBuffer bits, ByteBuffer alpha) {}

    // ONE FRAME ALREADY PARSED: ITS BITSTREAM (WRITABLE VIEWS, SO THE VP8 DECODER READS A HEAP SOURCE WITHOUT COPYING IT), WHERE
    // IT LIES ON THE UPRIGHT CANVAS AND HOW IT COMPOSES, OR ONLY THE ERROR ITS DECODER THROWS WHEN THE FRAME IS DUE
    static final class WebpPacket extends Packet {
        final ByteBuffer bits;
        final ByteBuffer alpha;
        final int fourCC;
        final int orientation;
        final int x;
        final int y;
        final int width;
        final int height;
        final boolean blend;
        final boolean dispose;
        final boolean still;      // ONE PICTURE THE SIZE OF THE CANVAS, WITH NOTHING TO COMPOSE
        final CodecException error;

        WebpPacket(final MediaInfo.Track track, final ByteBuffer bits, final ByteBuffer alpha, final int fourCC, final long timeMs, final long durationMs, final boolean key,
                   final int orientation, final int x, final int y, final int width, final int height, final boolean blend, final boolean dispose, final boolean still) {
            super(track, bits, timeMs, durationMs, key);
            this.bits = bits;
            this.alpha = alpha;
            this.fourCC = fourCC;
            this.orientation = orientation;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.blend = blend;
            this.dispose = dispose;
            this.still = still;
            this.error = null;
        }

        WebpPacket(final MediaInfo.Track track, final long timeMs, final long durationMs, final boolean key, final CodecException error) {
            super(track, ByteBuffer.allocate(0), timeMs, durationMs, key);
            this.bits = null;
            this.alpha = null;
            this.fourCC = 0;
            this.orientation = 1;
            this.x = 0;
            this.y = 0;
            this.width = 0;
            this.height = 0;
            this.blend = false;
            this.dispose = false;
            this.still = false;
            this.error = error;
        }
    }
}
