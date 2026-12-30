package org.watermedia.api.codecs.png;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Encoder;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.codecs.common.Limits;
import org.watermedia.api.codecs.common.png.ColorType;
import org.watermedia.api.codecs.common.png.IHDR;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.zip.Deflater;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * Compresses pictures losslessly for {@link PngMuxer}, with adaptive filtering and only the changed region of every one
 * after the first. RGBA, BGRA, RGB and GRAY go in as they are; the first picture settles the layout of the file, with
 * transparency when the encoding asks for it. The effort sets how hard it looks for a smaller file.
 */
public final class PngEncoder extends Encoder {
    private static final Marker IT = MarkerManager.getMarker(PngEncoder.class.getSimpleName());

    private static final int STAGING_BYTES = 65_536;
    // TIMING
    private static final long MAX_DELAY = 65_535L;            // fcTL DELAY FIELDS ARE UNSIGNED 16-BIT
    private static final long MIN_DELAY_UNIT_US = 1_000L;     // MILLISECONDS, WHILE THE DELAY FITS
    private static final long MAX_DELAY_UNIT_US = 1_000_000L; // WHOLE SECONDS, THE COARSEST UNIT

    private final Deflater deflater;
    private final ArrayDeque<Packet> ready = new ArrayDeque<>(2);
    private byte[] staging = new byte[STAGING_BYTES]; // DEFLATE OUTPUT OF THE PICTURE, GROWN TO THE LARGEST ONE
    private int staged;

    // RESERVED BY THE FIRST PICTURE, WHICH SETTLES THE LAYOUT
    private PixelFormat format;
    private IHDR header;
    private byte[] previous;   // LAST PICTURE AS GIVEN, THE BASE OF THE CHANGED-REGION SEARCH
    private byte[] line;       // UNFILTERED ROWS, LED BY A ZERO BYTE SO THEY DEFLATE AS FILTER NONE IN PLACE
    private byte[] above;
    private byte[][] filtered; // THE ROW UNDER SUB, UP, AVERAGE AND PAETH, EACH LED BY ITS FILTER TYPE BYTE

    // CONVERSION OF WHAT COMES IN ANOTHER SIZE OR LAYOUT
    private Resampler resampler;
    private ByteBuffer converted;
    private boolean reducedWarned;

    private Held held;         // COMPRESSED, WAITING FOR THE NEXT TIME TO KNOW HOW LONG IT LASTS
    private int pictures;      // PACKETS GIVEN SO FAR
    private long carryUs;      // DURATION THE DELAYS WRITTEN SO FAR LOST OR GAINED BY ROUNDING
    private boolean ended;

    /** Creates an encoder of pictures in the size of the track, up to 16384 pixels per side and 64 megapixels. */
    public PngEncoder(final MediaInfo.Track track, final Encoding encoding) {
        super(track, encoding);
        if (!Limits.fits(track.width(), track.height())) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_PNG_ENCODER_DIMENSIONS) + "Failed to create the video track due to invalid dimensions: " + track.width() + "x" + track.height()
                + " (max " + Limits.MAX_DIM + " per axis, " + Limits.MAX_PIXELS + " pixels)");
        this.track = new MediaInfo.Track(track.index(), track.codec(), track.kind(), track.width(), track.height(), null, 8, Colorimetry.SRGB,
                true, false, track.fps(), 0, this.encoding.repeat(), 0, 0, 0L, track.language(), null);
        this.deflater = new Deflater(switch (this.encoding.effort()) {
            case ULTRAFAST -> Deflater.BEST_SPEED;
            case SUPERFAST -> 3;
            case VERYFAST -> Deflater.DEFAULT_COMPRESSION; // LEVEL 6
            case FASTER, FAST -> 7;
            case MEDIUM, SLOW -> 8;
            case SLOWER, VERYSLOW, PLACEBO -> Deflater.BEST_COMPRESSION;
        });
    }

    // PUBLIC API
    @Override
    public void frame(final IFrame frame) throws IOException {
        if (frame == null) {
            if (!this.ended && this.held != null)
                this.release(this.held.durationMs() > 0L ? Math.min(this.held.durationMs(), Long.MAX_VALUE / 2_000L) * 1_000L : (long) (1_000_000.0 / rate(this.track.fps())));
            this.ended = true;
            return;
        }
        if (this.ended) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_PNG_ENCODER_ENDED) + "Failed to encode the picture, the encoder is closed");
        final int width = this.track.width();
        final int height = this.track.height();
        Frame picture = frame.download();

        // THE FIRST PICTURE SETTLES THE LAYOUT, SINCE THE ONLY IHDR COVERS THEM ALL
        final PixelFormat source = picture.format();
        final PixelFormat format = this.format != null ? this.format : switch (source) {
            case RGBA, BGRA -> source;
            // A LATER PICTURE MAY BRING THE TRANSPARENCY ASKED FOR
            case RGB, GRAY -> this.encoding.alpha() ? PixelFormat.RGBA : source;
            default -> PixelFormat.RGBA;
        };
        final int bytes = (int) format.frameBytes(width, height, 8);
        final boolean reduces = format == PixelFormat.GRAY ? source != PixelFormat.GRAY : format == PixelFormat.RGB && switch (source) {
            case RGBA, BGRA, YUVA420P, YUVA422P, YUVA444P -> true;
            default -> false;
        };
        if (reduces && this.encoding.lossless())
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_PNG_ENCODER_LAYOUT) + "Failed to encode the picture, the first one settled the PNG in " + format + " and " + source + " would lose color or transparency");
        final long us = this.timeUs(frame);

        if (this.format == null) {
            final ColorType type = switch (format) {
                case RGB -> ColorType.TRUECOLOR;
                case GRAY -> ColorType.GREYSCALE;
                default -> ColorType.TRUECOLOR_ALPHA;
            };
            final int stride = width * format.texelBytes(0, 8);
            this.format = format;
            this.header = new IHDR(width, height, 8, type.ordinal(), 0, 0, 0);
            this.previous = new byte[bytes];
            this.line = new byte[stride + 1];
            this.above = new byte[stride + 1];
            this.filtered = new byte[4][stride + 1];
            for (int f = 0; f < 4; f++) this.filtered[f][0] = (byte) (f + 1);
        }
        if (reduces && !this.reducedWarned) {
            this.reducedWarned = true;
            LOGGER.warn(IT, "The first picture settled the PNG in {}, the ones in {} lose color or transparency", format, source);
        }
        if (source != format || picture.bits() != 8 || picture.width() != width || picture.height() != height) {
            if (this.resampler == null) {
                this.resampler = Resampler.frames(format, width, height);
                this.converted = ByteBuffer.allocateDirect(bytes);
            }
            picture = this.resampler.frame(picture, this.converted.clear());
        }

        if (this.held != null) this.release(us - this.held.us());
        this.compress(picture.pixels(), us, frame.durationMs());
    }

    @Override
    public Packet packet() { return this.ready.poll(); }

    @Override
    public void close() {
        this.ended = true;
        this.deflater.end();
        if (this.resampler != null) this.resampler.close();
        this.converted = null;
        this.held = null;
        this.ready.clear();
    }

    // PRIVATE HELPERS
    // FILTERS AND DEFLATES THE REGION THAT CHANGED SINCE THE PREVIOUS PICTURE AND HOLDS IT
    private void compress(final ByteBuffer frame, final long us, final long durationMs) {
        final int width = this.track.width();
        final int height = this.track.height();
        final int bpp = this.format.texelBytes(0, 8);
        final int stride = width * bpp;
        final int base = frame.position();

        // BOUNDS OF THE PIXELS THAT CHANGED; THE FIRST PICTURE IS THE DEFAULT IMAGE AND GOES WHOLE, AN UNCHANGED ONE STILL
        // NEEDS ITS fcTL FOR THE DELAY AND REWRITES A SINGLE PIXEL
        int left = 0, top = 0, right = width - 1, bottom = height - 1;
        if (this.held != null) {
            left = width;
            top = -1;
            right = -1;
            for (int y = 0; y < height; y++) {
                final int row = y * stride;
                final int first = frame.slice(base + row, stride).mismatch(ByteBuffer.wrap(this.previous, row, stride));
                if (first < 0) continue;
                int last = stride - 1;
                while (frame.get(base + row + last) == this.previous[row + last]) last--;
                if (top < 0) top = y;
                bottom = y;
                left = Math.min(left, first / bpp);
                right = Math.max(right, last / bpp);
            }
            if (top < 0) left = top = right = bottom = 0;
        }
        final int regionWidth = right - left + 1;
        final int regionHeight = bottom - top + 1;
        frame.get(base + top * stride, this.previous, top * stride, regionHeight * stride);

        // ADAPTIVE FILTERING: EACH ROW TAKES THE FILTER WHOSE BYTES, READ AS SIGNED, HAVE THE SMALLEST ABSOLUTE SUM.
        // THE REGION IS AN IMAGE OF ITS OWN, SO ITS FIRST ROW FILTERS AGAINST ZEROS
        final int bytes = regionWidth * bpp;
        final byte[] sub = this.filtered[0], up = this.filtered[1], average = this.filtered[2], paeth = this.filtered[3];
        byte[] line = this.line;
        byte[] above = this.above;
        Arrays.fill(above, 0, bytes + 1, (byte) 0);
        this.deflater.reset();
        this.staged = 0;
        for (int y = top; y <= bottom; y++) {
            frame.get(base + y * stride + left * bpp, line, 1, bytes);
            if (this.format == PixelFormat.BGRA) for (int i = 1; i < bytes; i += 4) {
                final byte blue = line[i];
                line[i] = line[i + 2];
                line[i + 2] = blue;
            }
            long sumNone = 0, sumSub = 0, sumUp = 0, sumAverage = 0, sumPaeth = 0;
            for (int i = 1; i <= bytes; i++) {
                final int x = line[i] & 0xFF;
                final int a = i > bpp ? line[i - bpp] & 0xFF : 0;
                final int b = above[i] & 0xFF;
                final int c = i > bpp ? above[i - bpp] & 0xFF : 0;
                final int p = a + b - c;
                final int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
                sub[i] = (byte) (x - a);
                up[i] = (byte) (x - b);
                average[i] = (byte) (x - ((a + b) >> 1));
                paeth[i] = (byte) (x - (pa <= pb && pa <= pc ? a : pb <= pc ? b : c));
                sumNone += Math.abs(line[i]);
                sumSub += Math.abs(sub[i]);
                sumUp += Math.abs(up[i]);
                sumAverage += Math.abs(average[i]);
                sumPaeth += Math.abs(paeth[i]);
            }
            // TIES KEEP THE SIMPLER FILTER
            byte[] chosen = line;
            long least = sumNone;
            if (sumSub < least) {
                chosen = sub;
                least = sumSub;
            }
            if (sumUp < least) {
                chosen = up;
                least = sumUp;
            }
            if (sumAverage < least) {
                chosen = average;
                least = sumAverage;
            }
            if (sumPaeth < least) chosen = paeth;
            this.deflater.setInput(chosen, 0, bytes + 1);
            this.deflate(false);

            final byte[] done = above;
            above = line;
            line = done;
        }
        this.deflater.finish();
        this.deflate(true);
        this.held = new Held(Arrays.copyOf(this.staging, this.staged), left, top, regionWidth, regionHeight, us, durationMs);
    }

    // MOVES THE PENDING DEFLATE OUTPUT INTO staging; last ALSO FLUSHES THE STREAM END
    private void deflate(final boolean last) {
        while (last ? !this.deflater.finished() : !this.deflater.needsInput()) {
            if (this.staged == this.staging.length) this.staging = Arrays.copyOf(this.staging, Math.addExact(this.staged, this.staged >> 1));
            this.staged += this.deflater.deflate(this.staging, this.staged, this.staging.length - this.staged);
        }
    }

    // TURNS THE HELD PICTURE INTO A PACKET ONCE ITS DURATION IS KNOWN
    private void release(final long durationUs) {
        // fcTL DELAYS ARE 16-BIT FRACTIONS OF A SECOND: MILLISECONDS WHILE THEY FIT, A COARSER UNIT FOR LONG PAUSES.
        // THE ROUNDING ERROR CARRIES INTO THE NEXT PICTURE, SO THE ANIMATION KEEPS ITS LENGTH
        final long wantUs = durationUs + this.carryUs;
        long unitUs = MIN_DELAY_UNIT_US;
        while (unitUs < MAX_DELAY_UNIT_US && Math.floorDiv(wantUs + unitUs / 2, unitUs) > MAX_DELAY) unitUs *= 10;
        final long delay = Math.min(MAX_DELAY, Math.max(0L, Math.floorDiv(wantUs + unitUs / 2, unitUs)));
        this.carryUs = wantUs - delay * unitUs;

        final Held held = this.held;
        final long timeMs = Math.floorDiv(held.us() + 500L, 1_000L);
        this.ready.add(new Picture(this.track, held, timeMs, Math.floorDiv(held.us() + durationUs + 500L, 1_000L) - timeMs, this.pictures++ == 0,
                this.header, (short) delay, (short) (MAX_DELAY_UNIT_US / unitUs)));
    }

    // NESTED TYPES
    // ONE COMPRESSED REGION AND WHEN IT SHOWS
    record Held(byte[] data, int left, int top, int width, int height, long us, long durationMs) {}

    // WHAT PngMuxer WRITES OF ONE PICTURE: THE ZLIB STREAM OF ITS REGION AND ITS EXACT DELAY AS A FRACTION OF A SECOND
    static final class Picture extends Packet {
        final Held region;
        final IHDR header;
        final short delay, unit;

        private Picture(final MediaInfo.Track track, final Held region, final long timeMs, final long durationMs, final boolean key, final IHDR header, final short delay, final short unit) {
            super(track, ByteBuffer.wrap(region.data()), timeMs, durationMs, key);
            this.region = region;
            this.header = header;
            this.delay = delay;
            this.unit = unit;
        }
    }
}
