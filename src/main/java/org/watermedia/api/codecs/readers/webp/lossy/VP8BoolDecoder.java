package org.watermedia.api.codecs.readers.webp.lossy;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.tools.DataTool;

// RFC6386 SECTION 7: BOOLEAN ENTROPY DECODER IN THE LIBWEBP FORM. value HOLDS UP TO 64 LOADED BITS, REFILLED 7 BYTES AT
// A TIME. THE 8-BIT WINDOW COMPARED WITH THE SPLIT SITS AT SHIFT bits, AND range IS STORED MINUS ONE (127 TO 254)
final class VP8BoolDecoder {
    // BYTES THE DECODER MAY FABRICATE PAST ITS PARTITION END BEFORE THE STREAM COUNTS AS TRUNCATED: THE RENORMALIZER
    // RUNS UP TO TWO BYTES AHEAD AND ENCODERS FLUSH A SHORT ZERO TAIL, SO A FEW PHANTOM BYTES ARE NORMAL AT THE END
    // OF A VALID PARTITION, BUT A FRAME'S WORTH OF THEM IS NOT
    private static final int MAX_PAD_BYTES = 16;
    private static final int REFILL_BYTES = 7;

    private final byte[] src;
    private final int start;
    private final int end;
    private int pos;     // NEXT BYTE TO LOAD, PAST end WHILE IMPLICIT ZERO BYTES ARE LOADED
    private long value;  // LOADED BITS NOT CONSUMED YET
    private int bits;    // SHIFT OF THE COMPARISON WINDOW IN value, NEGATIVE ONCE A REFILL IS DUE
    private int range;   // RANGE MINUS ONE

    // RFC6386 SECTION 7.3: DECODER INITIALIZATION OVER src[start, end), RANGE 255
    VP8BoolDecoder(final byte[] src, final int start, final int end) throws CodecException {
        if (end - start < 2) throw new CodecException(DataTool.errCode(WaterMedia.ERR_VP8_BOOL_SMALL) + "Failed to create the VP8 bool decoder due to small buffer");
        this.src = src;
        this.start = start;
        this.end = end;
        this.pos = start;
        this.range = 254;
        this.bits = -8;
        this.load();
    }

    // INTERNAL API
    // RFC6386 SECTION 7.3, READ_BOOL: prob IS P(FALSE) * 256 AND THE BIT IS SET WHEN THE WINDOW REACHES
    // SPLIT = 1 + (((RANGE - 1) * PROB) >> 8) (EQ 7.1), AND split HERE IS THAT VALUE MINUS ONE
    boolean readBool(final int prob) {
        if (this.bits < 0) this.load();
        int r = this.range;
        final int split = (r * prob) >>> 8;
        final boolean bit = (int) (this.value >>> this.bits) > split;
        if (bit) {
            r -= split;
            this.value -= (long) (split + 1) << this.bits;
        } else {
            r = split + 1;
        }
        // RENORMALIZE IN ONE BATCHED SHIFT: shift BRINGS THE RANGE BACK TO 128 OR MORE BY MOVING THE WINDOW DOWN
        final int shift = Integer.numberOfLeadingZeros(r) - 24;
        this.range = (r << shift) - 1;
        this.bits -= shift;
        return bit;
    }

    // RFC6386 SECTION 7.3: 50% PROBABILITY BOOL (FLAG)
    boolean readBool() {
        return this.readBool(128);
    }

    // RFC6386 SECTION 8: N-BIT UNSIGNED LITERAL L(N), MSB FIRST
    int readLit(final int n) {
        int r = 0;
        for (int i = 0; i < n; i++) r = (r << 1) | (this.readBool() ? 1 : 0);
        return r;
    }

    // RFC6386 SECTION 8, SIGNED LITERAL: MAGNITUDE FIRST, THEN THE SIGN BIT (1 = NEGATIVE)
    int readSigned(final int n) {
        final int mag = this.readLit(n);
        return this.readBool() ? -mag : mag;
    }

    // TRUE ONCE THE DECODER HAS RUN PAST ITS PARTITION BY MORE THAN A FLUSH TAIL. A BYTE-AT-A-TIME READER HOLDS 2 BYTES
    // AND READS ONE MORE PER 8 BITS SHIFTED OUT, SO ITS 17TH IMPLICIT ZERO BYTE COMES WHEN THE SHIFTED BITS REACH
    // 8 * (LENGTH + 15). THAT BOUND DOES NOT DEPEND ON HOW FAR AHEAD THIS DECODER HAS LOADED
    boolean eof() {
        final long shifted = 8L * (this.pos - this.start) - 8 - this.bits;
        return shifted >= 8L * (this.end - this.start + MAX_PAD_BYTES - 1);
    }

    // UTILITY
    // REFILLS THE WINDOW: 7 BYTES BIG-ENDIAN WHILE THEY LAST, THEN ONE AT A TIME, THEN ZEROS PAST THE PARTITION END. THE
    // WINDOW HOLDS FEWER THAN 8 BITS WHEN bits IS NEGATIVE, SO THE 56-BIT SHIFT NEVER REACHES THE SIGN BIT
    private void load() {
        final int p = this.pos;
        if (p + REFILL_BYTES <= this.end) {
            final byte[] s = this.src;
            this.value = this.value << 56 | (s[p] & 0xFFL) << 48 | (s[p + 1] & 0xFFL) << 40 | (s[p + 2] & 0xFFL) << 32
                    | (s[p + 3] & 0xFFL) << 24 | (s[p + 4] & 0xFFL) << 16 | (s[p + 5] & 0xFFL) << 8 | (s[p + 6] & 0xFFL);
            this.bits += 56;
            this.pos = p + REFILL_BYTES;
        } else {
            this.value = this.value << 8 | (p < this.end ? this.src[p] & 0xFF : 0);
            this.bits += 8;
            this.pos = p + 1;
        }
    }
}
