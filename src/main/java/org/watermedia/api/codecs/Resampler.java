package org.watermedia.api.codecs;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.ffmpeg.FFResampler;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.tools.DataTool;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * Changes the layout and size of pictures, or the type, rate and channels of sound. It adapts to whatever comes in and is
 * used from one thread at a time.
 */
public final class Resampler implements Closeable {
    private final PixelFormat format; // null FOR SOUND
    private final int width, height;  // 0 KEEPS THE SIZE OF EACH PICTURE
    private final SampleType type;
    private final int sampleRate, channels;
    private ByteBuffer scaled;        // REUSED INTERMEDIATE OF A SCALE FOLLOWED BY A LAYOUT CHANGE
    private FFResampler ffmpeg;       // null UNTIL SOMETHING NEEDS IT
    private boolean closed;

    private Resampler(final PixelFormat format, final int width, final int height, final SampleType type, final int sampleRate, final int channels) {
        this.format = format;
        this.width = width;
        this.height = height;
        this.type = type;
        this.sampleRate = sampleRate;
        this.channels = channels;
    }

    // PUBLIC API
    /** Creates one that delivers pictures in another layout at their own size. */
    public static Resampler frames(final PixelFormat format) {
        if (format == null || format.compressed()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_LAYOUT) + "Failed to create the resampler due to null or compressed layout: " + format);
        return new Resampler(format, 0, 0, null, 0, 0);
    }

    /** Creates one that delivers pictures in a layout and an exact size. */
    public static Resampler frames(final PixelFormat format, final int width, final int height) {
        if (format == null || format.compressed()) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_FORMAT) + "Failed to create the resampler due to null or compressed layout: " + format);
        if (width <= 0 || height <= 0) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_SIZE) + "Failed to create the resampler due to invalid size: " + width + "x" + height);
        return new Resampler(format, width, height, null, 0, 0);
    }

    /** Creates one that delivers sound in a type, a rate and a channel count. */
    public static Resampler samples(final SampleType type, final int sampleRate, final int channels) {
        if (type == null || sampleRate < 4_000 || sampleRate > 384_000 || channels < 1 || channels > 8)
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_SOUND) + "Failed to create the resampler due to invalid sound: " + type + " " + sampleRate + "Hz x" + channels);
        return new Resampler(null, 0, 0, type, sampleRate, channels);
    }

    /** Converts one picture into a new buffer. */
    public Frame frame(final IFrame frame) throws IOException { return this.frame(frame, null); }

    /** Converts one picture into your buffer from its position, or into a new one when null. */
    public Frame frame(final IFrame frame, final ByteBuffer into) throws IOException {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_CLOSED) + "Failed to convert the picture, the resampler is closed");
        if (this.format == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_NO_PICTURE) + "Failed to convert the picture, the resampler takes sound, call samples(Samples)");
        if (frame == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_NULL_FRAME) + "Failed to convert the picture due to null frame");
        final int dw = this.width == 0 ? frame.width() : this.width;
        final int dh = this.height == 0 ? frame.height() : this.height;
        final long bytes = this.bytes(frame.width(), frame.height());
        if (into != null && (into.isReadOnly() || into.remaining() < bytes))
            throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_SHORT) + "Failed to convert the picture due to a read-only buffer or one smaller than it: " + into.remaining() + " of " + bytes + " bytes");
        if (bytes > Integer.MAX_VALUE) throw new CodecException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_HUGE) + "Failed to convert the picture, " + dw + "x" + dh + " " + this.format + " does not fit a buffer");
        final ByteBuffer out = into == null ? ByteBuffer.allocateDirect(Math.toIntExact(bytes)).order(ByteOrder.LITTLE_ENDIAN)
                : into.slice(into.position(), (int) bytes).order(ByteOrder.LITTLE_ENDIAN);

        final boolean house = !(frame instanceof VirtualFrame) && packed(frame.format()) && packed(this.format) && frame.bits() == 8;
        if (!house && CodecsAPI.ffmpegLoaded()) {
            if (this.ffmpeg == null) this.ffmpeg = new FFResampler();
            return this.ffmpeg.frame(frame, this.format, dw, dh, out);
        }
        final Frame source = frame.download();
        if (!packed(source.format()) || !packed(this.format) || source.bits() != 8)
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_NO_FFMPEG) + "Failed to convert " + source.bits() + "-bit " + source.format() + " to " + this.format + ", it needs FFmpeg");
        ByteBuffer pixels = source.pixels();
        if (dw != source.width() || dh != source.height()) {
            final long scaled = source.format().frameBytes(dw, dh, 8);
            if (scaled > Integer.MAX_VALUE) throw new CodecException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_HUGE_SCALE) + "Failed to convert the picture, " + dw + "x" + dh + " " + source.format() + " does not fit a buffer");
            final int size = (int) scaled;
            final boolean last = source.format() == this.format;
            if (!last && (this.scaled == null || this.scaled.capacity() < size)) this.scaled = ByteBuffer.allocateDirect(size);
            final ByteBuffer target = last ? out : this.scaled.clear();
            DataTool.scaleArea(pixels, source.width(), source.height(), target, dw, dh, source.format());
            pixels = target.flip();
        }
        if (pixels != out) convert(pixels, source.format(), out, this.format, dw * dh);
        out.position(0).limit((int) bytes);
        return new Frame(out, dw, dh, this.format, 8, this.format == PixelFormat.GRAY ? Colorimetry.guess(this.format, dw, dh) : Colorimetry.SRGB, source.timeMs(), source.durationMs());
    }

    /** Converts one block of sound, or gives what is left at the end when null. The result may be empty. */
    public Samples samples(final Samples samples) throws IOException {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_SOUND_CLOSED) + "Failed to convert the samples, the resampler is closed");
        if (this.type == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_NO_SOUND) + "Failed to convert the samples, the resampler takes pictures, call frame(IFrame)");
        final boolean same = samples == null || samples.type() == this.type && samples.sampleRate() == this.sampleRate && samples.channels() == this.channels;
        if ((this.ffmpeg != null || !same) && CodecsAPI.ffmpegLoaded()) {
            if (this.ffmpeg == null) this.ffmpeg = new FFResampler();
            return this.ffmpeg.samples(samples, this.type, this.sampleRate, this.channels);
        }
        if (samples == null) return new Samples(ByteBuffer.allocateDirect(0), this.type, this.sampleRate, this.channels, Frame.NO_TIME);
        if (same) return samples;
        throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_RESAMPLER_SOUND_NO_FFMPEG) + "Failed to convert the samples, it needs FFmpeg");
    }

    /** Drops the sound it still holds, after a seek. */
    public void flush() { if (this.ffmpeg != null) this.ffmpeg.flush(); }

    @Override
    public void close() {
        this.closed = true;
        this.scaled = null;
        if (this.ffmpeg != null) this.ffmpeg.close();
        this.ffmpeg = null;
    }

    // INTERNAL API
    // WHETHER IT TAKES PICTURES INSTEAD OF SOUND
    boolean pictures() { return this.format != null; }

    // THE BYTES A PICTURE TAKES ONCE CONVERTED
    long bytes(final int sourceWidth, final int sourceHeight) {
        return this.format.frameBytes(this.width == 0 ? sourceWidth : this.width, this.height == 0 ? sourceHeight : this.height, 8);
    }

    // UTILITY
    private static boolean packed(final PixelFormat format) {
        return format == PixelFormat.BGRA || format == PixelFormat.RGBA || format == PixelFormat.RGB || format == PixelFormat.GRAY;
    }

    // GRAY EXPANDS AND COLOR REDUCES TO BT.601 LUMA. WHOLE PIXELS GO THROUGH LITTLE-ENDIAN INT VIEWS, WHERE SWAPPING BYTES 0 AND 2
    // SWAPS RED AND BLUE
    private static void convert(final ByteBuffer from, final PixelFormat source, final ByteBuffer to, final PixelFormat target, final int pixels) {
        final int start = from.position();
        if (source == target) {
            to.put(0, from, start, from.remaining() < to.capacity() ? from.remaining() : to.capacity());
        } else if (source == PixelFormat.RGB || target == PixelFormat.RGB) {
            // THREE-BYTE PIXELS HAVE NO INT VIEW. BACKWARDS, SO GROWING IN PLACE WORKS TOO
            final int in = source == PixelFormat.RGB ? 3 : source == PixelFormat.GRAY ? 1 : 4;
            final int step = target == PixelFormat.RGB ? 3 : target == PixelFormat.GRAY ? 1 : 4;
            final boolean grow = step > in;
            for (int n = 0; n < pixels; n++) {
                final int i = grow ? pixels - 1 - n : n;
                final int s = start + i * in;
                final byte g = from.get(in == 1 ? s : s + 1);
                final byte r = in == 1 ? g : from.get(source == PixelFormat.BGRA ? s + 2 : s);
                final byte b = in == 1 ? g : from.get(source == PixelFormat.BGRA ? s : s + 2);
                final int d = i * step;
                if (step == 1) {
                    to.put(d, (byte) ((77 * (r & 0xFF) + 150 * (g & 0xFF) + 29 * (b & 0xFF) + 128) >> 8));
                    continue;
                }
                to.put(d, target == PixelFormat.BGRA ? b : r).put(d + 1, g).put(d + 2, target == PixelFormat.BGRA ? r : b);
                if (step == 4) to.put(d + 3, (byte) 0xFF);
            }
        } else if (source == PixelFormat.GRAY) {
            final IntBuffer dst = to.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            // BACKWARDS, SO IT ALSO WORKS OVER ITS OWN SOURCE
            for (int i = pixels - 1; i >= 0; i--) dst.put(i, 0xFF000000 | (from.get(start + i) & 0xFF) * 0x010101);
        } else if (target == PixelFormat.GRAY) {
            final IntBuffer src = from.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            final int red = source == PixelFormat.BGRA ? 16 : 0;
            final int blue = 16 - red;
            for (int i = 0; i < pixels; i++) {
                final int p = src.get(i);
                to.put(i, (byte) ((77 * ((p >>> red) & 0xFF) + 150 * ((p >>> 8) & 0xFF) + 29 * ((p >>> blue) & 0xFF) + 128) >> 8));
            }
        } else {
            final IntBuffer src = from.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            final IntBuffer dst = to.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int i = 0; i < pixels; i++) {
                final int p = src.get(i);
                dst.put(i, (p & 0xFF00FF00) | ((p >>> 16) & 0xFF) | ((p & 0xFF) << 16));
            }
        }
    }
}
