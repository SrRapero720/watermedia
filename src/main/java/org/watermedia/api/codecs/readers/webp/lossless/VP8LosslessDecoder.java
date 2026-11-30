package org.watermedia.api.codecs.readers.webp.lossless;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.watermedia.WaterMedia.LOGGER;

/** VP8L (lossless WebP) bitstream decoder: transforms, color cache, meta prefix codes and LZ77 backward references. */
public final class VP8LosslessDecoder {
    static final Marker IT = MarkerManager.getMarker(VP8LosslessDecoder.class.getSimpleName());
    /** Output pixels one decode may fill from zero bits past its bit bound, where only the declared size limits a constant fill. */
    public static final int MAX_FILL_PIXELS = 1 << 24; // 16 MPX COVERS EVERY REALISTIC SOLID IMAGE OR ALPHA PLANE
    // HARD HUFFMAN GROUP CAP: THE 16-BIT META CODE ALLOWS 65536 GROUPS OF 5 TABLES EACH, WHILE NO REAL ENCODER
    // GOES NEAR THIS (libwebp CAPS ITS ENTROPY IMAGE AT ~2600 BLOCKS, SO AT MOST THAT MANY GROUPS)
    private static final int MAX_GROUPS = 4_096;
    // MINIMUM BITS ONE GROUP CAN OCCUPY: 5 SIMPLE-CODE TABLES x 4 BITS (isSimple + numSymbols +
    // is8Bits + 1-BIT SYMBOL) EACH
    private static final int MIN_GROUP_BITS = 20;
    // BEST REAL LZ77 RATE (RFC 9649 PREFIX CODES): LENGTH PREFIX 23 COPIES 4096 PIXELS FOR 10 EXTRA BITS, 409.6 PER BIT
    private static final int MAX_PIXELS_PER_BIT = 410;

    private long fill; // OUTPUT PIXELS OF THE LATEST DECODE THAT ONLY THE FILL ALLOWANCE ADMITTED, OVER EVERY SUB-IMAGE

    /** Creates a decoder that reports, after each decode, the pixels it filled from zero bits. */
    public VP8LosslessDecoder() {}

    /** Decodes VP8L image data that starts past the 5-byte header into {@code width * height} ARGB pixels at stride {@code width}, held by {@code reuse} when it is long enough. */
    public int[] decode(final ByteBuffer data, final int width, final int height, final int[] reuse) throws CodecException {
        LOGGER.trace(IT, "Starting decode: {}x{}", width, height);
        this.fill = 0L;
        // THE SHARED PIXEL CAP COVERS EVERY SUB-IMAGE TOO: THEIR SIZES DERIVE FROM THE MAIN IMAGE'S
        if (width <= 0 || height <= 0 || (long) width * height > Limits.MAX_PIXELS)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_SIZE) + "Failed to decode the VP8L image due to invalid size: " + width + "x" + height + " (max " + Limits.MAX_PIXELS + " pixels)");
        final BitReader reader = new BitReader(data);
        final HuffmanDecoder huffman = new HuffmanDecoder(reader);

        // PARSE TRANSFORMS
        final List<Transform> transforms = new ArrayList<>();
        int currentWidth = width;
        int seenTransforms = 0;

        while (reader.readBool()) {
            final Transform.Type type = Transform.Type.VALUES[reader.read(2)];
            // RFC 9649: EACH TRANSFORM TYPE MAY APPEAR AT MOST ONCE; UNCHECKED REPEATS WOULD LET
            // A TINY FILE QUEUE THOUSANDS OF FULL-IMAGE INVERSE PASSES (CPU DOS)
            final int typeBit = 1 << type.ordinal();
            if ((seenTransforms & typeBit) != 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_TRANSFORM_DUP) + "Failed to decode the VP8L image due to duplicate transform: " + type);
            seenTransforms |= typeBit;
            LOGGER.trace(IT, "Reading transform type: {}", type);
            final Transform transform = this.readTransform(reader, huffman, type, currentWidth, height);
            transforms.add(transform);

            // COLOR INDEXING PACKS 1 << bits INDEXES PER PIXEL: EVERYTHING READ AFTER IT, ENTROPY
            // IMAGE AND MAIN IMAGE INCLUDED, LIVES AT THE PACKED WIDTH
            if (type == Transform.Type.COLOR_INDEXING)
                currentWidth = (currentWidth + (1 << transform.bits()) - 1) >> transform.bits();
        }

        // READ COLOR CACHE INFO
        final ColorCache colorCache = reader.readBool() ? new ColorCache(reader.read(4)) : null;
        final int colorCacheSize = colorCache != null ? colorCache.size() : 0;

        // READ META PREFIX CODES (ENTROPY IMAGE)
        final HuffmanGroup[] huffmanGroups;
        int[] metaPrefixImage = null;
        int metaBits = 0;
        int metaWidth = 0;

        if (reader.readBool()) {
            // MULTIPLE HUFFMAN GROUPS
            metaBits = reader.read(3) + 2;
            metaWidth = (currentWidth + (1 << metaBits) - 1) >> metaBits;
            final int metaHeight = (height + (1 << metaBits) - 1) >> metaBits;
            metaPrefixImage = this.decodeImage(reader, huffman, metaWidth, metaHeight);

            // EVERY BLOCK KEEPS ONLY ITS GROUP INDEX, CODED IN THE RED AND GREEN OF ITS ENTROPY PIXEL
            int maxCode = 0;
            for (int i = 0; i < metaPrefixImage.length; i++) {
                final int group = (metaPrefixImage[i] >> 8) & 0xFFFF;
                metaPrefixImage[i] = group;
                if (group > maxCode) maxCode = group;
            }

            final int numGroups = maxCode + 1;
            // GROUP-COUNT CAP BEFORE ANY TABLE IS READ: NO MORE GROUPS THAN ENTROPY PIXELS, THAN ONE PER
            // MIN_GROUP_BITS OF THE REMAINING STREAM, OR THAN MAX_GROUPS. UNCAPPED, A 1x1 IMAGE BUYS 65536 GROUPS
            // OF LIVE TABLES WITH A FEW KB
            final long maxGroups = Math.min(Math.min(MAX_GROUPS, metaPrefixImage.length),
                    (reader.remaining() * 8L + reader.bitsAvail()) / MIN_GROUP_BITS);
            if (numGroups > maxGroups)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_GROUPS) + "Failed to decode the VP8L image due to too many huffman groups: declared " + numGroups + ", max " + maxGroups);
            LOGGER.trace(IT, "VP8L huffman groups: declared={}, meta={}x{} (bits={}), colorCacheSize={}", numGroups, metaWidth, metaHeight, metaBits, colorCacheSize);

            // ONLY THE GROUPS SOME BLOCK NAMES ARE BUILT (AS libwebp DOES): THE OTHERS ARE PARSED AND DROPPED
            final boolean[] used = new boolean[numGroups];
            for (final int group: metaPrefixImage) used[group] = true;
            huffmanGroups = new HuffmanGroup[numGroups];
            for (int i = 0; i < numGroups; i++) huffmanGroups[i] = huffman.readGroup(colorCacheSize, used[i]);
        } else {
            // SINGLE HUFFMAN GROUP
            huffmanGroups = new HuffmanGroup[] { huffman.readGroup(colorCacheSize, true) };
        }

        // DECODE MAIN IMAGE, SIZED FOR THE UNPACKED ONE SO THE PALETTE CAN EXPAND IN PLACE
        final int[] pixels = this.decodeImageData(reader, currentWidth, height, (long) width * height, huffmanGroups,
                metaPrefixImage, metaBits, metaWidth, colorCache, reuse);

        // APPLY INVERSE TRANSFORMS IN REVERSE ORDER, EACH AT THE WIDTH IT WAS READ WITH: THOSE READ
        // AFTER COLOR INDEXING WORK ON THE PACKED ROWS, THE PALETTE THEN UNPACKS TO THE FULL WIDTH
        for (int i = transforms.size() - 1; i >= 0; i--) {
            final Transform t = transforms.get(i);
            switch (t.type()) {
                case COLOR_INDEXING -> ColorTransform.applyPalette(pixels, t.width(), height, t.data(), t.bits());
                case SUBTRACT_GREEN -> ColorTransform.addGreen(pixels, t.width() * height);
                case COLOR -> ColorTransform.inverse(pixels, t.width(), height, t.data(), t.bits());
                case PREDICTOR -> Predictor.inverse(pixels, t.width(), height, t.data(), t.bits());
            }
        }

        return pixels;
    }

    /** Returns the output pixels the latest decode admitted beyond its bit bound, through the zero-bit fill allowance alone. */
    public long fill() {
        return this.fill;
    }

    // UTILITY
    private Transform readTransform(final BitReader reader, final HuffmanDecoder huffman, final Transform.Type type, final int width, final int height) throws CodecException {
        return switch (type) {
            case PREDICTOR, COLOR -> {
                final int bits = reader.read(3) + 2;
                final int blockWidth = (width + (1 << bits) - 1) >> bits;
                final int blockHeight = (height + (1 << bits) - 1) >> bits;
                yield new Transform(type, width, bits, this.decodeImage(reader, huffman, blockWidth, blockHeight));
            }
            case SUBTRACT_GREEN -> new Transform(type, width, 0, null);
            case COLOR_INDEXING -> {
                final int tableSize = reader.read(8) + 1;
                final int[] colorTable = ColorTransform.decodeColorTable(this.decodeImage(reader, huffman, tableSize, 1));
                yield new Transform(type, width, ColorTransform.widthBits(tableSize), colorTable);
            }
        };
    }

    // DECODE SUB-IMAGE (FOR TRANSFORMS AND ENTROPY IMAGE)
    private int[] decodeImage(final BitReader reader, final HuffmanDecoder huffman, final int width, final int height) throws CodecException {
        // READ OPTIONAL COLOR CACHE FOR THIS SUB-IMAGE; THE ColorCache CTOR REJECTS OUT-OF-RANGE
        // BITS (A BITSTREAM ERROR PER SPEC) INSTEAD OF SILENTLY DROPPING THE DECLARED CACHE
        final ColorCache subCache = reader.readBool() ? new ColorCache(reader.read(4)) : null;
        final HuffmanGroup group = huffman.readGroup(subCache != null ? subCache.size() : 0, true);
        return this.decodeImageData(reader, width, height, (long) width * height, new HuffmanGroup[] { group }, null, 0, 0, subCache, null);
    }

    // DECODES width x height CODED PIXELS INTO AN ARRAY OF outPixels (reuse WHEN IT IS LONG ENOUGH). outPixels EXCEEDS
    // THE CODED COUNT ONLY FOR A MAIN IMAGE PACKED BY COLOR INDEXING
    private int[] decodeImageData(final BitReader reader, final int width, final int height, final long outPixels,
                                  final HuffmanGroup[] groups, final int[] metaImage,
                                  final int metaBits, final int metaWidth,
                                  final ColorCache colorCache, final int[] reuse) throws CodecException {
        // PIXEL FEASIBILITY BOUND BEFORE THE ALLOCATION: A NON-FILL GROUP SPENDS BITS ON EVERY TOKEN, AT MOST
        // MAX_PIXELS_PER_BIT PIXELS EACH, WHILE A GROUP WHOSE WHOLE TOKEN PATH IS ONE-SYMBOL IS A CONSTANT FILL THAT
        // ADDS AT MOST MAX_FILL_PIXELS OUTPUT PIXELS (FEWER CODED ONES WHEN COLOR INDEXING PACKS THEM)
        final long declared = (long) width * height;
        boolean constant = false;
        for (final HuffmanGroup group: groups) {
            if (group == null) continue; // NO BLOCK NAMES IT
            final int green = group.green().symbol();
            final int dist = group.dist().symbol();
            if (green >= 256 + 24 // COLOR CACHE CODE: RESOLVES WITHOUT READING ANY OTHER TABLE
                    || (green >= 0 && green < 256 && group.trivial())
                    || (green >= 256 && green < 260 && dist >= 0 && dist < 4)) { // LZ77 WITHOUT LENGTH/DISTANCE EXTRA BITS
                constant = true;
                break;
            }
        }
        final long bitBound = (reader.remaining() * 8L + reader.bitsAvail() + 1L) * MAX_PIXELS_PER_BIT;
        final long feasible = bitBound + (constant ? MAX_FILL_PIXELS * declared / outPixels : 0L);
        if (declared > feasible)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_PIXELS) + "Failed to decode the VP8L image due to too many pixels: declared " + declared + ", bitstream can encode at most " + feasible);
        // WHAT THE BITS CANNOT BOUND DECODES FROM ZERO BITS: REPORTED IN OUTPUT PIXELS, SO AN ANIMATION CAN CAP IT PER PASS
        if (declared > bitBound) this.fill += (declared - bitBound) * outPixels / declared;

        final int total = (int) declared;
        final int[] pixels = reuse != null && reuse.length >= outPixels ? reuse : new int[(int) outPixels];
        // THE GROUP CHANGES ONLY AT A BLOCK BOUNDARY: LOOKED UP WHEN x CROSSES ONE OR A COPY LANDS INSIDE A BLOCK
        final int blockMask = metaImage == null ? -1 : (1 << metaBits) - 1;
        HuffmanGroup group = groups[0];
        int pos = 0;
        int x = 0;
        int y = 0;

        while (pos < total) {
            if ((x & blockMask) == 0 && metaImage != null) group = groups[metaImage[(y >> metaBits) * metaWidth + (x >> metaBits)]];

            // READ GREEN/LENGTH SYMBOL
            final int code = group.green().read(reader);

            if (code < 256) {
                // LITERAL ARGB, READ RED, BLUE, ALPHA IN THAT ORDER UNLESS THEY ARE ALL ONE-SYMBOL
                final int argb;
                if (group.trivial()) {
                    argb = group.literal() | (code << 8);
                } else {
                    final int red = group.red().read(reader);
                    final int blue = group.blue().read(reader);
                    final int alpha = group.alpha().read(reader);
                    argb = (alpha << 24) | (red << 16) | (code << 8) | blue;
                }
                pixels[pos++] = argb;
                if (colorCache != null) colorCache.insert(argb);
                if (++x == width) { x = 0; y++; }
            } else if (code < 256 + 24) {
                // LZ77 BACKWARD REFERENCE
                final int length = LZ77.prefixToValue(code - 256, reader);
                final int distCode = group.dist().read(reader);
                final int distValue = LZ77.prefixToValue(distCode, reader);
                final int dist = LZ77.distanceToOffset(distValue, width);

                // RFC 9649: BACKWARD REFERENCES MUST STAY INSIDE THE ALREADY-DECODED PIXELS;
                // OUT-OF-RANGE DISTANCE OR OVERLONG LENGTH IS A BITSTREAM ERROR, NOT BEST-EFFORT
                if (dist > pos) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_BACKREF_START) + "Failed to decode the VP8L image due to backward reference before image start");
                if (pos + length > total) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_BACKREF_END) + "Failed to decode the VP8L image due to backward reference overrunning the image");

                // A ONE-PIXEL DISTANCE REPEATS ONE COLOR: A PLAIN FILL SKIPS THE STORE-TO-LOAD CHAIN OF THE COPY LOOP
                final int end = pos + length;
                if (dist == 1) {
                    final int argb = pixels[pos - 1];
                    for (int i = pos; i < end; i++) pixels[i] = argb;
                } else {
                    for (int i = pos; i < end; i++) pixels[i] = pixels[i - dist];
                }
                if (colorCache != null) for (int i = pos; i < end; i++) colorCache.insert(pixels[i]);
                pos = end;
                // ADVANCE COORDS BY THE COPIED RUN (ONE DIV PER TOKEN, NOT PER PIXEL)
                x += length;
                if (x >= width) { y += x / width; x %= width; }
                if ((x & blockMask) != 0 && metaImage != null) group = groups[metaImage[(y >> metaBits) * metaWidth + (x >> metaBits)]];
            } else {
                // COLOR CACHE
                if (colorCache == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_DECODER_NO_CACHE) + "Failed to decode the VP8L image due to color cache code without color cache");
                final int argb = colorCache.lookup(code - 256 - 24);
                pixels[pos++] = argb;
                colorCache.insert(argb);
                if (++x == width) { x = 0; y++; }
            }
        }

        return pixels;
    }

    // NESTED TYPES
    // THE FIVE PREFIX CODES OF ONE VP8L META GROUP. trivial MARKS RED, BLUE AND ALPHA AS ALL ONE-SYMBOL, SO EVERY
    // LITERAL IS literal WITH ITS GREEN AND READS NO BITS PAST IT (libwebp is_trivial_literal)
    record HuffmanGroup(
            HuffmanTable green,    // GREEN + LENGTH + COLOR CACHE
            HuffmanTable red,
            HuffmanTable blue,
            HuffmanTable alpha,
            HuffmanTable dist,     // DISTANCE
            boolean trivial,
            int literal
    ) {
        HuffmanGroup(final HuffmanTable green, final HuffmanTable red, final HuffmanTable blue, final HuffmanTable alpha, final HuffmanTable dist) {
            this(green, red, blue, alpha, dist, red.symbol() >= 0 && blue.symbol() >= 0 && alpha.symbol() >= 0,
                    (alpha.symbol() << 24) | (red.symbol() << 16) | blue.symbol());
        }
    }

    // width IS THE IMAGE WIDTH WHEN THE TRANSFORM WAS READ (libwebp xsize_): COLOR INDEXING PACKS SEVERAL
    // INDEXES PER PIXEL, SO EVERY TRANSFORM READ AFTER IT, AND ITS OWN INVERSE INPUT, USE THE PACKED WIDTH
    private record Transform(
            Type type,
            int width,         // WIDTH THE INVERSE OPERATES ON
            int bits,          // BLOCK SIZE BITS FOR PREDICTOR/COLOR, PIXEL PACKING BITS FOR COLOR_INDEXING
            int[] data         // PREDICTOR MODES, COLOR TRANSFORM ELEMENTS, OR COLOR TABLE
    ) {
        // ORDINALS ARE THE TWO-BIT WEBP TRANSFORM CODES: NEVER REORDER
        enum Type {
            PREDICTOR,       // 0
            COLOR,           // 1
            SUBTRACT_GREEN,  // 2
            COLOR_INDEXING;  // 3

            private static final Type[] VALUES = values();
        }
    }
}
