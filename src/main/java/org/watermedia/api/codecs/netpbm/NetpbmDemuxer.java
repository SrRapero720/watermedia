package org.watermedia.api.codecs.netpbm;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Reads Netpbm: plain ASCII PBM, PGM and PPM ({@code P1} to {@code P3}), their binary variants ({@code P4} to {@code P6})
 * and PAM ({@code P7}) with the BLACKANDWHITE, GRAYSCALE and RGB tuple types, each with or without alpha. The file is one
 * packet.
 */
public final class NetpbmDemuxer extends Demuxer {
    // HEADER CEILINGS: P1..P6 CARRY FOUR NUMERIC TOKENS AND P7 A HANDFUL OF KEY-VALUE LINES, SO A HEADER THAT NEVER
    // TERMINATES (A P7 WITHOUT ENDHDR, AN ALL-COMMENT P4/P5/P6) IS REFUSED INSTEAD OF WALKING THE WHOLE BODY
    private static final int MAX_PLAIN_HEADER_BYTES = 4_096;
    private static final int MAX_PAM_HEADER_BYTES = 65_536;
    private static final byte[] ENDHDR = "ENDHDR".getBytes(StandardCharsets.US_ASCII);

    private ByteBuffer source;
    private final Header header;
    private final int raster;
    private final MediaInfo info;
    private boolean delivered;

    /** Opens the Netpbm file that starts at the buffer's position, which is not moved. */
    public NetpbmDemuxer(final ByteBuffer source) throws IOException {
        this.source = source.slice();
        final int digit = this.source.limit() < 2 || this.source.get(0) != 'P' ? 0 : this.source.get(1) - '0';
        if (digit < 1 || digit > 7) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_SIGNATURE) + "Failed to read Netpbm due to missing P1 to P7 signature");
        this.raster = headerEnd(this.source.duplicate().position(2), digit);
        this.header = Header.read(this.source.slice(0, this.raster));

        // THE PIXEL BUDGET IS WHAT THE DECODER RESERVES: A PER-AXIS CAP ALONE LETS A 15-BYTE HEADER RESERVE 1 GiB OF DIRECT MEMORY
        final int width = this.header.width(), height = this.header.height();
        if (!Limits.fits(width, height))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_DIMENSIONS) + "Failed to read Netpbm due to oversized dimensions: " + width + "x" + height
                    + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.info = new MediaInfo(Muldex.NETPBM, 0L, List.of(new MediaInfo.Track(0, Codec.NETPBM, MediaType.IMAGE, width, height, PixelFormat.BGRA, 8,
                Colorimetry.SRGB, this.header.tuplType().endsWith("_ALPHA"), false, 0f, 1, 1, 0, 0, 0L, null, null)), null);
    }

    // PUBLIC API
    @Override public MediaInfo info() { return this.info; }

    // PROTECTED HOOKS
    @Override
    protected Packet read() {
        if (this.delivered) return null;
        this.delivered = true;
        return new FilePacket(this.info.video(), this.source, this.header, this.raster);
    }

    @Override
    protected boolean move(final long timeMs) {
        this.delivered = false;
        return true;
    }

    // A CALLER THAT KEEPS THE CLOSED DEMUXER FOR ITS info() KEEPS NO FILE ALIVE
    @Override
    protected void free() {
        this.source = null;
    }

    // UTILITY
    static int next(final ByteBuffer in) {
        return in.hasRemaining() ? in.get() & 0xFF : -1;
    }

    // NETPBM WHITESPACE (C isspace()); THE HEADER SCAN, THE TOKEN PARSER AND THE PLAIN RASTER SHARE IT SO ALL THREE AGREE ON
    // WHERE A TOKEN ENDS
    static boolean whitespace(final int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0B || c == 0x0C;
    }

    // WHERE THE RASTER BEGINS, FROM A BUFFER POSITIONED PAST THE MAGIC: P1..P6 END AFTER THE LAST NUMERIC TOKEN'S TRAILING
    // WHITESPACE BYTE (CONSUMED), P7 AFTER THE "ENDHDR\n" LINE
    private static int headerEnd(final ByteBuffer in, final int version) throws CodecException {
        if (version == 7) {
            // READ UNTIL A LINE STARTING WITH "ENDHDR", THEN THROUGH ITS TERMINATOR
            int matched = 0;
            boolean ended = false;
            int last = -1;
            while (true) {
                final int b = next(in);
                if (b < 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_PAM_TRUNCATED) + "Failed to read the PAM header due to truncated data");
                if (in.position() > MAX_PAM_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_PAM_HEADER_SIZE) + "Failed to read the PAM header due to size over " + MAX_PAM_HEADER_BYTES + " bytes");
                if (ended) {
                    if (b == '\n') return in.position();
                    continue;
                }
                if (last == '\n' || last == -1) {
                    matched = b == ENDHDR[0] ? 1 : 0;
                } else if (matched > 0 && b == ENDHDR[matched]) {
                    ended = ++matched == ENDHDR.length;
                } else {
                    matched = 0;
                }
                last = b;
            }
        }

        // P1..P6: "Pn WSP width WSP height [WSP maxval] WSP" WITH '#' COMMENTS TO '\n'; BITMAPS (P1/P4) CARRY 3 TOKENS.
        // THE TOKEN RULES MUST MATCH Header.nextToken EXACTLY: THIS SCAN DECIDES WHERE THE RASTER STARTS AND
        // THAT ONE WHAT THE DIMENSIONS ARE, SO A DISAGREEMENT DESYNCS THEM
        final int expected = version == 1 || version == 4 ? 3 : 4;
        int tokens = 1; // "Pn" IS BEHIND THE CURSOR
        boolean inComment = false;
        boolean inToken = false;
        while (tokens < expected || inToken || inComment) {
            final int b = next(in);
            if (b < 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_HEADER_TRUNCATED) + "Failed to read the Netpbm header due to truncated data");
            if (in.position() > MAX_PLAIN_HEADER_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_HEADER_SIZE) + "Failed to read the Netpbm header due to size over " + MAX_PLAIN_HEADER_BYTES + " bytes");
            if (inComment) {
                if (b != '\n') continue;
                // FALL THROUGH ON THE TERMINATOR: A COMMENT'S NEWLINE IS ALSO WHITESPACE
                inComment = false;
            } else if (b == '#') {
                // '#' ENDS THE CURRENT TOKEN INSTEAD OF MERELY OPENING A COMMENT
                inComment = true;
                if (inToken) tokens++;
                inToken = false;
                continue;
            }
            if (!whitespace(b)) {
                inToken = true;
            } else if (inToken) {
                tokens++;
                inToken = false;
            }
        }
        return in.position();
    }

    // NESTED TYPES
    // THE WHOLE FILE WITH ITS PARSED HEADER AND WHERE ITS RASTER STARTS
    static final class FilePacket extends Packet {
        final ByteBuffer source;
        final Header header;
        final int raster;

        private FilePacket(final MediaInfo.Track track, final ByteBuffer source, final Header header, final int raster) {
            super(track, source, 0L, 0L, true);
            this.source = source;
            this.header = header;
            this.raster = raster;
        }
    }

    // PARSED HEADER OF ANY VARIANT; depth AND maxVal ARE NULL WHEN THE VARIANT DOES NOT DECLARE THEM, AND tuplType
    // FOLLOWS THE PAM SPEC SPELLING
    record Header(int version, int width, int height, Integer depth, Integer maxVal, String tuplType) {
        // TUPLTYPE IS THE ONLY FREE-FORM HEADER VALUE AND IT REACHES EXCEPTION MESSAGES (AND THE LOG) VERBATIM.
        // A REAL PAM HEADER IS UNDER 200 BYTES IN TOTAL, SO THIS IS ALREADY GENEROUS
        private static final int MAX_TUPLTYPE_CHARS = 256;

        // INTERNAL API
        // PARSES AND VALIDATES AN ASCII HEADER STARTING AT ITS "Pn" TOKEN: A PAM TUPLE TYPE OUTSIDE THE SIX THE READER
        // DECODES IS AN UnsupportedFormatException, A MALFORMED HEADER OR AN OUT-OF-RANGE VALUE A CodecException
        static Header read(final ByteBuffer data) throws CodecException {
            int version = 0;
            int width = 0;
            int height = 0;
            Integer depth = null;
            Integer maxVal = null;
            String tuplType = "";
            boolean tuplTypeSeen = false;
            int tokenIndex = 0;

            label:
            while (data.hasRemaining()) {
                final String token = nextToken(data);
                if (token.isEmpty()) break;
                tokenIndex++;

                if (tokenIndex == 1 && token.startsWith("P")) {
                    version = parseInt(token.substring(1));
                    continue;
                }

                switch (version) {
                    case 1, 4 -> {
                        switch (tokenIndex) {
                            case 2 -> width = parseInt(token);
                            case 3 -> {
                                height = parseInt(token);
                                break label;
                            }
                        }
                    }
                    case 2, 3, 5, 6 -> {
                        switch (tokenIndex) {
                            case 2 -> width = parseInt(token);
                            case 3 -> height = parseInt(token);
                            case 4 -> {
                                maxVal = parseInt(token);
                                break label;
                            }
                        }
                    }
                    case 7 -> {
                        // PAM: KEY-VALUE PAIRS UNTIL ENDHDR
                        switch (token) {
                            case "WIDTH" -> width = nextTokenInt(data);
                            case "HEIGHT" -> height = nextTokenInt(data);
                            case "DEPTH" -> depth = nextTokenInt(data);
                            case "MAXVAL" -> maxVal = nextTokenInt(data);
                            case "TUPLTYPE" -> {
                                // A REPEATED TUPLTYPE IS REJECTED: CONCATENATING THEM WOULD LET ONE FILE GROW AN UNBOUNDED STRING
                                if (tuplTypeSeen) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_TUPLTYPE_DUP) + "Failed to parse the PAM header due to duplicate TUPLTYPE");
                                tuplTypeSeen = true;
                                tuplType = readRestOfLine(data).trim();
                            }
                            case "ENDHDR" -> {
                                break label;
                            }
                        }
                    }
                    default -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_UNKNOWN_VERSION) + "Failed to parse the Netpbm header due to unknown version: " + version);
                }
            }

            if (width <= 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_WIDTH) + "Failed to parse the Netpbm header due to invalid WIDTH: " + width + ", it must be greater than 0");
            if (height <= 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_HEIGHT) + "Failed to parse the Netpbm header due to invalid HEIGHT: " + height + ", it must be greater than 0");

            // EVERYTHING BUT A BITMAP REQUIRES MAXVAL; A TRUNCATED HEADER LEAVES IT NULL AND NPEs THE DECODER UNDER A BLANKET CATCH
            if (version != 1 && version != 4 && maxVal == null)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_MAXVAL_MISSING) + "Failed to parse the Netpbm header due to missing MAXVAL for P" + version);
            if (maxVal != null && (maxVal <= 0 || maxVal > 65_535))
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_MAXVAL) + "Failed to parse the Netpbm header due to invalid MAXVAL: " + maxVal + ", it must be between 1 and 65535");

            if (version == 7) {
                // THE TUPLE TYPE BELOW BOUNDS DEPTH TO 1..4; A MISSING OR NON-POSITIVE ONE IS MALFORMED WHATEVER THE TYPE
                if (depth == null || depth <= 0)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_DEPTH) + "Failed to parse the PAM header due to invalid DEPTH: " + depth + ", it must be greater than 0");

                // DEPTH SIZES EVERY ROW AND IS THE ONE RASTER DIMENSION THE PIXEL CAP DOES NOT COVER, SO IT IS BOUND TO
                // THE TUPLE TYPE: "DEPTH 65535 / TUPLTYPE RGB" IS A 2 GiB ROW DESCRIBED BY 69 BYTES. ANY OTHER TUPLE TYPE
                // (OR NONE) IS VALID PAM WITH NO SAMPLE LAYOUT THE READER KNOWS, SO IT IS REFUSED BEFORE A RASTER IS SIZED
                final int expectedDepth = switch (tuplType) {
                    case "BLACKANDWHITE", "GRAYSCALE" -> 1;
                    case "BLACKANDWHITE_ALPHA", "GRAYSCALE_ALPHA" -> 2;
                    case "RGB" -> 3;
                    case "RGB_ALPHA" -> 4;
                    default -> throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_TUPLTYPE_UNSUPPORTED) + "Failed to parse the PAM header due to unsupported tuple type: " + (tuplType.isEmpty() ? "(none)" : tuplType));
                };
                if (depth != expectedDepth)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_DEPTH_MISMATCH) + "Failed to parse the PAM header due to DEPTH not matching TUPLTYPE: " + depth + " vs " + tuplType);
                if (tuplType.startsWith("BLACKANDWHITE") && maxVal != 1)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_BW_MAXVAL) + "Failed to parse the PAM header due to invalid MAXVAL for " + tuplType + ", it requires 1: " + maxVal);
            }

            return new Header(version, width, height, depth, maxVal, tuplType);
        }

        // UTILITY
        private static int nextTokenInt(final ByteBuffer buf) throws CodecException {
            final String valueToken = nextToken(buf);
            if (valueToken.isBlank()) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_TOKEN_BLANK) + "Failed to parse the integer token due to blank value");
            return parseInt(valueToken);
        }

        private static int parseInt(final String string) throws CodecException {
            try {
                return Integer.parseInt(string);
            } catch (final NumberFormatException e) {
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_TOKEN_NUMBER) + "Failed to parse the integer token due to invalid number", e);
            }
        }

        private static String nextToken(final ByteBuffer buf) {
            final StringBuilder sb = new StringBuilder();
            while (buf.hasRemaining()) {
                // & 0xFF: A BARE CAST SIGN-EXTENDS 0x80.. INTO U+FF80.., CORRUPTING THE TOKEN AND DOUBLING ITS FOOTPRINT
                final char c = (char) (buf.get() & 0xFF);
                if (c == '#') {
                    // A COMMENT ENDS THE CURRENT TOKEN AND RUNS TO END OF LINE, SO "1#x\n6384" STAYS THE TWO
                    // TOKENS EVERY REFERENCE DECODER READS INSTEAD OF MERGING INTO "16384"
                    while (buf.hasRemaining() && buf.get() != '\n') { /* SKIP THE COMMENT BODY */ }
                    if (!sb.isEmpty()) break;
                    continue;
                }
                if (whitespace(c)) {
                    if (!sb.isEmpty()) break;
                    continue;
                }
                sb.append(c);
            }
            return sb.toString();
        }

        // READS A TAG VALUE UP TO ITS END OF LINE. THE VALUE IS ATTACKER-CHOSEN AND IS INTERPOLATED INTO
        // MESSAGES THE PLAYER LOGS VERBATIM, SO IT IS BOUNDED AND EVERYTHING OUTSIDE PRINTABLE ASCII
        // BECOMES A SPACE: A RAW CR/LF WOULD LET AN IMAGE FORGE WHOLE LINES INTO latest.log
        private static String readRestOfLine(final ByteBuffer buf) throws CodecException {
            final StringBuilder sb = new StringBuilder();
            while (buf.hasRemaining()) {
                final char c = (char) (buf.get() & 0xFF);
                if (c == '\n') break;
                if (sb.length() >= MAX_TUPLTYPE_CHARS) throw new CodecException(DataTool.errCode(WaterMedia.ERR_NETPBMDEMUXER_TUPLTYPE_LONG) + "Failed to read the PAM TUPLTYPE due to excessive length");
                sb.append(c >= 0x20 && c < 0x7F ? c : ' ');
            }
            return sb.toString();
        }
    }
}
