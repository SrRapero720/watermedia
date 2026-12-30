package org.watermedia.api.codecs.jpeg;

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
import org.watermedia.api.codecs.jpeg.JpegDecoder.HuffmanTable;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Reads a JPEG file held whole in memory and hands it over as one packet: 8-bit Huffman-coded baseline and progressive
 * pictures of one or three components. The markers, tables and scan headers are checked here, the entropy data by the
 * decoder. A valid process nobody implements throws {@link UnsupportedFormatException}.
 */
public final class JpegDemuxer extends Demuxer {
    private static final Marker IT = MarkerManager.getMarker(JpegDemuxer.class.getSimpleName());

    // DECODABLE FRAME TYPES. SOF1 IS BIT-IDENTICAL TO SOF0 FOR 8-BIT HUFFMAN DATA, SO IT SHARES readFrame()
    private static final int SOF0 = 0xC0;
    private static final int SOF1 = 0xC1;
    private static final int SOF2 = 0xC2;
    // FRAME TYPES THE DECODER DOES NOT IMPLEMENT. NAMED SO THEY ARE REJECTED EXPLICITLY: THE WHOLE 0xC0..0xCF BLOCK CARRIES
    // A SEGMENT LENGTH, SO THE GENERIC SKIP PATH WOULD SWALLOW THEM AS PADDING
    private static final int SOF3 = 0xC3;
    private static final int SOF5 = 0xC5;
    private static final int SOF6 = 0xC6;
    private static final int SOF7 = 0xC7;
    private static final int SOF9 = 0xC9;
    private static final int SOF10 = 0xCA;
    private static final int SOF11 = 0xCB;
    private static final int SOF13 = 0xCD;
    private static final int SOF14 = 0xCE;
    private static final int SOF15 = 0xCF;
    private static final int DHT = 0xC4;
    private static final int SOI = 0xD8;
    private static final int EOI = 0xD9;
    private static final int SOS = 0xDA;
    private static final int DQT = 0xDB;
    private static final int DRI = 0xDD;
    private static final int COM = 0xFE;
    private static final int APP0 = 0xE0;
    private static final int APP1 = 0xE1;
    private static final int APP2 = 0xE2;
    private static final int APP14 = 0xEE;
    private static final byte[] SIGNATURE = { (byte) 0xFF, (byte) SOI };
    // APPn PAYLOAD SIGNATURES
    private static final byte[] JFIF_SIGNATURE = { 'J', 'F', 'I', 'F', 0 };
    private static final byte[] EXIF_SIGNATURE = { 'E', 'x', 'i', 'f', 0, 0 };
    private static final byte[] XMP_SIGNATURE = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ICC_SIGNATURE = { 'I', 'C', 'C', '_', 'P', 'R', 'O', 'F', 'I', 'L', 'E', 0 };
    private static final byte[] ADOBE_SIGNATURE = { 'A', 'd', 'o', 'b', 'e' };
    // METADATA IS RETAINED FOR THE LIFETIME OF THE DEMUXER, SO THE COMMENT COUNT AND THE ASSEMBLED ICC PROFILE ARE CAPPED;
    // WHAT FALLS PAST EITHER CAP IS SKIPPED, NEVER A DECODE FAILURE
    private static final int MAX_COMMENTS = 64;
    private static final int MAX_ICC_BYTES = 8 << 20;
    // WORKING-SET CAP FOR ONE FRAME (COEFFICIENTS + SAMPLE PLANES + OUTPUT): MAX_PIXELS ALONE STILL ALLOWS 12 BYTES OF
    // COEFFICIENTS PER PIXEL ON 4:4:4
    private static final long MAX_FRAME_BYTES = 512L << 20;
    // SCAN CEILING (libjpeg-turbo USES THE SAME 100). EVERY SCAN REWALKS THE WHOLE COEFFICIENT GRID,
    // SO AN UNBOUNDED SOS CHAIN IS A CPU BOMB NO MATTER HOW LITTLE ENTROPY DATA EACH SCAN CARRIES.
    private static final int MAX_SCANS = 100;
    // POINT-TRANSFORM CEILING: Al ABOVE THIS SHIFTS COEFFICIENTS OUT OF ANY MEANINGFUL RANGE (libjpeg AGREES)
    private static final int MAX_APPROXIMATION = 13;

    private final MediaInfo info;
    private Picture picture;
    private boolean delivered;

    // PARSER STATE: THE TABLES IN FORCE AND THE FRAME AND ITS SCANS SO FAR
    private ByteBuffer data;
    private final int[][] quantTables = new int[4][];
    private final HuffmanTable[][] huffmanTables = new HuffmanTable[2][4];
    private final List<Scan> scans = new ArrayList<>();
    private Component[] components;
    private int width;
    private int height;
    private int maxH = 1;
    private int maxV = 1;
    private int mcusX;
    private int mcusY;
    private int restartInterval;
    private boolean progressive;

    // COLOR MODEL EVIDENCE AND THE METADATA SEGMENTS
    private final MediaMetadata metadata = new MediaMetadata();
    private boolean jfif;
    private int adobeTransform = -1;
    private byte[] exif;
    private byte[] xmp;
    private byte[][] icc;
    private int iccBytes;
    private int comments;

    /** Opens the JPEG that starts at the buffer's position, which does not move, sharing its bytes without a copy. */
    public JpegDemuxer(final ByteBuffer source) throws CodecException {
        this.data = source.slice();
        if (!DataTool.startsWith(this.data, 0, SIGNATURE))
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SIGNATURE) + "Failed to parse the JPEG stream due to missing signature");
        this.data.position(SIGNATURE.length);
        this.parse();
        if (this.comments > MAX_COMMENTS)
            LOGGER.warn(IT, "Skipped {} JPEG comments past the cap of {}", this.comments - MAX_COMMENTS, MAX_COMMENTS);

        if (this.components == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_FRAME_NOT_FOUND) + "Failed to build the JPEG frame due to frame header not found");
        for (final Component component: this.components) {
            component.quant = this.quantTables[component.quantTable];
            if (component.quant == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_COMPONENT_QUANT) + "Failed to build the JPEG component due to missing quantization table: " + component.quantTable);
        }
        // libjpeg RULE: JFIF MEANS YCbCr. OTHERWISE THE ADOBE TRANSFORM DECIDES (0 = NONE, SO RGB). OTHERWISE
        // COMPONENT IDS 'R', 'G', 'B' MEAN RGB AND ANYTHING ELSE YCbCr
        final boolean gray = this.components.length == 1;
        final boolean rgb = !gray && !this.jfif && (this.adobeTransform == 0 || (this.adobeTransform < 0
                && this.components[0].id == 'R' && this.components[1].id == 'G' && this.components[2].id == 'B'));

        int orientation = 1;
        if (this.exif != null) {
            orientation = Tiff.orientation(this.exif);
            this.metadata.put(MediaMetadata.METAKEY_EXIF, this.exif);
            this.metadata.put(MediaMetadata.METAKEY_ORIENTATION, orientation);
        }
        if (this.xmp != null) {
            this.metadata.put(MediaMetadata.METAKEY_XMP, this.xmp);
            Xmp.read(this.metadata, this.xmp);
        }
        if (this.icc != null) {
            // THE PROFILE IS PUBLISHED ONLY WHEN EVERY SLICE ARRIVED, JOINED IN SEQUENCE ORDER
            final ByteBuffer profile = ByteBuffer.allocate(this.iccBytes);
            boolean complete = true;
            for (final byte[] slice: this.icc) {
                if (slice == null) { complete = false; break; }
                profile.put(slice);
            }
            if (complete) this.metadata.put(MediaMetadata.METAKEY_ICC_PROFILE, profile.array());
        }

        this.picture = new Picture(this.data.clear(), this.width, this.height, this.maxH, this.maxV, this.mcusX, this.mcusY, this.progressive, rgb, orientation,
                this.components, List.copyOf(this.scans));
        // THE TRACK STATES THE SIZE ALREADY TURNED. GRAYSCALE STAYS ONE FULL-RANGE LUMA BYTE PER PIXEL
        final int shownWidth = orientation >= 5 ? this.height : this.width;
        final int shownHeight = orientation >= 5 ? this.width : this.height;
        final MediaInfo.Track track = new MediaInfo.Track(0, Codec.JPEG, MediaType.IMAGE, shownWidth, shownHeight, gray ? PixelFormat.GRAY : PixelFormat.BGRA, 8,
                gray ? Colorimetry.guess(PixelFormat.GRAY, shownWidth, shownHeight) : Colorimetry.SRGB, false, false, 0f, 1, 1, 0, 0, 0L, null, null);
        this.info = new MediaInfo(Muldex.JPEG, 0L, List.of(track), this.metadata);
    }

    // PUBLIC API
    @Override
    public MediaInfo info() { return this.info; }

    // INTERNAL API
    // THE PARSED FILE, FOR A DECODER THAT GOT IT AS A PLAIN PACKET
    Picture picture() { return this.picture; }

    // PROTECTED HOOKS
    @Override
    protected Packet read() {
        if (this.delivered) return null;
        this.delivered = true;
        return new JpegPacket(this.info.video(), this.picture);
    }

    @Override
    protected boolean move(final long timeMs) {
        this.delivered = false;
        return true;
    }

    @Override
    protected void free() {
        this.data = null;
        this.picture = null;
    }

    // PRIVATE HELPERS
    // WALKS EVERY MARKER, SKIPPING THE ENTROPY DATA OF EACH SCAN
    private void parse() throws CodecException {
        int marker = -1;
        while (this.data.hasRemaining()) {
            if (marker < 0) marker = readMarker(this.data);
            switch (marker) {
                case SOI -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_NESTED_SOI) + "Failed to parse the JPEG stream due to nested SOI marker");
                case EOI -> {
                    return;
                }
                case SOF0, SOF1, SOF2 -> this.readFrame(marker);
                case SOF3, SOF5, SOF6, SOF7, SOF9, SOF10, SOF11, SOF13, SOF14, SOF15 -> {
                    // NAME THE CODING PROCESS INSTEAD OF SKIPPING THE SEGMENT: SKIPPING LEAVES THE DECODE
                    // WITHOUT A FRAME HEADER AND IT DIES LATER ON THE MISLEADING "scan before frame header"
                    final String process = switch (marker) {
                        case SOF3 -> "lossless";
                        case SOF5, SOF6, SOF7 -> "hierarchical";
                        case SOF9, SOF10, SOF11 -> "arithmetic coding";
                        default -> "hierarchical arithmetic coding";
                    };
                    throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_FRAME_TYPE) + "Failed to decode the JPEG frame due to unsupported frame type FF" + hex(marker) + " (" + process + ")");
                }
                case DQT -> this.readQuantTables();
                case DHT -> this.readHuffmanTables();
                case DRI -> {
                    final ByteBuffer segment = this.segment();
                    if (segment.remaining() != 2) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DRI_LENGTH) + "Failed to read the JPEG DRI segment due to invalid length: " + (segment.limit() + 2));
                    this.restartInterval = readU16(segment);
                }
                case SOS -> {
                    if (this.scans.size() == MAX_SCANS) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SCAN_LIMIT) + "Failed to decode the JPEG scan due to too many scans (max " + MAX_SCANS + ")");
                    this.readScan();
                    // THE SCAN ENDS AT THE FIRST MARKER THAT IS NEITHER A STUFFED 0xFF NOR A RESTART, OR WITH THE FILE
                    marker = EOI;
                    while (this.data.hasRemaining() && marker == EOI) {
                        if (this.data.get() != (byte) 0xFF) continue;
                        int next = 0xFF;
                        while (next == 0xFF && this.data.hasRemaining()) next = this.data.get() & 0xFF;
                        if (next == EOI) return;
                        if (next != 0xFF && next != 0x00 && !isRestart(next)) marker = next;
                    }
                    continue;
                }
                case COM -> {
                    // METADATA NEVER FAILS A DECODE: COMMENTS PAST THE CAP ARE SKIPPED, NOT REJECTED. NO continue HERE:
                    // IT WOULD SKIP THE MARKER RESET BELOW AND PARSE THE NEXT MARKER'S BYTES AS ANOTHER COMMENT
                    final ByteBuffer segment = this.segment();
                    if (++this.comments <= MAX_COMMENTS) {
                        final byte[] text = new byte[segment.remaining()];
                        segment.get(text);
                        this.metadata.comment(new String(text, StandardCharsets.ISO_8859_1));
                    }
                }
                default -> {
                    // A SEGMENT WITHOUT A CONSUMER IS ONLY SKIPPED, SO ITS BODY IS DROPPED ON PURPOSE
                    if (isApp(marker)) this.readApp(marker);
                    else if (hasSegmentLength(marker)) this.segment();
                    else if (!isRestart(marker)) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_UNKNOWN_MARKER) + "Failed to parse the JPEG stream due to unknown marker FF" + hex(marker));
                }
            }
            marker = -1;
        }
    }

    // APPn SEGMENTS CARRY THE METADATA AND THE TWO FLAGS THAT DECIDE THE COLOR MODEL (JFIF, ADOBE TRANSFORM);
    // ANYTHING ELSE IS SKIPPED. ONLY THE FIRST EXIF AND XMP PACKETS COUNT, LATER DUPLICATES ARE IGNORED
    private void readApp(final int marker) throws CodecException {
        final ByteBuffer segment = this.segment();
        switch (marker) {
            case APP0 -> this.jfif |= DataTool.startsWith(segment, 0, JFIF_SIGNATURE);
            case APP1 -> {
                if (DataTool.startsWith(segment, 0, EXIF_SIGNATURE) && this.exif == null) this.exif = tail(segment, EXIF_SIGNATURE.length);
                else if (DataTool.startsWith(segment, 0, XMP_SIGNATURE) && this.xmp == null) this.xmp = tail(segment, XMP_SIGNATURE.length);
            }
            case APP2 -> {
                // "ICC_PROFILE\0", A 1-BASED SEQUENCE NUMBER, THE SLICE COUNT, THEN A SLICE OF THE PROFILE. MALFORMED,
                // INCONSISTENT OR OVERSIZED PROFILES ARE DROPPED BECAUSE THE PIXELS DO NOT DEPEND ON THEM
                if (this.iccBytes > MAX_ICC_BYTES || !DataTool.startsWith(segment, 0, ICC_SIGNATURE)
                        || segment.remaining() < ICC_SIGNATURE.length + 2) return;
                final int seq = segment.get(ICC_SIGNATURE.length) & 0xFF;
                final int count = segment.get(ICC_SIGNATURE.length + 1) & 0xFF;
                if (seq < 1 || seq > count) return;
                if (this.icc == null) this.icc = new byte[count][];
                if (count != this.icc.length || this.icc[seq - 1] != null) return;
                final byte[] slice = tail(segment, ICC_SIGNATURE.length + 2);
                this.iccBytes += slice.length;
                if (this.iccBytes > MAX_ICC_BYTES) {
                    this.icc = null;
                    return;
                }
                this.icc[seq - 1] = slice;
            }
            case APP14 -> {
                // "Adobe", VERSION, TWO FLAG WORDS, THEN THE TRANSFORM: 0 = NONE (RGB), 1 = YCbCr, 2 = YCCK
                if (DataTool.startsWith(segment, 0, ADOBE_SIGNATURE) && segment.remaining() >= 12)
                    this.adobeTransform = segment.get(11) & 0xFF;
            }
            default -> { }
        }
    }

    private void readFrame(final int marker) throws CodecException {
        // T.81 ALLOWS EXACTLY ONE FRAME HEADER. A REPEATED SOF DROPS THE PREVIOUS COEFFICIENT ARRAYS AND
        // ALLOCATES A FRESH ZEROED SET, SO PEAK MEMORY STAYS FLAT WHILE THE JVM IS FORCED TO ALLOCATE AND
        // ZERO TENS OF GIGABYTES FROM A FEW KILOBYTES OF 19-BYTE HEADERS
        if (this.components != null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_DUPLICATE) + "Failed to read the JPEG frame header due to duplicate frame header");

        final ByteBuffer segment = this.segment();
        if (segment.remaining() < 6) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_TRUNCATED) + "Failed to read the JPEG frame header due to truncated data");
        // T.81 BASELINE (SOF0) IS 8-BIT ONLY. EXTENDED AND PROGRESSIVE ALSO ALLOW 12 BITS, VALID BUT NOT IMPLEMENTED
        final int precision = readU8(segment);
        if (precision == 12 && marker != SOF0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_PRECISION_12) + "Failed to read the JPEG frame header due to unsupported sample precision: 12 bits");
        if (precision != 8) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_PRECISION) + "Failed to read the JPEG frame header due to invalid sample precision for frame type FF" + hex(marker) + ": " + precision + " bits");

        this.height = readU16(segment);
        this.width = readU16(segment);
        if (this.height == 0 && this.width > 0) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_DNL) + "Failed to read the JPEG frame header due to unsupported height defined by a DNL marker");
        // 16-BIT SOF AXES OTHERWISE OVERFLOW THE COEFFICIENT, SAMPLE AND BGRA INT MATH: A 23-BYTE HEADER
        // DECLARING 16384x16384x3 ASKS FOR 1 GiB OF COEFFICIENTS PER COMPONENT
        if (!Limits.fits(this.width, this.height))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_DIMENSIONS) + "Failed to read the JPEG frame header due to invalid dimensions: " + this.width + "x" + this.height
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");

        // ONE COMPONENT IS GRAYSCALE AND THREE ARE YCbCr OR RGB. TWO, FOUR (CMYK, YCCK) OR MORE ARE VALID BUT NOT IMPLEMENTED
        final int count = readU8(segment);
        if (count == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_NO_COMPONENTS) + "Failed to read the JPEG frame header due to no declared components");
        if (count != 1 && count != 3)
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_COMPONENT_COUNT) + "Failed to read the JPEG frame header due to unsupported component count: " + count + (count == 4 ? " (CMYK or YCCK)" : ""));
        // Lf MUST BE EXACTLY 8 + 3*Nf. WITHOUT THIS THE COMPONENT TRIPLETS BELOW ARE HAPPILY READ FROM
        // WHATEVER FOLLOWS THE SEGMENT (CVE-2013-6629 SHAPE). THE SLICE LIMIT TURNS THAT INTO A HARD ERROR
        if (segment.remaining() != count * 3)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_LENGTH) + "Failed to read the JPEG frame header due to malformed length: " + (segment.limit() + 2)
                    + " (expected " + (8 + count * 3) + " for " + count + " components)");

        this.progressive = marker == SOF2;
        this.components = new Component[count];
        for (int i = 0; i < count; i++) {
            final int id = readU8(segment);
            final int sampling = readU8(segment);
            final int h = sampling >>> 4;
            final int v = sampling & 0x0F;
            final int table = readU8(segment);
            // T.81 SAMPLING FACTORS ARE 1..4 PER AXIS AND THE RESAMPLER HANDLES EVERY SUCH LAYOUT, SO ANY OTHER IS MALFORMED
            if (h <= 0 || v <= 0 || h > 4 || v > 4) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_SAMPLING) + "Failed to read the JPEG frame header due to invalid sampling factor: " + h + "x" + v);
            if (table >= this.quantTables.length) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOF_QUANT_TABLE) + "Failed to read the JPEG frame header due to invalid quantization table: " + table);
            this.components[i] = new Component(id, h, v, table);
            this.maxH = Math.max(this.maxH, h);
            this.maxV = Math.max(this.maxV, v);
        }

        this.mcusX = ceilDiv(this.width, this.maxH * 8);
        this.mcusY = ceilDiv(this.height, this.maxV * 8);
        // OUTPUT BUFFER AT ITS BGRA WORST CASE. THE PLANAR LAYOUTS ARE STRICTLY CHEAPER
        long frameBytes = (long) this.width * this.height * 4L;
        for (final Component component: this.components) {
            // MCU-PADDED GRID: USED FOR STORAGE STRIDE AND INTERLEAVED (MCU) SCAN ITERATION
            component.blocksX = this.mcusX * component.h;
            component.blocksY = this.mcusY * component.v;
            // ACTUAL COMPONENT GRID: USED FOR NON-INTERLEAVED (SINGLE-COMPONENT) SCAN ITERATION.
            // PADDING BLOCKS PAST THESE BOUNDS ARE NOT CODED IN NON-INTERLEAVED SCANS (T.81 A.2.2).
            component.widthInBlocks = ceilDiv(this.width * component.h, this.maxH * 8);
            component.heightInBlocks = ceilDiv(this.height * component.v, this.maxV * 8);
            // 4 BYTES PER COEFFICIENT (int[]) PLUS 1 BYTE PER IDCT SAMPLE (byte[], ALLOCATED BY THE DECODER)
            frameBytes += (long) component.blocksX * component.blocksY * 64L * 5L;
        }
        // SUM THE WHOLE FRAME IN long BEFORE THE DECODER ALLOCATES ANYTHING: PER-AXIS AND PER-PIXEL CAPS BOUND ONE
        // COMPONENT, NOT THE SUM OVER COMPONENTS, AND EVERY int PRODUCT OF THE DECODER IS ONLY SAFE ONCE THIS PASSES
        if (frameBytes > MAX_FRAME_BYTES)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_FRAME_TOO_BIG) + "Failed to decode the JPEG frame due to excessive size: " + frameBytes + " bytes needed (max " + MAX_FRAME_BYTES + ")");
    }

    private void readQuantTables() throws CodecException {
        final ByteBuffer segment = this.segment();
        while (segment.hasRemaining()) {
            final int info = readU8(segment);
            final int precision = info >>> 4;
            final int table = info & 0x0F;
            if (table >= this.quantTables.length) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DQT_TABLE) + "Failed to read the JPEG DQT segment due to invalid quantization table: " + table);
            final int bytes = precision == 0 ? 64 : precision == 1 ? 128 : -1;
            if (bytes < 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DQT_PRECISION) + "Failed to read the JPEG DQT segment due to invalid quantization table precision: " + precision);
            if (segment.remaining() < bytes)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DQT_TRUNCATED) + "Failed to read the JPEG DQT segment due to truncated quantization table " + table + ": " + bytes
                        + " bytes declared, " + segment.remaining() + " left in segment");

            final int[] values = new int[64];
            for (int i = 0; i < 64; i++) {
                values[JpegDecoder.ZIGZAG[i]] = precision == 0 ? readU8(segment) : readU16(segment);
            }
            this.quantTables[table] = values;
        }
    }

    private void readHuffmanTables() throws CodecException {
        final ByteBuffer segment = this.segment();
        while (segment.hasRemaining()) {
            final int info = readU8(segment);
            final int type = info >>> 4;
            final int table = info & 0x0F;
            if (type > 1 || table >= 4) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DHT_TABLE) + "Failed to read the JPEG DHT segment due to invalid Huffman table");
            // THE 16 CODE-LENGTH COUNTS MUST FIT IN THIS SEGMENT. READ FROM THE PARENT BUFFER A THREE-BYTE
            // DHT WOULD ADOPT THE FOLLOWING MARKER AS TABLE DATA INSTEAD OF FAILING (CVE-2013-6629 SHAPE)
            if (segment.remaining() < 16)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DHT_COUNTS_TRUNCATED) + "Failed to read the JPEG DHT segment due to truncated Huffman table: 16 code counts needed, "
                        + segment.remaining() + " left in segment");

            final int[] counts = new int[17];
            int symbols = 0;
            for (int i = 1; i <= 16; i++) {
                counts[i] = readU8(segment);
                symbols += counts[i];
            }
            if (segment.remaining() < symbols)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_DHT_SYMBOLS_TRUNCATED) + "Failed to read the JPEG DHT segment due to truncated Huffman table: " + symbols + " symbols declared, "
                        + segment.remaining() + " left in segment");
            final int[] values = new int[symbols];
            for (int i = 0; i < symbols; i++) values[i] = readU8(segment);
            this.huffmanTables[type][table] = new HuffmanTable(counts, values);
        }
    }

    // READS A SCAN HEADER AND CHECKS EVERYTHING ITS DECODE RELIES ON, WITH THE TABLES IN FORCE AT THIS POINT OF THE FILE
    private void readScan() throws CodecException {
        if (this.components == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_BEFORE_SOF) + "Failed to read the JPEG scan header due to scan before frame header");
        final ByteBuffer segment = this.segment();
        if (!segment.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_TRUNCATED) + "Failed to read the JPEG scan header due to truncated data");
        final int count = readU8(segment);
        if (count <= 0 || count > this.components.length) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_COMPONENT_COUNT) + "Failed to read the JPEG scan header due to invalid component count");
        // Ls MUST BE EXACTLY 6 + 2*Ns: Ns COMPONENT PAIRS PLUS Ss, Se AND THE APPROXIMATION BYTE
        if (segment.remaining() != count * 2 + 3)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_LENGTH) + "Failed to read the JPEG scan header due to malformed length: " + (segment.limit() + 2)
                    + " (expected " + (6 + count * 2) + " for " + count + " components)");

        final int[] indexes = new int[count];
        for (int i = 0; i < count; i++) {
            final int id = readU8(segment);
            int index = 0;
            while (index < this.components.length && this.components[index].id != id) index++;
            if (index == this.components.length) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_UNKNOWN_COMPONENT) + "Failed to read the JPEG scan header due to unknown component: " + id);
            final Component component = this.components[index];
            final int tables = readU8(segment);
            component.dcTable = tables >>> 4;
            component.acTable = tables & 0x0F;
            // TABLE DESTINATION SELECTORS ARE 4-BIT FIELDS BUT ONLY 0..3 ARE VALID. huffmanTables IS [2][4],
            // SO AN UNCHECKED 4..15 SELECTOR INDEXES OUT OF BOUNDS (AIOOBE ESCAPING THE IOException CONTRACT)
            if (component.dcTable > 3 || component.acTable > 3)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SOS_SELECTOR) + "Failed to read the JPEG scan header due to invalid table selector: " + component.dcTable + "/" + component.acTable);
            indexes[i] = index;
        }
        final int ss = readU8(segment);
        final int se = readU8(segment);
        final int approximation = readU8(segment);
        final int ah = approximation >>> 4;
        final int al = approximation & 0x0F;

        if (this.progressive) {
            if (ss != 0 || se != 0) {
                if (count != 1) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_PROGRESSIVE_AC_COMPONENTS) + "Failed to decode the progressive JPEG scan, an AC scan must contain one component");
                if (ss < 1 || se > 63 || ss > se) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_PROGRESSIVE_AC_RANGE) + "Failed to decode the progressive JPEG scan due to invalid AC range");
            }
            // SUCCESSIVE APPROXIMATION (T.81 G.1.1.1.2): A REFINEMENT SCAN LOWERS THE POINT TRANSFORM BY EXACTLY ONE BIT
            if (al > MAX_APPROXIMATION || (ah != 0 && ah != al + 1))
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_PROGRESSIVE_APPROXIMATION) + "Failed to decode the progressive JPEG scan due to invalid successive approximation: Ah=" + ah + " Al=" + al);

            // SCAN ORDER: approx[k] IS THE POINT TRANSFORM COEFFICIENT k WAS LAST CODED AT (-1 NEVER). A LONE REFINEMENT SCAN WOULD
            // REFINE AN ALL-ZERO ARRAY, WALKING 63 POSITIONS PER BLOCK FOR NO BITS (ONE 15-BIT EOB BUYS 16384 BLOCKS OF WORK). THE
            // CHECK ALSO BOUNDS EFFORT TO ONE VISIT PER COEFFICIENT AND APPROXIMATION LEVEL
            for (final int index: indexes) {
                final Component component = this.components[index];
                for (int k = ss; k <= se; k++) {
                    if (ah == 0) {
                        if (component.approx[k] >= 0)
                            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_PROGRESSIVE_FIRST_PASS) + "Failed to decode the progressive JPEG scan due to duplicate first pass on component " + component.id + " coefficient " + k);
                    } else if (component.approx[k] != ah) {
                        throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_PROGRESSIVE_REFINEMENT) + "Failed to decode the progressive JPEG scan due to refinement scan on component " + component.id + " coefficient " + k
                                + " has no preceding pass at Al=" + ah);
                    }
                    component.approx[k] = al;
                }
            }
        }

        // A DC REFINEMENT SCAN READS RAW BITS AND NEEDS NO TABLE
        final HuffmanTable[] dc = new HuffmanTable[count];
        final HuffmanTable[] ac = new HuffmanTable[count];
        for (int i = 0; i < count; i++) {
            final Component component = this.components[indexes[i]];
            dc[i] = this.huffmanTables[0][component.dcTable];
            ac[i] = this.huffmanTables[1][component.acTable];
            if (this.progressive && se == 0 && ah != 0) continue;
            if (this.quantTables[component.quantTable] == null)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_MISSING_QUANT) + "Failed to decode the JPEG scan due to missing quantization table: " + component.quantTable);
            if (dc[i] == null)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_MISSING_DC_HUFFMAN) + "Failed to decode the JPEG scan due to missing DC Huffman table: " + component.dcTable);
            if ((se > 0 || !this.progressive) && ac[i] == null)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_MISSING_AC_HUFFMAN) + "Failed to decode the JPEG scan due to missing AC Huffman table: " + component.acTable);
        }
        this.scans.add(new Scan(indexes, dc, ac, ss, se, ah, al, this.restartInterval, this.data.position()));
    }

    // READS THE SEGMENT LENGTH AND RETURNS A VIEW BOUNDED TO ITS BODY, LEAVING THE PARENT BUFFER POSITIONED
    // ON THE NEXT MARKER. EVERY SUB-READ IS THEN CONFINED TO ITS OWN SEGMENT: A SHORT DECLARED LENGTH FAILS
    // INSIDE THE SLICE INSTEAD OF QUIETLY CONSUMING THE BYTES OF WHATEVER FOLLOWS.
    private ByteBuffer segment() throws CodecException {
        final int length = readU16(this.data);
        if (length < 2) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SEGMENT_LENGTH) + "Failed to read the JPEG segment due to invalid length: " + length);
        final int body = length - 2;
        if (this.data.remaining() < body)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_SEGMENT_TRUNCATED) + "Failed to read the JPEG segment due to truncated data: " + body + " bytes declared, "
                    + this.data.remaining() + " available");
        final ByteBuffer segment = this.data.slice(this.data.position(), body);
        this.data.position(this.data.position() + body);
        return segment;
    }

    // UTILITY
    private static int readMarker(final ByteBuffer input) throws CodecException {
        while (input.hasRemaining()) {
            if (readU8(input) != 0xFF) continue;
            int marker;
            do {
                if (!input.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_MARKER_TRUNCATED) + "Failed to read the JPEG marker due to truncated data");
                marker = readU8(input);
            } while (marker == 0xFF);
            if (marker == 0x00) continue;
            return marker;
        }
        throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_MARKER_NOT_FOUND) + "Failed to read the JPEG marker due to marker not found");
    }

    private static boolean hasSegmentLength(final int marker) {
        return marker >= 0xC0 && marker <= 0xFE && marker != SOI && marker != EOI && !isRestart(marker);
    }

    private static boolean isApp(final int marker) {
        return marker >= 0xE0 && marker <= 0xEF;
    }

    private static boolean isRestart(final int marker) {
        return marker >= 0xD0 && marker <= 0xD7;
    }

    private static int readU8(final ByteBuffer input) throws CodecException {
        if (!input.hasRemaining()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_JPEG_DEMUXER_UNEXPECTED_EOF) + "Failed to read the JPEG stream due to unexpected end of data");
        return input.get() & 0xFF;
    }

    private static int readU16(final ByteBuffer input) throws CodecException {
        return (readU8(input) << 8) | readU8(input);
    }

    private static int ceilDiv(final int value, final int divisor) {
        return (value + divisor - 1) / divisor;
    }

    private static String hex(final int value) {
        return String.format("%02X", value);
    }

    // COPIES THE SEGMENT BODY THAT FOLLOWS A SIGNATURE
    private static byte[] tail(final ByteBuffer segment, final int from) {
        final byte[] bytes = new byte[segment.remaining() - from];
        segment.get(from, bytes);
        return bytes;
    }

    // NESTED TYPES
    // ONE COMPONENT OF THE FRAME HEADER
    static final class Component {
        final int id;
        final int h;
        final int v;
        private final int quantTable;
        int[] quant;                // THE TABLE IN FORCE AT THE END OF THE FILE
        int blocksX;
        int blocksY;
        int widthInBlocks;
        int heightInBlocks;
        private int dcTable;
        private int acTable;
        // POINT TRANSFORM EACH COEFFICIENT WAS LAST CODED AT, -1 UNTIL A FIRST PASS COVERS IT
        private final int[] approx = new int[64];

        private Component(final int id, final int h, final int v, final int quantTable) {
            this.id = id;
            this.h = h;
            this.v = v;
            this.quantTable = quantTable;
            Arrays.fill(this.approx, -1);
        }
    }

    // ONE SCAN: ITS COMPONENTS BY INDEX WITH THE TABLES EACH ONE USES, ITS BAND, AND WHERE ITS ENTROPY DATA STARTS IN THE FILE
    record Scan(int[] components, HuffmanTable[] dc, HuffmanTable[] ac, int ss, int se, int ah, int al, int restartInterval, int at) {}

    // THE PARSED FILE. data SPANS ALL OF IT AND THE SIZE IS THE ONE BEFORE ITS EXIF ORIENTATION
    record Picture(ByteBuffer data, int width, int height, int maxH, int maxV, int mcusX, int mcusY, boolean progressive, boolean rgb, int orientation,
                   Component[] components, List<Scan> scans) {}

    // THE WHOLE FILE NEXT TO WHAT THE DEMUXER PARSED OF IT
    static final class JpegPacket extends Packet {
        final Picture picture;

        private JpegPacket(final MediaInfo.Track track, final Picture picture) {
            super(track, picture.data(), 0L, 0L, true);
            this.picture = picture;
        }
    }
}
