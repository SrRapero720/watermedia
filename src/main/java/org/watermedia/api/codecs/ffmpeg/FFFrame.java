package org.watermedia.api.codecs.ffmpeg;

import org.bytedeco.javacpp.BytePointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** A picture in FFmpeg's own memory, read plane by plane without a copy. It outlives its decoder. */
public final class FFFrame implements VirtualFrame {
    private final AVFrame frame;
    private final int width, height;
    private final PixelFormat format;
    private final int bits;
    private final Colorimetry color;
    private final long timeMs, durationMs;
    final long timeUs; // THE EXACT TIME BEHIND timeMs, WHICH A TRANSMUX KEEPS
    private boolean closed;

    // OWNS frame FROM HERE ON
    FFFrame(final AVFrame frame, final PixelFormat format, final int bits, final Colorimetry color, final long timeMs, final long durationMs, final long timeUs) {
        this.frame = frame;
        this.width = frame.width();
        this.height = frame.height();
        this.format = format;
        this.bits = bits;
        this.color = color;
        this.timeMs = timeMs;
        this.durationMs = durationMs;
        this.timeUs = timeUs;
    }

    // PUBLIC API
    @Override public int width() { return this.width; }
    @Override public int height() { return this.height; }
    @Override public PixelFormat format() { return this.format; }
    @Override public int bits() { return this.bits; }
    @Override public Colorimetry color() { return this.color; }
    @Override public long timeMs() { return this.timeMs; }
    @Override public long durationMs() { return this.durationMs; }

    /** Returns FFmpeg's frame, which this one keeps owning. */
    public synchronized AVFrame frame() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFFRAME_CLOSED) + "Failed to read the picture, it is closed");
        return this.frame;
    }

    /** Returns the address of the first row of a plane. */
    public synchronized long address(final int plane) { return address(this.frame().data(plane)); }

    /** Returns the bytes from one row of a plane to the next, negative when it is stored upside down. */
    public synchronized int stride(final int plane) { return this.frame().linesize(plane); }

    @Override
    public synchronized Frame download() throws IOException {
        this.frame();
        final ByteBuffer pixels = ByteBuffer.allocateDirect(Math.toIntExact(this.format.frameBytes(this.width, this.height, this.bits))).order(ByteOrder.LITTLE_ENDIAN);
        pack(this.frame(), this.format, this.bits, pixels);
        return new Frame(pixels, this.width, this.height, this.format, this.bits, this.color, this.timeMs, this.durationMs);
    }

    @Override
    public synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        avutil.av_frame_free(this.frame);
    }

    // INTERNAL API
    // BRINGS A GPU FRAME DOWN INTO THE EMPTY into WITH ITS TAGS. A HARDWARE FRAME KEEPS ITS LEFT AND TOP CROPS, WHICH ONLY MOVE THE PLANES HERE
    static int transfer(final AVFrame from, final AVFrame into) {
        int result = avutil.av_hwframe_transfer_data(into, from, 0);
        if (result >= 0) result = avutil.av_frame_copy_props(into, from);
        if (result >= 0) result = avutil.av_frame_apply_cropping(into, avutil.AV_FRAME_CROP_UNALIGNED);
        return result;
    }

    // WRITES THE PLANES ONE AFTER ANOTHER WITHOUT GAPS INTO out FROM ITS POSITION, WHICH STAYS
    static void pack(final AVFrame from, final PixelFormat format, final int bits, final ByteBuffer out) {
        final BytePointer target = out.isDirect() ? new BytePointer(out) : null;
        int offset = 0;
        for (int p = 0; p < format.planes(); p++) {
            final int row = format.planeWidth(p, from.width()) * format.texelBytes(p, bits);
            final int rows = format.planeHeight(p, from.height());
            final BytePointer source = from.data(p);
            final int stride = from.linesize(p);
            if (target != null) avutil.av_image_copy_plane(target.getPointer(offset), row, source, stride, row, rows);
            else for (int y = 0; y < rows; y++) out.put(out.position() + offset + y * row, source.getPointer((long) y * stride).limit(row).asBuffer(), 0, row);
            offset += row * rows;
        }
    }

    static long address(final BytePointer pointer) { return pointer.address() + pointer.position(); }
}
