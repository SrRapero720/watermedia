package org.watermedia.api.codecs.readers.webp.lossless;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.test.support.ImageBytes;
import org.watermedia.test.support.ImageBytes.Bits;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Verifies the VP8L canonical {@link HuffmanTable}: single-symbol tables that consume no bits, one-bit two-symbol
 * tables, canonical builds from code lengths decoding LSB-first streams (an incomplete code included, whose unassigned
 * codes are refused), codes past the 8-bit root resolved through second-level tables in linear build time, and the
 * refusal of over-subscribed codes, of tables over the entry budget and of codes cut by the end of the data.
 */
@DisplayName("HuffmanTable")
public class HuffmanTableTest {

    // UTILITY
    private static BitReader reader(final int... bytes) {
        return new BitReader(ByteBuffer.wrap(new ImageBytes().raw(bytes).bytes()).order(ByteOrder.LITTLE_ENDIAN));
    }

    private static BitReader reader(final Bits bits) {
        return new BitReader(ByteBuffer.wrap(bits.bytes()));
    }

    private static HuffmanTable build(final int... codeLengths) throws CodecException {
        return HuffmanTable.build(codeLengths, codeLengths.length, new int[HuffmanTable.ROOT_SIZE], Integer.MAX_VALUE, true);
    }

    // CANONICAL CODES OF THE GIVEN LENGTHS (RFC 9649): CONSECUTIVE VALUES PER LENGTH, IN SYMBOL ORDER
    private static int[] canonical(final int[] codeLengths) {
        final int[] count = new int[16];
        for (final int len: codeLengths) count[len]++;
        count[0] = 0;
        final int[] next = new int[16];
        for (int len = 1, code = 0; len < 16; len++) {
            code = (code + count[len - 1]) << 1;
            next[len] = code;
        }
        final int[] codes = new int[codeLengths.length];
        for (int sym = 0; sym < codeLengths.length; sym++) if (codeLengths[sym] > 0) codes[sym] = next[codeLengths[sym]]++;
        return codes;
    }

    // APPENDS A PREFIX CODE AS SENT: ITS MOST SIGNIFICANT BIT FIRST
    private static void code(final Bits bits, final int code, final int length) {
        for (int i = length - 1; i >= 0; i--) bits.put(code >> i, 1);
    }

    // NESTED TYPES
    @Nested
    @DisplayName("Simple tables")
    class Simple {

        @TestFactory
        @DisplayName("A single-symbol table returns its symbol without consuming bits")
        Iterable<DynamicTest> singleSymbol() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final int symbol: new int[] { 0, 255 }) {
                tests.add(dynamicTest("Single symbol [" + symbol + "]", () -> {
                    final HuffmanTable table = HuffmanTable.simple(1, symbol, 0);
                    final BitReader reader = reader(0xFF, 0xFF);
                    for (int i = 0; i < 10; i++) assertEquals(symbol, table.read(reader), "read " + i);
                    assertEquals(2, reader.remaining(), "no bit consumed");
                }));
            }
            return tests;
        }

        @TestFactory
        @DisplayName("A two-symbol table maps bit 0 to the first symbol and bit 1 to the second")
        Iterable<DynamicTest> twoSymbols() {
            final List<DynamicTest> tests = new ArrayList<>();
            // BYTE 0xAA = 10101010: LSB-FIRST READ ORDER YIELDS sym0, sym1, sym0, sym1...
            for (final int[] pair: new int[][] { { 0, 1 }, { 100, 200 } }) {
                tests.add(dynamicTest("Two symbols [" + pair[0] + ", " + pair[1] + "]", () -> {
                    final HuffmanTable table = HuffmanTable.simple(2, pair[0], pair[1]);
                    final BitReader reader = reader(0xAA);
                    for (int i = 0; i < 8; i++) assertEquals(pair[i & 1], table.read(reader), "bit " + i);
                }));
            }
            return tests;
        }
    }

    @Nested
    @DisplayName("Canonical build")
    class Canonical {

        @Test
        @DisplayName("build() assigns canonical codes that decode an LSB-first stream")
        void buildFromCodeLengths() throws CodecException {
            // LENGTHS 1, 2, 3, 3 GIVE THE CODES 0, 10, 110, 111; SENT MOST SIGNIFICANT BIT FIRST, SYMBOLS 0, 1, 2, 3
            // ARE THE BIT SEQUENCE 0 10 110 111, PACKED LSB-FIRST INTO 0xDA 0x01
            final HuffmanTable table = build(1, 2, 3, 3, 0, 0, 0, 0);
            final BitReader reader = reader(0xDA, 0x01, 0x00, 0x00);
            for (int symbol = 0; symbol < 4; symbol++) assertEquals(symbol, table.read(reader), "symbol " + symbol);
            assertEquals(-1, table.symbol(), "a table of several codes reads bits");
        }

        @Test
        @DisplayName("All-zero code lengths collapse to symbol 0 and a single code to its symbol, both without reading bits")
        void edgeCaseCodeLengths() throws CodecException {
            assertEquals(0, build(new int[10]).symbol(), "no code at all is symbol 0");
            final int[] single = new int[10];
            single[5] = 1;
            final HuffmanTable table = build(single);
            final BitReader reader = reader(0xFF);
            assertEquals(5, table.read(reader));
            assertEquals(1, reader.remaining(), "a single code costs no bits");
        }

        @Test
        @DisplayName("Two equal 2-bit codes decode from an incomplete code, whose unassigned codes are refused")
        void twoSymbol2BitCodes() throws CodecException {
            // TWO SYMBOLS WITH EQUAL 2-BIT CODES 00 AND 01, AN UNDER-FULL CODE THE DECODER KEEPS ACCEPTING
            final int[] codeLengths = new int[280];
            codeLengths[0] = 2;
            codeLengths[1] = 2;
            final HuffmanTable table = build(codeLengths);
            // 0x22 READ LSB-FIRST TWO BITS AT A TIME IS 0 1, 0 0, 0 1, 0 0: CODES 01, 00, 01, 00
            final BitReader reader = reader(0x22);
            for (final int symbol: new int[] { 1, 0, 1, 0 }) assertEquals(symbol, table.read(reader));
            // A LEADING 1 BIT STARTS THE CODES 10 AND 11, WHICH NO SYMBOL OWNS
            final CodecException e = assertThrows(CodecException.class, () -> table.read(reader(0x01, 0x00, 0x00, 0x00)));
            assertEquals("(wm_err:5161) Failed to read the huffman code due to invalid code (code=1)", e.getMessage());
        }

        @Test
        @DisplayName("Over-subscribed code lengths are rejected, whether the table is kept or only validated")
        void overSubscribedCodeLengthsRejected() {
            // THREE LENGTH-1 CODES OVER-SUBSCRIBE THE TREE (KRAFT SUM 1.5 > 1); BUILDING THEM WOULD
            // COLLIDE IN THE TABLE, SO build() MUST REJECT IT INSTEAD OF DECODING TO GARBAGE
            final int[] lengths = { 1, 1, 1, 0, 0, 0, 0, 0 };
            final CodecException e = assertThrows(CodecException.class, () -> build(lengths));
            assertEquals("(wm_err:5160) Failed to build the huffman table due to over-subscribed code at length 1", e.getMessage());
            final CodecException dropped = assertThrows(CodecException.class, () -> HuffmanTable.build(lengths, 8, new int[HuffmanTable.ROOT_SIZE], Integer.MAX_VALUE, false));
            assertEquals(e.getMessage(), dropped.getMessage());
        }

        @Test
        @DisplayName("A table that is only validated builds nothing")
        void validatedOnly() throws CodecException {
            assertNull(HuffmanTable.build(new int[] { 1, 2, 3, 3 }, 4, new int[HuffmanTable.ROOT_SIZE], 0, false), "an unused group keeps no table, so no budget applies");
        }
    }

    @Nested
    @DisplayName("Two-level table")
    class TwoLevel {

        @Test
        @DisplayName("Codes of every length up to 15 bits decode through the root and the second-level tables")
        void everyLength() throws CodecException {
            // LENGTHS 1, 2, ..., 14, 15, 15 FORM A COMPLETE CODE: ONE SYMBOL PER LENGTH, THE LAST TWO SHARING 15 BITS
            final int[] lengths = new int[16];
            for (int sym = 0; sym < 15; sym++) lengths[sym] = sym + 1;
            lengths[15] = 15;
            final int[] codes = canonical(lengths);
            final int[] order = { 15, 0, 14, 8, 9, 1, 7, 13, 2, 12, 3, 11, 4, 10, 5, 6, 15, 15, 0 };
            final Bits bits = new Bits();
            for (final int sym: order) code(bits, codes[sym], lengths[sym]);
            bits.put(0, 15);
            final HuffmanTable table = build(lengths);
            final BitReader reader = reader(bits);
            for (int i = 0; i < order.length; i++) assertEquals(order[i], table.read(reader), "token " + i);
            assertEquals(256 + 128, table.size(), "one second-level table of 7 bits under the all-ones root slot");
        }

        @Test
        @DisplayName("Long codes spread over every root slot resolve each through its own second-level table")
        void everyRootSlot() throws CodecException {
            // 512 CODES OF 9 BITS: EACH ROOT SLOT POINTS AT A ONE-BIT TABLE HOLDING TWO SYMBOLS
            final int[] lengths = new int[512];
            Arrays.fill(lengths, 9);
            final int[] codes = canonical(lengths);
            final Bits bits = new Bits();
            for (int sym = 0; sym < 512; sym += 7) code(bits, codes[sym], 9);
            bits.put(0, 15);
            final HuffmanTable table = build(lengths);
            final BitReader reader = reader(bits);
            for (int sym = 0; sym < 512; sym += 7) assertEquals(sym, table.read(reader), "symbol " + sym);
            assertEquals(256 + 256 * 2, table.size());
        }

        @Test
        @DisplayName("Long codes in descending length order build in linear time")
        void linearBuild() throws CodecException {
            // THE GREEN ALPHABET OF AN 11-BIT CACHE, 1164 CODES OF 15 BITS AHEAD OF 1164 OF 14: AN INSERTION SORT BY
            // LENGTH SHIFTS 1.35 MILLION ENTRIES PER TABLE (SECONDS FOR THESE 2048 TABLES, ~20 MS WITHOUT IT)
            final int[] lengths = new int[2_328];
            for (int sym = 0; sym < lengths.length; sym++) lengths[sym] = sym < 1_164 ? 15 : 14;
            final int[] depths = new int[HuffmanTable.ROOT_SIZE];
            final long start = System.nanoTime();
            for (int i = 0; i < 2_048; i++) HuffmanTable.build(lengths, lengths.length, depths, Integer.MAX_VALUE, true);
            final long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMs < 1_000, () -> "2048 descending-length tables took " + elapsedMs + " ms");
        }

        @Test
        @DisplayName("A table over the entries left in the image budget is refused before it is built")
        void entryBudget() {
            // 512 CODES OF 9 BITS NEED 256 ROOT ENTRIES PLUS 256 TWO-ENTRY TABLES
            final int[] lengths = new int[512];
            Arrays.fill(lengths, 9);
            final CodecException e = assertThrows(CodecException.class, () -> HuffmanTable.build(lengths, 512, new int[HuffmanTable.ROOT_SIZE], 767, true));
            assertEquals("(wm_err:5163) Failed to build the huffman table due to entries over the image budget: 768 needed, 767 left", e.getMessage());
        }

        @Test
        @DisplayName("A long code cut by the end of the data is truncation")
        void truncatedLongCode() throws CodecException {
            // THE ONLY BYTE 0xFF STARTS WITH EIGHT 1 BITS, THE PREFIX OF THE 9-BIT CODE 111111110 OF SYMBOL 8
            final int[] lengths = new int[16];
            for (int sym = 0; sym < 15; sym++) lengths[sym] = sym + 1;
            lengths[15] = 15;
            final HuffmanTable table = build(lengths);
            final CodecException e = assertThrows(CodecException.class, () -> table.read(reader(0xFF)));
            assertEquals("(wm_err:5124) Failed to read the VP8L bitstream due to unexpected end of data: needed 9 bits, only 8 available", e.getMessage());
        }
    }
}
