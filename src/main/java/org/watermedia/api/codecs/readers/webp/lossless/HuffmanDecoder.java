package org.watermedia.api.codecs.readers.webp.lossless;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.tools.DataTool;

import java.util.Arrays;

// READS THE VP8L PREFIX CODES OF ONE IMAGE: SIMPLE (ONE OR TWO SYMBOLS) OR LENGTH-CODED TABLES, GROUPED FIVE PER META
// GROUP. ONE INSTANCE SERVES A WHOLE DECODE, SO ITS SCRATCH ARRAYS AND ITS TABLE ENTRY BUDGET SPAN EVERY SUB-IMAGE
final class HuffmanDecoder {
    // CODE LENGTH CODE ORDER (RFC 9649 SECTION 3.7.2.1.2)
    private static final int[] CODE_LENGTH_ORDER = {
            17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15
    };
    private static final int CODE_LENGTH_CODES = 19;
    // LARGEST ALPHABET: GREEN WITH 256 LITERALS, 24 LENGTH CODES AND AN 11-BIT COLOR CACHE
    private static final int MAX_ALPHABET = 256 + 24 + 2_048;
    // TABLE ENTRIES ONE IMAGE MAY KEEP (16 MiB OF INT ENTRIES): A REAL GROUP TAKES ~1000 (MAX_GROUPS OF THEM FIT), BUT
    // ~28 BYTES OF LENGTH CODES BUY ~5000, SO 4096 HOSTILE GROUPS WOULD OTHERWISE KEEP 80 MiB
    private static final int MAX_TABLE_ENTRIES = 1 << 22;

    private final BitReader reader;
    private final int[] lengths = new int[MAX_ALPHABET];
    private final int[] codeLengthLengths = new int[CODE_LENGTH_CODES];
    private final int[] depths = new int[HuffmanTable.ROOT_SIZE];
    private int entries;

    HuffmanDecoder(final BitReader reader) {
        this.reader = reader;
    }

    // INTERNAL API
    // READS THE GREEN, RED, BLUE, ALPHA AND DISTANCE TABLES OF ONE GROUP. GREEN HOLDS 256 LITERALS, 24 LENGTH CODES AND
    // THE COLOR CACHE, RED, BLUE AND ALPHA 256 SYMBOLS EACH, DISTANCE 40. A GROUP NOT KEPT IS PARSED, VALIDATED AND DROPPED (NULL)
    VP8LosslessDecoder.HuffmanGroup readGroup(final int colorCacheSize, final boolean keep) throws CodecException {
        final HuffmanTable green = this.readTable(256 + 24 + colorCacheSize, keep);
        final HuffmanTable red = this.readTable(256, keep);
        final HuffmanTable blue = this.readTable(256, keep);
        final HuffmanTable alpha = this.readTable(256, keep);
        final HuffmanTable dist = this.readTable(40, keep);
        return keep ? new VP8LosslessDecoder.HuffmanGroup(green, red, blue, alpha, dist) : null;
    }

    // UTILITY
    // READS ONE SIMPLE OR LENGTH-CODED TABLE FOR THE DECLARED ALPHABET SIZE
    private HuffmanTable readTable(final int alphabetSize, final boolean keep) throws CodecException {
        final BitReader reader = this.reader;
        if (reader.readBool()) {
            // SIMPLE CODE: ONE OR TWO SYMBOLS, THE FIRST OF 1 OR 8 BITS, THE SECOND ALWAYS OF 8
            final int numSymbols = reader.read(1) + 1;
            final int sym0 = reader.read(1 + 7 * reader.read(1));
            if (sym0 >= alphabetSize) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_SYMBOL_0) + "Failed to read the VP8L simple code due to symbol out of range: " + sym0);
            int sym1 = 0;
            if (numSymbols == 2) {
                sym1 = reader.read(8);
                if (sym1 >= alphabetSize) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_SYMBOL_1) + "Failed to read the VP8L simple code due to symbol out of range: " + sym1);
            }
            if (!keep) return null;
            final HuffmanTable table = HuffmanTable.simple(numSymbols, sym0, sym1);
            this.entries += table.size();
            return table;
        }

        // THE CODE LENGTH CODE: ITS OWN LENGTHS COME FIRST, IN CODE_LENGTH_ORDER. ITS CODES ARE AT MOST 7 BITS (128
        // ENTRIES) AND NEVER OUTLIVE THIS TABLE, SO THEY STAY OUT OF THE BUDGET
        final int[] codeLengthLengths = this.codeLengthLengths;
        Arrays.fill(codeLengthLengths, 0);
        final int numCodeLengthCodes = reader.read(4) + 4;
        for (int i = 0; i < numCodeLengthCodes; i++) codeLengthLengths[CODE_LENGTH_ORDER[i]] = reader.read(3);
        final HuffmanTable codeLengthTable = HuffmanTable.build(codeLengthLengths, CODE_LENGTH_CODES, this.depths, Integer.MAX_VALUE, true);

        int maxSymbol = alphabetSize;
        if (reader.readBool()) {
            maxSymbol = 2 + reader.read(2 + 2 * reader.read(3));
            if (maxSymbol > alphabetSize) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_MAX_SYMBOL) + "Failed to read the VP8L prefix code due to max symbol over the alphabet size");
        }

        // maxSymbol COUNTS CODE-LENGTH TOKENS, NOT SYMBOL POSITIONS: A REPEAT CODE (16/17/18) CONSUMES ONE TOKEN
        // BUT FILLS SEVERAL SYMBOLS, AS IN libwebp ReadHuffmanCodeLengths
        final int[] codeLengths = this.lengths;
        Arrays.fill(codeLengths, 0, alphabetSize, 0);
        int prevCodeLen = 8;
        int symbol = 0;
        int tokensRemaining = maxSymbol;
        while (symbol < alphabetSize && tokensRemaining > 0) {
            tokensRemaining--;
            final int code = codeLengthTable.read(reader);
            if (code < 16) {
                // LITERAL CODE LENGTH
                codeLengths[symbol++] = code;
                if (code != 0) prevCodeLen = code;
            } else if (code == 16) {
                // REPEAT PREVIOUS
                final int repeat = 3 + reader.read(2);
                if (symbol + repeat > alphabetSize)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_REPEAT_CODE) + "Failed to read the VP8L prefix code due to repeat code overflow: symbol=" + symbol + ", repeat=" + repeat + ", alphabetSize=" + alphabetSize);
                Arrays.fill(codeLengths, symbol, symbol + repeat, prevCodeLen);
                symbol += repeat;
            } else if (code == 17) {
                // REPEAT ZERO (SHORT)
                final int repeat = 3 + reader.read(3);
                if (symbol + repeat > alphabetSize)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_ZERO_SHORT) + "Failed to read the VP8L prefix code due to repeat zero overflow: symbol=" + symbol + ", repeat=" + repeat + ", alphabetSize=" + alphabetSize);
                symbol += repeat;
            } else {
                // REPEAT ZERO (LONG)
                final int repeat = 11 + reader.read(7);
                if (symbol + repeat > alphabetSize)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8L_HUFFMAN_ZERO_LONG) + "Failed to read the VP8L prefix code due to repeat zero overflow: symbol=" + symbol + ", repeat=" + repeat + ", alphabetSize=" + alphabetSize);
                symbol += repeat;
            }
        }

        final HuffmanTable table = HuffmanTable.build(codeLengths, alphabetSize, this.depths, MAX_TABLE_ENTRIES - this.entries, keep);
        if (table != null) this.entries += table.size();
        return table;
    }
}
