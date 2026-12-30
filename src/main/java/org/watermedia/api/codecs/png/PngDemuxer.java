package org.watermedia.api.codecs.png;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.Xmp;
import org.watermedia.api.codecs.common.png.ACTL;
import org.watermedia.api.codecs.common.png.BKGD;
import org.watermedia.api.codecs.common.png.CHRM;
import org.watermedia.api.codecs.common.png.CICP;
import org.watermedia.api.codecs.common.png.CLLI;
import org.watermedia.api.codecs.common.png.ColorType;
import org.watermedia.api.codecs.common.png.EXIF;
import org.watermedia.api.codecs.common.png.FCTL;
import org.watermedia.api.codecs.common.png.FDAT;
import org.watermedia.api.codecs.common.png.GAMA;
import org.watermedia.api.codecs.common.png.HIST;
import org.watermedia.api.codecs.common.png.ICCP;
import org.watermedia.api.codecs.common.png.IDAT;
import org.watermedia.api.codecs.common.png.IEND;
import org.watermedia.api.codecs.common.png.IHDR;
import org.watermedia.api.codecs.common.png.ITXT;
import org.watermedia.api.codecs.common.png.MDCV;
import org.watermedia.api.codecs.common.png.PHYS;
import org.watermedia.api.codecs.common.png.PLTE;
import org.watermedia.api.codecs.common.png.PngChunk;
import org.watermedia.api.codecs.common.png.SBIT;
import org.watermedia.api.codecs.common.png.SPLT;
import org.watermedia.api.codecs.common.png.SRGB;
import org.watermedia.api.codecs.common.png.TEXT;
import org.watermedia.api.codecs.common.png.TIME;
import org.watermedia.api.codecs.common.png.TRNS;
import org.watermedia.api.codecs.common.png.ZTXT;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MathUtil;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import static org.watermedia.WaterMedia.LOGGER;
import static org.watermedia.api.codecs.common.Limits.MAX_DIM;
import static org.watermedia.api.codecs.common.Limits.MAX_PIXELS;

/**
 * Reads PNG and APNG following the PNG Specification Third Edition (W3C Recommendation 24 June 2025): the header, every
 * metadata chunk and one packet per frame, without inflating a pixel.
 *
 * @see <a href="https://www.w3.org/TR/png-3/">PNG Specification Third Edition</a>
 */
public final class PngDemuxer extends Demuxer {
    private static final Marker IT = MarkerManager.getMarker(PngDemuxer.class.getSimpleName());

    private static final byte[] MAGIC = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    // SECURITY CAPS
    private static final int MAX_ANCILLARY_CHUNKS = 64;
    private static final long MAX_ANCILLARY_BYTES = 4L << 20;
    private static final int MAX_TEXT_ENTRIES = 256;
    private static final long MAX_TEXT_BYTES = 4L << 20;
    // INFLATE BATCH: ROW-SIZED CALLS KEEP ZLIB OFF ITS FAST PATH, AND EVERY CALL COPIES UP TO 32 KiB INTO ITS WINDOW
    private static final int STAGE_BYTES = 256 * 1_024;
    // DEFLATE'S BEST RATIO: A 258-BYTE MATCH COSTS 2 BITS AT LEAST (1-BIT LENGTH AND DISTANCE CODES), SO A BYTE INFLATES TO
    // 1032 AT MOST, AND BLOCK HEADERS, THE FIRST LITERAL AND THE CHECKSUM ONLY SPEND BITS: THE BOUND NEEDS NO SLACK
    private static final long MAX_INFLATE_RATIO = 1_032L;
    // THE iTXt KEYWORD THAT CARRIES AN XMP PACKET
    private static final String XMP_KEYWORD = "XML:com.adobe.xmp";

    // ADAM7 INTERLACING PASS PARAMETERS
    static final int[] ADAM7_X_START = {0, 4, 0, 2, 0, 1, 0};
    static final int[] ADAM7_Y_START = {0, 0, 4, 0, 2, 0, 1};
    static final int[] ADAM7_X_STEP = {8, 8, 4, 4, 2, 2, 1};
    static final int[] ADAM7_Y_STEP = {8, 8, 8, 4, 4, 2, 2};

    // GAMMA
    private static final float SRGB_GAMMA = 2.2f;
    private static final float DEFAULT_GAMMA = 2.2f;
    private static final float DISPLAY_GAMMA = 2.2f;

    private ByteBuffer source; // THE WHOLE FILE, NEVER MOVED, SO THE PACKETS READ IT FROM ANY THREAD
    private ByteBuffer data;   // THE SAME BYTES, WALKED BY THIS DEMUXER
    private ByteBuffer crcView;
    private final CRC32 crc = new CRC32();
    private final Header header;
    private final MediaInfo info;
    private final MediaInfo.Track track;

    // PARSED STATE
    private IHDR ihdr;
    private PLTE plte;
    private TRNS trns;
    private BKGD bkgd;
    private GAMA gamma;
    private SRGB srgb;
    private CICP cicp;
    private final MediaMetadata metadata = new MediaMetadata();
    private final Map<String, List<String>> texts = new HashMap<>();
    private final Map<String, List<String>> compressedTexts = new HashMap<>();
    private final Map<String, List<String>> internationalTexts = new HashMap<>();
    private final Map<String, List<byte[]>> ancillaryChunks = new HashMap<>();
    private final Map<String, int[]> suggestedPalettes = new HashMap<>();
    // METADATA BUDGETS AND THE ONE-TIME SKIP WARNING
    private int ancillaryRetained;
    private long ancillaryBytes;
    private int textEntries;
    private long textBytes;
    private boolean iccRead;
    private boolean ancillaryWarned;
    private boolean started; // THE HEADER IS BUILT: A LATER tRNS OR bKGD IS MISPLACED

    // READING STATE
    private PngChunk pending; // THE fcTL THAT OPENS THE NEXT FRAME
    private boolean atData;   // THE NEXT FRAME OPENS WITH THE IDAT AT THE CURSOR (A STILL IMAGE)
    private int animFrames;   // fcTL-DRIVEN FRAMES READ IN THIS PASS
    private int batch;        // INFLATE BATCH OF THE LARGEST FRAME READ SO FAR, AT MOST STAGE_BYTES
    private long timeMs;
    // STATE AT THE FIRST FRAME, WHERE move() GOES BACK TO
    private final int firstPos;
    private final PngChunk firstChunk;
    private final boolean firstAtData;

    /** Opens the PNG or APNG file that starts at the buffer's position, which is not moved. */
    public PngDemuxer(final ByteBuffer source) throws IOException {
        this.source = source.slice();
        this.data = this.source.duplicate();
        this.crcView = this.source.duplicate();
        if (!DataTool.startsWith(this.data, 0, MAGIC)) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_SIGNATURE) + "Failed to read the PNG stream due to missing signature");

        // WALK THE CHUNK LAYOUT WITHOUT CRC FOR THE acTL PLAYS AND THE fcTL DELAYS. ONE FRAME PAST THE CAP IS ENOUGH: read()
        // REFUSES THAT FRAME ANYWAY
        final ByteBuffer layout = this.source.duplicate().position(MAGIC.length);
        final List<Long> delays = new ArrayList<>();
        int declaredFrames = 0;
        int plays = 1;
        int firstWidth = 0, firstHeight = 0;
        boolean holes = false; // WHETHER A DISPOSAL LEAVES PART OF THE CANVAS EMPTY
        while (layout.remaining() >= 12 && delays.size() <= Limits.MAX_FRAMES) {
            final int length = layout.getInt();
            final int type = layout.getInt();
            // LONG MATH: length+4 OVERFLOWS int FOR length >= 0x7FFFFFFC, BYPASSING THE BOUNDS CHECK
            if (length < 0 || layout.remaining() < (long) length + 4) break;
            final int at = layout.position();
            if (type == ACTL.SIGNATURE && length >= ACTL.LENGTH) {
                declaredFrames = layout.getInt(at);
                // num_plays IS UNSIGNED, SO A HIGH-BIT VALUE READS BACK NEGATIVE: ANY NON-POSITIVE COUNT LOOPS FOREVER
                plays = Math.max(0, layout.getInt(at + 4));
            } else if (type == FCTL.SIGNATURE && length == FCTL.LENGTH) {
                final int dispose = layout.get(at + 24);
                if (delays.isEmpty()) {
                    firstWidth = layout.getInt(at + 4);
                    firstHeight = layout.getInt(at + 8);
                    holes = dispose == FCTL.DISPOSE_OP_PREVIOUS;
                }
                holes |= dispose == FCTL.DISPOSE_OP_BACKGROUND;
                final int den = DataTool.u16(layout, at + 22, layout.order());
                // THE BROWSER FLOOR, AS THE PACKETS REPORT IT (A STILL IMAGE DROPS THESE DELAYS BELOW)
                delays.add(Limits.delay(DataTool.u16(layout, at + 20, layout.order()) * 1_000L / (den == 0 ? 100 : den)));
            }
            layout.position(at + length + 4);
            if (type == IEND.SIGNATURE) break;
        }
        // RECONCILE acTL num_frames WITH THE fcTL RECORDS ACTUALLY WALKED: THE DECLARED COUNT IS ATTACKER-CONTROLLED, AND
        // TRUSTING IT WOULD LET A FILE DECLARE TWO FRAMES WHILE CARRYING FIVE HUNDRED. ONE FRAME IS A STILL IMAGE
        final int frames = Math.max(1, declaredFrames > 0 ? Math.min(declaredFrames, delays.size()) : delays.size());
        long durationMs = 0L;
        if (frames > 1) for (int i = 0; i < frames; i++) durationMs += delays.get(i);

        // PARSE CHUNKS UNTIL THE FIRST IDAT (LEFT AT THE CURSOR) OR fcTL (KEPT PENDING)
        this.data.position(MAGIC.length);
        while (true) {
            if (this.dataAhead() == IDAT.SIGNATURE) {
                this.atData = true;
                break;
            }
            final PngChunk c = this.nextChunk();
            if (c == null || c.type() == IEND.SIGNATURE) break;
            if (c.type() == FCTL.SIGNATURE) {
                this.pending = c;
                break;
            }
            if (c.type() == IHDR.SIGNATURE) {
                this.ihdr = IHDR.convert(c);
                validate(this.ihdr);
            } else if (c.type() == PLTE.SIGNATURE) {
                this.plte = PLTE.convert(c);
            } else {
                refuseCritical(c);
                this.keep(c);
            }
        }
        if (this.ihdr == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_MISSING) + "Failed to read the PNG stream due to missing IHDR chunk");

        // AN IDAT AHEAD OF THE FIRST fcTL IS THE DEFAULT IMAGE OF AN ANIMATION, NOT ONE OF ITS FRAMES: STEP OVER IT (CRC ONLY,
        // NEVER COPIED OR INFLATED), KEEPING THE METADATA IN BETWEEN
        if (!delays.isEmpty() && this.atData) {
            this.atData = false;
            while (this.pending == null) {
                if (this.dataAhead() == IDAT.SIGNATURE) {
                    final int start = this.data.position();
                    final int length = this.data.getInt(start);
                    if (WaterMediaConfig.codecs.png.failOnCorruptedData) checkCrc(this.crc, this.crcView, start, length, IDAT.SIGNATURE);
                    this.data.position(start + 12 + length);
                    continue;
                }
                final PngChunk c = this.nextChunk();
                if (c == null || c.type() == IEND.SIGNATURE) break;
                if (c.type() == FCTL.SIGNATURE) {
                    this.pending = c;
                    break;
                }
                refuseCritical(c);
                this.keep(c);
            }
        }
        if (this.pending == null && !this.atData) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IDAT_MISSING) + "Failed to read the PNG stream due to missing IDAT");
        this.firstPos = this.data.position();
        this.firstChunk = this.pending;
        this.firstAtData = this.atData;

        // WHAT EVERY FRAME DECODES WITH, FIXED HERE: PLTE.color IS UNCHECKED, SO AN INDEXED bKGD IS CHECKED FIRST
        if (this.bkgd != null && this.bkgd.isIndexed()) {
            if (this.plte == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_BKGD_NO_PLTE) + "Failed to read bKGD due to indexed color without PLTE");
            if (this.bkgd.paletteIndex() >= this.plte.size())
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_BKGD_INDEX_RANGE) + "Failed to read bKGD due to palette index out of range: " + this.bkgd.paletteIndex() + " (palette size " + this.plte.size() + ")");
        }
        final ColorType color = ColorType.of(this.ihdr.colorType());
        int[] palette = null;
        if (color == ColorType.INDEXED && this.plte != null) {
            final int[] colors = this.plte.colors();
            palette = new int[256];
            for (int i = 0; i < 256; i++) palette[i] = ((this.trns != null ? this.trns.alpha(i) : 255) << 24) | (i < colors.length ? colors[i] & 0x00FFFFFF : 0);
        }
        // THE PRESENTATION BACKGROUND IS ALWAYS OPAQUE, AND WITHOUT ONE THE CANVAS STARTS TRANSPARENT
        final int background = this.bkgd == null ? 0
                : 0xFF000000 | (this.bkgd.isIndexed() ? this.plte.color(this.bkgd.paletteIndex()) : this.bkgd.toRGB8(this.ihdr.depth()));
        this.header = new Header(this.ihdr, color, this.ihdr.bytesPerPixel(), this.trns, palette, gammaTable(this.gamma, this.srgb, this.cicp), this.bkgd != null, background);
        this.started = true;

        // THE METADATA BEHIND THE FIRST FRAME BELONGS TO info() TOO. WHAT BREAKS THE STREAM THERE IS REPORTED BY THE FRAME THAT
        // REACHES IT, SO THE FRAMES BEFORE IT STILL READ
        try {
            while (true) {
                if (this.dataAhead() != 0) {
                    this.data.position(this.data.position() + 12 + this.data.getInt(this.data.position()));
                    continue;
                }
                final PngChunk c = this.nextChunk();
                if (c == null || c.type() == IEND.SIGNATURE) break;
                if (c.type() == FCTL.SIGNATURE) continue;
                refuseCritical(c);
                this.keep(c);
            }
        } catch (final IOException e) {
            LOGGER.debug(IT, "The metadata walk stopped at a broken chunk", e);
        }
        this.data.position(this.firstPos);

        // AN OPAQUE COLOR TYPE STILL SHOWS TRANSPARENCY WHERE NO FRAME COVERS THE CANVAS
        final int width = this.ihdr.width(), height = this.ihdr.height();
        final boolean alpha = this.bkgd == null && (color == ColorType.GREYSCALE_ALPHA || color == ColorType.TRUECOLOR_ALPHA || this.trns != null
                || !delays.isEmpty() && (holes || firstWidth != width || firstHeight != height));
        this.track = new MediaInfo.Track(0, Codec.PNG, MediaType.IMAGE, width, height, PixelFormat.BGRA, 8, Colorimetry.SRGB, alpha, false,
                durationMs > 0L ? frames * 1_000f / durationMs : 0f, frames, frames > 1 ? plays : 1, 0, 0, 0L, null, null);
        this.info = new MediaInfo(Muldex.PNG, durationMs, List.of(this.track), this.metadata);
    }

    // PUBLIC API
    @Override public MediaInfo info() { return this.info; }

    // PROTECTED HOOKS
    // OPENS THE NEXT FRAME WITH THE PENDING fcTL OR THE IDAT OF A STILL IMAGE, CHECKS IT AND WALKS ITS CHUNKS UP TO THE NEXT
    // fcTL, IEND OR EOF. A REFUSED FRAME TRAVELS WITH ITS ERROR, SO THE DECODER THROWS IT ONLY AFTER THE FRAMES BEFORE IT
    @Override
    protected Packet read() {
        if (this.pending == null && !this.atData) return null;
        final PngChunk opening = this.pending;
        final int start = this.data.position();
        final int from = opening == null ? start : start - 12 - opening.length();
        final boolean key = this.animFrames == 0;
        final long at = this.timeMs;
        this.pending = null;
        this.atData = false;
        try {
            // CHECK THE FRAME BEFORE ANY OF ITS DATA IS READ: UNCHECKED fcTL FIELDS OTHERWISE DRIVE OUT-OF-BOUNDS WRITES
            final FCTL fctl = opening != null ? FCTL.convert(opening) : null;
            final int frames = this.track.frameCount();
            if (fctl != null) {
                fctl.validate(this.ihdr.width(), this.ihdr.height());
                // A STREAM CARRYING MORE FRAMES THAN IT DECLARES IS AN ANIMATION BOMB
                if (++this.animFrames > frames)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_FRAME_COUNT) + "Failed to decode the APNG frame, it declares " + frames + " frames but the stream carries more");
                if (this.animFrames > Limits.MAX_FRAMES)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_FRAME_LIMIT) + "Failed to decode the APNG frame due to frame count over the limit: " + this.animFrames + " (max " + Limits.MAX_FRAMES + ")");
            }

            // WALK THE FRAME'S CHUNKS, SUMMING ITS IDAT/fdAT PAYLOADS. THE FRAME ENDS WHERE ITS BOUNDARY CHUNK STARTS
            int end;
            long compressed = 0L;
            while (true) {
                end = this.data.position();
                final int type = this.dataAhead();
                if (type != 0) {
                    final int length = this.data.getInt(end);
                    // AN fdAT CARRIES ITS SEQUENCE NUMBER AHEAD OF THE DEFLATE DATA
                    final int skip = type == FDAT.SIGNATURE ? 4 : 0;
                    if (length < skip) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_FDAT_TRUNCATED) + "Failed to read fdAT due to truncated data");
                    compressed += length - skip;
                    this.data.position(end + 12 + length);
                    continue;
                }
                final PngChunk c = this.nextChunk();
                if (c == null || c.type() == IEND.SIGNATURE) break;
                if (c.type() == FCTL.SIGNATURE) {
                    this.pending = c;
                    break;
                }
                refuseCritical(c); // THE CONSTRUCTOR ALREADY KEPT ITS METADATA
            }
            // A FRAME WITHOUT DATA IS MALFORMED: FAIL FAST INSTEAD OF SKIPPING IT
            if (compressed == 0L) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_FRAME_NO_DATA) + "Failed to decode the PNG frame due to missing compressed data");

            // THE FILTERED ROWS OF EVERY PASS MUST FIT WHAT THE DATA CAN INFLATE TO: A FEW BYTES DECLARING A HUGE FRAME ARE
            // REFUSED BEFORE THE DECODER RESERVES ITS CANVAS OR ANY SCRATCH
            final int width = fctl != null ? fctl.width() : this.ihdr.width();
            final int height = fctl != null ? fctl.height() : this.ihdr.height();
            long filtered = 0L;
            if (this.ihdr.interlace() == 0) {
                filtered = (long) (this.header.rowBytes(width) + 1) * height;
            } else {
                for (int pass = 0; pass < 7; pass++) {
                    final int pw = passSize(width, ADAM7_X_START[pass], ADAM7_X_STEP[pass]);
                    final int ph = passSize(height, ADAM7_Y_START[pass], ADAM7_Y_STEP[pass]);
                    if (pw > 0 && ph > 0) filtered += (long) (this.header.rowBytes(pw) + 1) * ph;
                }
            }
            if (filtered > MAX_INFLATE_RATIO * compressed)
                throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_FRAME_CORRUPTED) + "Failed to decode the PNG frame due to corrupted data: " + compressed
                        + " compressed bytes cannot inflate to " + filtered + " bytes");

            // THE INFLATE BATCH GROWS WITH THE LARGEST FRAME SO FAR, SO A SMALL ICON NEVER PAYS FOR THE WHOLE BATCH
            this.batch = (int) Math.max(this.batch, Math.min(STAGE_BYTES, (long) (this.header.rowBytes(width) + 1) * height + 1));
            final long durationMs = fctl != null && frames > 1 ? Limits.delay(fctl.delayMs()) : 0L;
            this.timeMs += durationMs;
            return new FramePacket(this.track, this.source, from, start, end, at, durationMs, key, this.header, fctl, width, height, filtered, this.batch,
                    WaterMediaConfig.codecs.png.failOnCorruptedData, null);
        } catch (final IOException e) {
            // A REFUSED FRAME ENDS THE PASS
            this.pending = null;
            return new FramePacket(this.track, this.source, from, start, this.data.position(), at, 0L, key, this.header, null, 0, 0, 0L, 0, false, e);
        }
    }

    @Override
    protected boolean move(final long timeMs) {
        // EVERY FRAME BUILDS ON THE ONES BEFORE IT, SO ANY TIME STARTS OVER FROM THE FIRST
        this.data.position(this.firstPos);
        this.pending = this.firstChunk;
        this.atData = this.firstAtData;
        this.animFrames = 0;
        this.timeMs = 0L;
        return true;
    }

    // A CALLER THAT KEEPS THE CLOSED DEMUXER FOR ITS info() KEEPS NO FILE ALIVE
    @Override
    protected void free() {
        this.source = null;
        this.data = null;
        this.crcView = null;
    }

    // PRIVATE HELPERS
    // NEXT CHUNK, OR NULL AT EOF. A CRC MISMATCH FAILS WHEN codecs.png.failOnCorruptedData IS SET
    private PngChunk nextChunk() throws IOException {
        final int start = this.data.position();
        final PngChunk c;
        try { c = PngChunk.read(this.data); }
        catch (final EOFException eof) { return null; }
        if (WaterMediaConfig.codecs.png.failOnCorruptedData) checkCrc(this.crc, this.crcView, start, c.length(), c.type());
        return c;
    }

    // TYPE OF THE WHOLE IDAT OR fdAT AT THE CURSOR, ELSE 0: ANY OTHER CHUNK, OR A BROKEN ENVELOPE THAT PngChunk.read REPORTS
    private int dataAhead() {
        final int at = this.data.position();
        if (this.data.limit() - at < 12) return 0;
        final int length = this.data.getInt(at);
        final int type = this.data.getInt(at + 4);
        if ((type != IDAT.SIGNATURE && type != FDAT.SIGNATURE) || length < 0 || this.data.limit() - at - 12 < length) return 0;
        return type;
    }

    // ANCILLARY CHUNKS NEVER FAIL A READ: A MALFORMED OR OVER-BUDGET ONE IS SKIPPED AND THE FIRST SKIP IS LOGGED ONCE
    private void keep(final PngChunk c) {
        try { this.store(c); }
        catch (final IOException | RuntimeException failure) {
            if (this.ancillaryWarned) return;
            this.ancillaryWarned = true;
            LOGGER.warn(IT, "Skipping malformed {} chunk, later skipped chunks are not logged", c.typeName(), failure);
        }
    }

    // PUBLISHES EVERY ANCILLARY VALUE AS A JDK TYPE, SO A HOST THAT CANNOT SEE THE CHUNK RECORDS STILL READS IT.
    // EVERY PATH THAT RETAINS OR INFLATES IS CHARGED TO A BUDGET BEFORE THE WORK
    private void store(final PngChunk c) throws IOException {
        final int t = c.type();
        if (t == TRNS.SIGNATURE) {
            // tRNS AND bKGD PRECEDE THE FIRST IDAT: THE HEADER IS BUILT FROM THEM ONCE
            if (!this.started) this.trns = TRNS.convert(c, this.ihdr.colorType());
        } else if (t == BKGD.SIGNATURE) {
            if (!this.started && WaterMediaConfig.codecs.png.useBKGDChunk) this.bkgd = BKGD.convert(c, this.ihdr.colorType());
        } else if (t == ACTL.SIGNATURE) {
            ACTL.convert(c); // VALIDATION ONLY: THE CONSTRUCTOR ALREADY READ THE ANIMATION CONTROL
        } else if (t == GAMA.SIGNATURE) {
            this.gamma = GAMA.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_GAMMA, this.gamma.gamma() / 100_000.0);
        } else if (t == CHRM.SIGNATURE) {
            final CHRM chrm = CHRM.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_CHROMATICITIES, new double[] {
                    chrm.whiteX() / 100_000.0, chrm.whiteY() / 100_000.0, chrm.redX() / 100_000.0, chrm.redY() / 100_000.0,
                    chrm.greenX() / 100_000.0, chrm.greenY() / 100_000.0, chrm.blueX() / 100_000.0, chrm.blueY() / 100_000.0 });
        } else if (t == SRGB.SIGNATURE) {
            this.srgb = SRGB.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_SRGB, this.srgb.renderingIntent());
        } else if (t == ICCP.SIGNATURE) {
            // THE SPEC ALLOWS ONE PROFILE: ONLY THE FIRST ONE INFLATES, EVEN WHEN IT FAILS
            if (this.iccRead) {
                this.skip(c);
            } else {
                this.iccRead = true;
                this.metadata.put(MediaMetadata.METAKEY_ICC_PROFILE, ICCP.convert(c).profile());
            }
        } else if (t == SBIT.SIGNATURE) {
            final SBIT sbit = SBIT.convert(c, this.ihdr.colorType());
            this.metadata.put(MediaMetadata.PNG_METAKEY_SIGNIFICANT_BITS, switch (this.ihdr.colorType()) {
                case 0 -> new int[] { sbit.gray() };
                case 4 -> new int[] { sbit.gray(), sbit.alpha() };
                case 6 -> new int[] { sbit.red(), sbit.green(), sbit.blue(), sbit.alpha() };
                default -> new int[] { sbit.red(), sbit.green(), sbit.blue() };
            });
        } else if (t == CICP.SIGNATURE) {
            this.cicp = CICP.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_CICP, new int[] {
                    this.cicp.colorPrimaries(), this.cicp.transferFunction(), this.cicp.matrixCoefficients(), this.cicp.videoFullRangeFlag() });
        } else if (t == MDCV.SIGNATURE) {
            // CHROMATICITIES COME IN UNITS OF 0.00002, LUMINANCE IN UNITS OF 0.0001 cd/m²
            final MDCV mdcv = MDCV.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_MASTERING_DISPLAY_COLOR_VOLUME, new double[] {
                    mdcv.redX() / 50_000.0, mdcv.redY() / 50_000.0, mdcv.greenX() / 50_000.0, mdcv.greenY() / 50_000.0,
                    mdcv.blueX() / 50_000.0, mdcv.blueY() / 50_000.0, mdcv.whiteX() / 50_000.0, mdcv.whiteY() / 50_000.0,
                    mdcv.maxLuminance() / 10_000.0, mdcv.minLuminance() / 10_000.0 });
        } else if (t == CLLI.SIGNATURE) {
            final CLLI clli = CLLI.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_CONTENT_LIGHT_LEVEL, new double[] {
                    clli.maxContentLightLevel() / 10_000.0, clli.maxFrameAverageLightLevel() / 10_000.0 });
        } else if (t == TEXT.SIGNATURE) {
            final TEXT text = TEXT.convert(c);
            if (this.textEntries >= MAX_TEXT_ENTRIES || this.textBytes + text.text().length() > MAX_TEXT_BYTES) {
                this.skip(c);
            } else {
                this.textEntries++;
                this.textBytes += text.text().length();
                this.storeText(this.texts, MediaMetadata.PNG_METAKEY_TEXT, text.keyword(), text.text());
            }
        } else if (t == ZTXT.SIGNATURE) {
            // COMPRESSED TEXT INFLATES ONLY WITHIN THE REMAINING TEXT BUDGET, AND NOTHING INFLATES ONCE IT IS SPENT
            final int budget = (int) Math.max(0L, Math.min(ZTXT.MAX_DECOMPRESSED_BYTES, MAX_TEXT_BYTES - this.textBytes));
            if (this.textEntries >= MAX_TEXT_ENTRIES || budget == 0) {
                this.skip(c);
            } else {
                final ZTXT text = ZTXT.convert(c);
                final String value;
                try { value = text.text(budget); }
                catch (final CodecException failure) {
                    // A FAILED INFLATE STILL SPENDS WHAT IT WAS ALLOWED, SO A RUN OF BOMBS INFLATES THE BUDGET ONLY ONCE
                    this.textBytes += budget;
                    throw failure;
                }
                // WHAT INFLATED IS SPENT EVEN WHEN NOTHING IS KEPT, SO BLANK TEXT CANNOT INFLATE THE BUDGET OVER AND OVER
                this.textEntries++;
                this.textBytes += value.length();
                this.storeText(this.compressedTexts, MediaMetadata.PNG_METAKEY_COMPRESSED_TEXT, text.keyword(), value);
            }
        } else if (t == ITXT.SIGNATURE) {
            final long remaining = MAX_TEXT_BYTES - this.textBytes;
            if (this.textEntries >= MAX_TEXT_ENTRIES || remaining <= 0) {
                this.skip(c);
            } else {
                final ITXT text = ITXT.convert(c);
                final int budget = (int) Math.min(ITXT.MAX_DECOMPRESSED_BYTES, remaining);
                final String value;
                try { value = text.text(budget); }
                catch (final CodecException failure) {
                    this.textBytes += budget;
                    throw failure;
                }
                // SPENT AS SOON AS IT IS READ, LIKE zTXt. AN UNCOMPRESSED VALUE IS NOT BOUNDED BY THE INFLATE BUDGET, SO A
                // LONGER ONE IS DROPPED
                this.textEntries++;
                this.textBytes += value.length();
                if (value.length() > remaining) this.skip(c);
                else if (XMP_KEYWORD.equals(text.keyword())) this.storeXmp(value.getBytes(StandardCharsets.UTF_8));
                else this.storeText(this.internationalTexts, MediaMetadata.PNG_METAKEY_INTERNATIONAL_TEXT, text.keyword(), value);
            }
        } else if (t == PHYS.SIGNATURE) {
            final PHYS phys = PHYS.convert(c);
            this.metadata.put(MediaMetadata.PNG_METAKEY_PHYSICAL_PIXEL_DIMENSIONS, new long[] { phys.pixelsPerUnitX(), phys.pixelsPerUnitY(), phys.unit() });
        } else if (t == HIST.SIGNATURE) {
            if (this.plte == null) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_HIST_NO_PLTE) + "Failed to read hIST due to missing PLTE before it");
            this.metadata.put(MediaMetadata.PNG_METAKEY_HISTOGRAM, HIST.convert(c, this.plte.size()).frequencies());
        } else if (t == SPLT.SIGNATURE) {
            // CHARGED AT THE SIZE IT EXPANDS TO: FIVE INTS FOR EVERY 6-BYTE ENTRY
            if (this.charge(c, c.data().length * 10L / 3)) {
                final SPLT splt = SPLT.convert(c);
                final int[] flat = new int[splt.entries().length * 5];
                for (int i = 0; i < splt.entries().length; i++) {
                    final SPLT.SPLTEntry entry = splt.entries()[i];
                    flat[i * 5] = entry.red();
                    flat[i * 5 + 1] = entry.green();
                    flat[i * 5 + 2] = entry.blue();
                    flat[i * 5 + 3] = entry.alpha();
                    flat[i * 5 + 4] = entry.frequency();
                }
                this.suggestedPalettes.put(splt.paletteName(), flat);
                this.metadata.put(MediaMetadata.PNG_METAKEY_SUGGESTED_PALETTES, Collections.unmodifiableMap(this.suggestedPalettes));
            }
        } else if (t == EXIF.SIGNATURE) {
            if (this.charge(c, c.data().length)) this.metadata.put(MediaMetadata.METAKEY_EXIF, EXIF.convert(c).data());
        } else if (t == TIME.SIGNATURE) {
            // A LEAP SECOND (60) IS LEGAL IN PNG: THE CLAMPED CONVERSION KEEPS IT AS :59
            this.metadata.put(MediaMetadata.PNG_METAKEY_LAST_MODIFIED_TIME, TIME.convert(c).toLocalDateTime());
        } else if (this.charge(c, c.data().length)) {
            // UNKNOWN ANCILLARY CHUNKS ARE RETAINED FOR THE CONSUMER UP TO A BUDGET
            this.ancillaryChunks.computeIfAbsent(c.typeName(), ignored -> new ArrayList<>()).add(c.data().clone());
            this.metadata.put(MediaMetadata.PNG_METAKEY_ANCILLARY_CHUNK, Collections.unmodifiableMap(this.ancillaryChunks));
        }
    }

    // KEEPS ONE TEXT ENTRY THE CALLER ALREADY CHARGED, DROPPING A BLANK KEYWORD OR VALUE
    private void storeText(final Map<String, List<String>> target, final String key, final String keyword, final String value) {
        if (keyword == null || keyword.isBlank() || value == null || value.isBlank()) return;
        target.computeIfAbsent(keyword, ignored -> new ArrayList<>()).add(value);
        this.metadata.put(key, Collections.unmodifiableMap(target));
        switch (keyword) {
            case TEXT.KEYWORD_TITLE -> this.metadata.title(value);
            case TEXT.KEYWORD_AUTHOR -> this.metadata.author(value);
            case TEXT.KEYWORD_DESCRIPTION -> this.metadata.description(value);
            case TEXT.KEYWORD_COPYRIGHT -> this.metadata.copyright(value);
            case TEXT.KEYWORD_COMMENT -> this.metadata.comment(value);
            case TEXT.KEYWORD_CREATION_TIME -> this.metadata.creationTime(value);
            case TEXT.KEYWORD_SOFTWARE -> this.metadata.software(value);
            case TEXT.KEYWORD_SOURCE -> this.metadata.source(value);
        }
    }

    // PUBLISHES THE XMP PACKET RAW AND MINED FOR THE NORMALIZED FIELDS
    private void storeXmp(final byte[] packet) {
        this.metadata.put(MediaMetadata.METAKEY_XMP, packet);
        Xmp.read(this.metadata, packet);
    }

    // CHARGES A RETAINED ANCILLARY CHUNK BEFORE IT IS PARSED, OR SKIPS IT AND RETURNS FALSE ONCE THE BUDGET IS SPENT
    private boolean charge(final PngChunk c, final long bytes) {
        if (this.ancillaryRetained >= MAX_ANCILLARY_CHUNKS || this.ancillaryBytes + bytes > MAX_ANCILLARY_BYTES) {
            this.skip(c);
            return false;
        }
        this.ancillaryRetained++;
        this.ancillaryBytes += bytes;
        return true;
    }

    // SHARES THE ONE-TIME WARNING OF keep()
    private void skip(final PngChunk c) {
        if (this.ancillaryWarned) return;
        this.ancillaryWarned = true;
        LOGGER.warn(IT, "Skipping the {} chunk over the metadata budget, later skipped chunks are not logged", c.typeName());
    }

    // UTILITY
    // AN UNKNOWN CRITICAL CHUNK IS A FEATURE THIS CODE LACKS, NOT A BROKEN FILE
    private static void refuseCritical(final PngChunk c) throws CodecException {
        final int t = c.type();
        if (t == IHDR.SIGNATURE || t == PLTE.SIGNATURE || t == IDAT.SIGNATURE || t == IEND.SIGNATURE)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_CHUNK_MISPLACED) + "Failed to read the chunk due to misplaced critical chunk: " + c.typeName());
        if (c.isCritical()) throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_CHUNK_UNKNOWN) + "Failed to read the chunk due to unknown critical chunk: " + c.typeName());
    }

    private static void validate(final IHDR ihdr) throws CodecException {
        final int width = ihdr.width(), height = ihdr.height(), depth = ihdr.depth();
        if (width <= 0 || height <= 0)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_DIMENSIONS) + "Failed to validate IHDR due to invalid image dimensions: " + width + "x" + height);
        if (width > MAX_DIM || height > MAX_DIM)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_DIM_BIG) + "Failed to validate IHDR due to dimensions too big: " + width + "x" + height + " (max " + MAX_DIM + ")");
        // THE PER-AXIS CAP IS ONLY A CHEAP PRE-FILTER: THE PRODUCT IS WHAT THE CANVAS COSTS
        if ((long) width * height > MAX_PIXELS)
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_CANVAS_BIG) + "Failed to validate IHDR due to canvas too big: " + width + "x" + height + " (max " + MAX_PIXELS + " pixels)");
        // ColorType.of THROWS IllegalArgumentException ON AN UNKNOWN TYPE, BUT A BAD HEADER IS A CodecException
        if (ihdr.colorType() < 0 || ihdr.colorType() > 6) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_COLOR_TYPE) + "Failed to validate IHDR due to unknown color type: " + ihdr.colorType());
        final ColorType color = ColorType.of(ihdr.colorType());
        switch (color) {
            case GREYSCALE -> {
                if (depth != 1 && depth != 2 && depth != 4 && depth != 8 && depth != 16)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_DEPTH_GREY) + "Failed to validate IHDR due to invalid bit depth " + depth + " for greyscale");
            }
            case TRUECOLOR, GREYSCALE_ALPHA, TRUECOLOR_ALPHA -> {
                if (depth != 8 && depth != 16)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_DEPTH_COLOR) + "Failed to validate IHDR due to invalid bit depth " + depth + " for color type " + color);
            }
            case INDEXED -> {
                if (depth != 1 && depth != 2 && depth != 4 && depth != 8)
                    throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_DEPTH_INDEXED) + "Failed to validate IHDR due to invalid bit depth " + depth + " for indexed-color");
            }
            case FORBIDDEN_1, FORBIDDEN_5 -> throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_FORBIDDEN) + "Failed to validate IHDR due to forbidden color type: " + ihdr.colorType());
        }
        if (ihdr.compression() != 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_COMPRESSION) + "Failed to validate IHDR due to unknown compression method: " + ihdr.compression());
        if (ihdr.filter() != 0) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_FILTER) + "Failed to validate IHDR due to unknown filter method: " + ihdr.filter());
        if (ihdr.interlace() != 0 && ihdr.interlace() != 1) throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_IHDR_INTERLACE) + "Failed to validate IHDR due to unknown interlace method: " + ihdr.interlace());
    }

    // THE CHANNEL MAP IS ROUNDED AND CLAMPED ONCE: AN UNCLAMPED ENTRY (Math.round SATURATES Infinity TO 0x7FFFFFFF)
    // WOULD SHIFT STRAIGHT OVER THE ALPHA BYTE AND TURN A FULLY TRANSPARENT PIXEL OPAQUE
    private static int[] gammaTable(final GAMA gamma, final SRGB srgb, final CICP cicp) {
        final float fileGamma;
        if (srgb != null) {
            fileGamma = SRGB_GAMMA;
        } else if (cicp != null) {
            if (cicp.isSRGB()) fileGamma = SRGB_GAMMA;
            else if (cicp.isHDR()) return null;
            else fileGamma = DEFAULT_GAMMA;
        } else if (gamma != null) {
            fileGamma = gamma.decodingExponent();
        } else {
            return null;
        }
        if (Math.abs(fileGamma - DISPLAY_GAMMA) < 0.01f) return null;

        final int[] lut = new int[256];
        final float exponent = fileGamma / DISPLAY_GAMMA;
        for (int i = 0; i < 256; i++) lut[i] = MathUtil.clip255(Math.round((float) Math.pow(i / 255.0, exponent) * 255));
        return lut;
    }

    // PIXELS AN ADAM7 PASS TAKES FROM ONE SIDE OF THE FRAME
    static int passSize(final int size, final int start, final int step) {
        return start >= size ? 0 : (size - start + step - 1) / step;
    }

    // THE CRC COVERS THE TYPE AND THE DATA, WHICH SIT TOGETHER IN THE SOURCE RIGHT AHEAD OF THE STORED VALUE. view IS THE
    // CALLER'S OWN VIEW OF THE SOURCE, LEFT LIMITED PAST THE STORED VALUE
    static void checkCrc(final CRC32 crc, final ByteBuffer view, final int start, final int length, final int type) throws CodecException {
        final int end = start + 8 + length;
        crc.reset();
        crc.update(view.limit(end).position(start + 4));
        if ((int) crc.getValue() != view.limit(end + 4).getInt(end))
            throw new CodecException(DataTool.errCode(WaterMedia.ERR_PNGDEMUXER_CHUNK_CRC) + "Failed to read the chunk due to CRC mismatch, data corrupted: " + PngChunk.typeName(type));
    }

    // NESTED TYPES
    // WHAT EVERY FRAME OF A FILE DECODES WITH, NEVER WRITTEN: palette HOLDS 256 ARGB ENTRIES WITH THE tRNS ALPHA (NULL WITHOUT
    // PLTE), gamma MAPS A CHANNEL (NULL FOR NONE), flatten PRESENTS AGAINST background, WHICH THE CANVAS STARTS WITH
    record Header(IHDR ihdr, ColorType color, int bytesPerPixel, TRNS trns, int[] palette, int[] gamma, boolean flatten, int background) {
        // BYTES OF ONE ROW WITHOUT ITS FILTER BYTE
        int rowBytes(final int width) {
            final int samples = switch (this.color) {
                case GREYSCALE, INDEXED, FORBIDDEN_1, FORBIDDEN_5 -> 1;
                case TRUECOLOR -> 3;
                case GREYSCALE_ALPHA -> 2;
                case TRUECOLOR_ALPHA -> 4;
            };
            return (width * samples * this.ihdr.depth() + 7) / 8;
        }
    }

    // ONE FRAME: ITS fcTL (NULL FOR A STILL IMAGE) AND SIZE, THE SPAN OF ITS DATA CHUNKS IN THE SOURCE, THE BYTES ITS ROWS
    // TAKE, ITS INFLATE BATCH AND CRC POLICY, OR THE ERROR THAT REFUSED IT, WHICH THE DECODER THROWS IN ITS PLACE
    static final class FramePacket extends Packet {
        final ByteBuffer source;
        final int start, end;
        final Header header;
        final FCTL fctl;
        final int width, height;
        final long filtered;
        final int batch;
        final boolean crc;
        final IOException failure;

        private FramePacket(final MediaInfo.Track track, final ByteBuffer source, final int from, final int start, final int end, final long timeMs,
                            final long durationMs, final boolean key, final Header header, final FCTL fctl, final int width, final int height,
                            final long filtered, final int batch, final boolean crc, final IOException failure) {
            super(track, source.slice(from, end - from), timeMs, durationMs, key);
            this.source = source;
            this.start = start;
            this.end = end;
            this.header = header;
            this.fctl = fctl;
            this.width = width;
            this.height = height;
            this.filtered = filtered;
            this.batch = batch;
            this.crc = crc;
            this.failure = failure;
        }
    }
}
