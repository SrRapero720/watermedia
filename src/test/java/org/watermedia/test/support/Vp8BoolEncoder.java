package org.watermedia.test.support;

import java.util.Arrays;

/** RFC 6386 section 7.3 boolean entropy encoder, the writer side of the VP8 bool decoder, for hand-crafted VP8 frames. */
public final class Vp8BoolEncoder {
    private byte[] out = new byte[64];
    private int size;
    private int range = 255;
    private long bottom;       // LOW END OF THE INTERVAL, 32 BITS
    private int bitCount = 24; // SHIFTS LEFT BEFORE THE NEXT OUTPUT BYTE

    /** Writes one bool whose probability of being false is {@code prob / 256}. */
    public Vp8BoolEncoder bool(final int prob, final boolean value) {
        final int split = 1 + (((this.range - 1) * prob) >> 8);
        if (value) {
            this.bottom += split;
            this.range -= split;
        } else {
            this.range = split;
        }
        while (this.range < 128) {
            this.range <<= 1;
            if ((this.bottom & (1L << 31)) != 0) this.carry();
            this.bottom = (this.bottom << 1) & 0xFFFF_FFFFL;
            if (--this.bitCount == 0) {
                this.put((int) (this.bottom >> 24));
                this.bottom &= (1 << 24) - 1;
                this.bitCount = 8;
            }
        }
        return this;
    }

    /** Writes an even-odds flag. */
    public Vp8BoolEncoder flag(final boolean value) { return this.bool(128, value); }

    /** Writes the {@code bits}-bit unsigned literal L(n), most significant bit first. */
    public Vp8BoolEncoder literal(final int bits, final int value) {
        for (int i = bits - 1; i >= 0; i--) this.flag(((value >> i) & 1) != 0);
        return this;
    }

    /** Writes a signed literal: the magnitude in {@code bits} bits, then the sign flag. */
    public Vp8BoolEncoder signed(final int bits, final int value) {
        return this.literal(bits, Math.abs(value)).flag(value < 0);
    }

    /** Flushes the interval and returns the partition bytes; the encoder is spent afterwards. */
    public byte[] finish() {
        int c = this.bitCount;
        long v = this.bottom;
        if ((v & (1L << (32 - c))) != 0) this.carry();
        v = (v << (c & 7)) & 0xFFFF_FFFFL;
        for (c >>= 3; --c >= 0;) v = (v << 8) & 0xFFFF_FFFFL;
        for (int i = 0; i < 4; i++) {
            this.put((int) (v >> 24));
            v = (v << 8) & 0xFFFF_FFFFL;
        }
        return Arrays.copyOf(this.out, this.size);
    }

    // UTILITY
    // A CARRY OUT OF bottom RIPPLES THROUGH THE 0xFF BYTES ALREADY WRITTEN
    private void carry() {
        int q = this.size;
        while (this.out[--q] == (byte) 0xFF) this.out[q] = 0;
        this.out[q]++;
    }

    private void put(final int b) {
        if (this.size == this.out.length) this.out = Arrays.copyOf(this.out, this.size * 2);
        this.out[this.size++] = (byte) b;
    }
}
