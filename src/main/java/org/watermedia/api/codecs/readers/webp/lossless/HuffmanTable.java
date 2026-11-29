package org.watermedia.api.codecs.readers.webp.lossless;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.tools.DataTool;

import java.util.Arrays;

// CANONICAL LSB-FIRST VP8L PREFIX CODE AS A TWO-LEVEL TABLE (libwebp BuildHuffmanTable): A ROOT OF UP TO 8 BITS RESOLVES
// SHORT CODES IN ONE PROBE AND POINTS LONGER ONES AT A SECOND-LEVEL TABLE AS DEEP AS THE LONGEST CODE UNDER THAT PREFIX
final class HuffmanTable {
    private static final int ROOT_BITS = 8;
    private static final int MAX_LENGTH = 15;
    static final int ROOT_SIZE = 1 << ROOT_BITS; // LENGTH OF THE depths SCRATCH ARRAY build() TAKES

    // ENTRY: SYMBOL << 16 | CODE LENGTH. A ROOT ENTRY LONGER THAN ROOT_BITS POINTS AT ITS SECOND-LEVEL TABLE INSTEAD
    // (OFFSET << 16 | ROOT_BITS + TABLE BITS), LENGTH 0 IS A CODE NO SYMBOL OWNS. NULL FOR SINGLE-SYMBOL TABLES
    private final int[] table;
    private final int rootMask;
    private final int codeMask; // THE LONGEST CODE'S BITS, FOR THE INVALID CODE MESSAGE
    private final int symbol;

    private HuffmanTable(final int[] table, final int rootBits, final int maxLength, final int symbol) {
        this.table = table;
        this.rootMask = (1 << rootBits) - 1;
        this.codeMask = (1 << maxLength) - 1;
        this.symbol = symbol;
    }

    // BUILDS A TABLE FROM SYMBOL LENGTHS, REFUSING OVER-SUBSCRIBED CODES AND TABLES OF MORE THAN maxEntries ENTRIES.
    // depths IS A ROOT_SIZE SCRATCH ARRAY THE CALLER REUSES. WHEN keep IS FALSE THE CODE IS ONLY VALIDATED (NULL RESULT)
    static HuffmanTable build(final int[] codeLengths, final int alphabetSize, final int[] depths, final int maxEntries, final boolean keep) throws CodecException {
        // COUNT CODE LENGTHS
        final int[] count = new int[MAX_LENGTH + 1];
        int maxLength = 0;
        int symbols = 0;
        int last = 0;
        for (int sym = 0; sym < alphabetSize; sym++) {
            final int len = codeLengths[sym];
            if (len == 0) continue;
            count[len]++;
            if (len > maxLength) maxLength = len;
            symbols++;
            last = sym;
        }

        // RFC 9649: ONE CODED SYMBOL COSTS ZERO BITS, AND NO CODED SYMBOL AT ALL READS AS SYMBOL 0
        if (symbols <= 1) return keep ? new HuffmanTable(null, 0, 0, symbols == 1 ? last : 0) : null;

        // REJECT OVER-SUBSCRIBED CODES: THEY WOULD COLLIDE IN THE TABLE AND DECODE TO GARBAGE. INCOMPLETE (UNDER-FULL)
        // CODES STAY VALID BECAUSE REAL VP8L FILES EMIT THEM (E.G. TWO LENGTH-2 CODES): THEIR FREE CODES READ AS INVALID
        int left = 1;
        for (int len = 1; len <= maxLength; len++) {
            left = (left << 1) - count[len];
            if (left < 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_TABLE_OVERSUBSCRIBED) + "Failed to build the huffman table due to over-subscribed code at length " + len);
        }
        if (!keep) return null;

        // FIRST CANONICAL CODE OF EACH LENGTH: SYMBOLS TAKE CONSECUTIVE CODES IN SYMBOL ORDER WITHIN THEIR LENGTH
        final int[] nextCode = new int[MAX_LENGTH + 1];
        for (int len = 1, code = 0; len <= maxLength; len++) {
            code = (code + count[len - 1]) << 1;
            nextCode[len] = code;
        }

        // SIZE BEFORE ANY ALLOCATION: A LONG CODE'S FIRST 8 BITS PICK ITS ROOT SLOT, WHOSE SECOND-LEVEL TABLE MUST BE
        // AS DEEP AS THE LONGEST CODE UNDER IT. CODES ARE READ LSB-FIRST, SO EACH ONE IS MIRRORED INTO ITS INDEX
        final int rootBits = Math.min(maxLength, ROOT_BITS);
        final int rootSize = 1 << rootBits;
        int size = rootSize;
        if (maxLength > ROOT_BITS) {
            Arrays.fill(depths, 0);
            final int[] codes = nextCode.clone();
            for (int sym = 0; sym < alphabetSize; sym++) {
                final int len = codeLengths[sym];
                if (len <= ROOT_BITS) continue;
                final int slot = (Integer.reverse(codes[len]++) >>> (32 - len)) & (ROOT_SIZE - 1);
                if (len - ROOT_BITS > depths[slot]) depths[slot] = len - ROOT_BITS;
            }
            for (int slot = 0; slot < ROOT_SIZE; slot++) if (depths[slot] > 0) size += 1 << depths[slot];
        }
        if (size > maxEntries)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_TABLE_ENTRIES) + "Failed to build the huffman table due to entries over the image budget: " + size + " needed, " + maxEntries + " left");

        // SECOND-LEVEL TABLES FOLLOW THE ROOT IN SLOT ORDER, EACH ROOT SLOT POINTING AT ITS OWN
        final int[] table = new int[size];
        if (maxLength > ROOT_BITS) {
            int offset = ROOT_SIZE;
            for (int slot = 0; slot < ROOT_SIZE; slot++) {
                if (depths[slot] == 0) continue;
                table[slot] = (offset << 16) | (ROOT_BITS + depths[slot]);
                offset += 1 << depths[slot];
            }
        }

        // PLACE EVERY CODE: A CODE OF len BITS FILLS EVERY ENTRY WHOSE LOW len BITS ARE ITS MIRRORED CODE
        for (int sym = 0; sym < alphabetSize; sym++) {
            final int len = codeLengths[sym];
            if (len == 0) continue;
            final int reversed = Integer.reverse(nextCode[len]++) >>> (32 - len);
            final int entry = (sym << 16) | len;
            if (len <= rootBits) {
                for (int i = reversed; i < rootSize; i += 1 << len) table[i] = entry;
            } else {
                final int pointer = table[reversed & (ROOT_SIZE - 1)];
                final int start = pointer >>> 16;
                final int end = start + (1 << ((pointer & 0xFF) - ROOT_BITS));
                for (int i = start + (reversed >>> ROOT_BITS); i < end; i += 1 << (len - ROOT_BITS)) table[i] = entry;
            }
        }
        return new HuffmanTable(table, rootBits, maxLength, -1);
    }

    // BUILDS A ONE-SYMBOL ZERO-BIT TABLE OR A TWO-SYMBOL ONE-BIT TABLE (BIT 0 IS sym0)
    static HuffmanTable simple(final int numSymbols, final int sym0, final int sym1) {
        if (numSymbols == 1) return new HuffmanTable(null, 0, 0, sym0);
        return new HuffmanTable(new int[] { (sym0 << 16) | 1, (sym1 << 16) | 1 }, 1, 1, -1);
    }

    // THE SYMBOL THIS TABLE YIELDS WITHOUT CONSUMING A BIT, OR -1 WHEN IT READS BITS
    int symbol() {
        return this.symbol;
    }

    // ENTRIES THIS TABLE HOLDS
    int size() {
        return this.table == null ? 0 : this.table.length;
    }

    // DECODES THE NEXT SYMBOL, OR RETURNS THE SOLE SYMBOL WITHOUT CONSUMING BITS. NEAR EOF THE PEEK PADS WITH ZEROS,
    // WHICH STILL FINDS THE RIGHT ENTRY: A CODE THAT FITS THE REAL BITS IS UNIQUE, ONE THAT DOES NOT IS TRUNCATION
    int read(final BitReader reader) throws CodecException {
        final int[] table = this.table;
        if (table == null) return this.symbol;
        final int bits = reader.peek(MAX_LENGTH);
        int entry = table[bits & this.rootMask];
        if ((entry & 0xFF) > ROOT_BITS) entry = table[(entry >>> 16) + ((bits >>> ROOT_BITS) & ((1 << ((entry & 0xFF) - ROOT_BITS)) - 1))];
        final int len = entry & 0xFF;
        if (len == 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_TABLE_CODE_INVALID) + "Failed to read the huffman code due to invalid code (code=" + (bits & this.codeMask) + ")");
        reader.consume(len);
        return entry >>> 16;
    }
}
