package org.watermedia.api.codecs.ffmpeg;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;
import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.IFrame;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.Colorimetry.Matrix;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.natives.ffmpeg.avutil.AVChannelLayout;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.swresample.SwrContext;
import org.watermedia.natives.ffmpeg.swscale.SwsContext;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.natives.ffmpeg.global.swresample;
import org.watermedia.natives.ffmpeg.global.swscale;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.watermedia.WaterMedia.LOGGER;

/**
 * FFmpeg's scaler and resampler behind {@code Resampler}. The same object takes pictures or sound of any kind and rebuilds what
 * it needs when the input changes. One thread at a time.
 */
public final class FFResampler implements Closeable {
    private static final Marker IT = MarkerManager.getMarker(FFResampler.class.getSimpleName());
    // THE SCALER WORKS ON BLOCKS OF PIXELS AND RUNS PAST THE END OF A ROW THAT IS NOT A MULTIPLE OF THEM, SO ONLY WIDE ENOUGH TIGHT ROWS ARE
    // READ AND WRITTEN IN PLACE. THE REST GO THROUGH A PADDED FRAME
    private static final int BLOCK_PIXELS = 64;
    private static final int ALIGN_BYTES = 16;

    // PICTURES
    private SwsContext scaler;
    private int fromFormat, fromWidth, fromHeight, toFormat, toWidth, toHeight;
    private Colorimetry fromColor, toColor;
    private AVFrame loaded, scaled; // PADDED COPIES, REUSED WHILE THE SIZE STAYS
    private AVFrame reading, writing; // SHELLS OVER THE BUFFERS OF THE CALLER

    // SOUND
    private SwrContext resampler;
    private AVChannelLayout inputLayout;
    private int inputFormat, inputRate, outputRate, outputChannels;
    private SampleType outputType;
    private long nextMs = Frame.NO_TIME; // WHERE THE NEXT BLOCK STARTS

    // PUBLIC API
    /**
     * Converts a picture of any layout and depth into an 8-bit layout and a size, writing {@code out} from its position, and returns it
     * over those pixels. YUV turns into RGB by {@link IFrame#color()}; HDR is not tone mapped and keeps its transfer.
     */
    public Frame frame(final IFrame source, final PixelFormat format, final int width, final int height, final ByteBuffer out) throws IOException {
        // AN IMAGE OF THE GPU COMES DOWN FIRST
        if (source instanceof final VkFrame gpu) try (final FFFrame ram = gpu.fetch()) { return this.frame(ram, format, width, height, out); }

        final AVFrame from = source instanceof final FFFrame own ? own.frame() : this.load(source.download());
        final int bytes = Math.toIntExact(format.frameBytes(width, height, 8));
        final ByteBuffer pixels = out.slice(out.position(), bytes).order(ByteOrder.LITTLE_ENDIAN);
        final Colorimetry color;
        if (fits(pixels, width)) {
            if (this.writing == null) this.writing = shell();
            point(this.writing, pixels, format, 8, width, height);
            color = this.scale(from, source.color(), format, 8, width, height, this.writing);
        } else {
            this.scaled = padded(this.scaled, FFTool.avPixelFormat(format), width, height);
            color = this.scale(from, source.color(), format, 8, width, height, this.scaled);
            FFFrame.pack(this.scaled, format, 8, pixels);
        }
        return new Frame(pixels, width, height, format, 8, color, source.timeMs(), source.durationMs());
    }

    /**
     * Converts a block of sound of any type, rate and channel count, or gives what is left at the end when null. The result may be
     * empty, and what the resampler still held of an input that changed comes first.
     */
    public Samples samples(final Samples source, final SampleType type, final int rate, final int channels) throws IOException {
        final AVChannelLayout layout = new AVChannelLayout();
        try {
            if (source != null) FFTool.layout(layout, source.channels());
            final int format = source == null ? this.inputFormat : FFTool.avSampleFormat(source.type());
            final boolean same = source != null && source.type() == type && source.sampleRate() == rate && source.channels() == channels;
            ByteBuffer tail = null;
            if (source == null || same || this.changed(layout, format, source.sampleRate(), type, rate, channels)) tail = this.drain();
            final boolean led = tail != null && tail.hasRemaining();
            if (same && !led) {
                this.nextMs = this.end(source.timeMs(), source.count(), rate);
                return source;
            }

            final ByteBuffer body;
            long timeMs = this.nextMs;
            if (source == null) {
                body = null;
            } else if (same) {
                body = source.pcm();
            } else {
                if (this.resampler == null) this.open(layout, format, source.sampleRate(), type, rate, channels);
                // WHAT IT HOLDS COMES OUT FIRST, SO THE BLOCK STARTS THAT MUCH EARLIER THAN ITS INPUT
                final long heldMs = swresample.swr_get_delay(this.resampler, 1_000L);
                if (!led && source.timeMs() != Frame.NO_TIME) timeMs = source.timeMs() - heldMs;
                ByteBuffer input = source.pcm();
                if (!input.isDirect()) input = ByteBuffer.allocateDirect(input.remaining()).put(input.duplicate()).flip();
                try (final BytePointer data = new BytePointer(input); final PointerPointer<BytePointer> planes = new PointerPointer<>(1)) {
                    body = this.convert(planes.put(0, data), source.count());
                }
            }

            final int lead = led ? tail.remaining() : 0;
            final int rest = body == null ? 0 : body.remaining();
            final ByteBuffer pcm = lead == 0 && body != null ? body : ByteBuffer.allocateDirect(lead + rest).order(ByteOrder.LITTLE_ENDIAN);
            if (pcm != body) {
                if (lead > 0) pcm.put(tail);
                if (rest > 0) pcm.put(body.duplicate());
                pcm.flip();
            }
            final Samples block = new Samples(pcm, type, channels, rate, timeMs);
            this.nextMs = source == null ? Frame.NO_TIME : this.end(timeMs, block.count(), rate);
            return block;
        } finally {
            avutil.av_channel_layout_uninit(layout);
        }
    }

    /** Drops the sound it still holds, after a seek. */
    public void flush() {
        if (this.resampler != null) swresample.swr_free(this.resampler);
        this.resampler = null;
        this.nextMs = Frame.NO_TIME;
    }

    @Override
    public void close() {
        this.flush();
        if (this.inputLayout != null) avutil.av_channel_layout_uninit(this.inputLayout);
        this.inputLayout = null;
        if (this.scaler != null) swscale.sws_freeContext(this.scaler);
        this.scaler = null;
        for (final AVFrame frame: new AVFrame[] { this.loaded, this.scaled, this.reading, this.writing }) if (frame != null) avutil.av_frame_free(frame);
        this.loaded = this.scaled = this.reading = this.writing = null;
    }

    // INTERNAL API
    // A DECODED PICTURE WHOSE LAYOUT HAS NO PixelFormat AS BGRA, OR AS 16-BIT RGBA WHEN IT IS DEEP
    FFFrame plain(final AVFrame from, final Colorimetry color, final boolean deep, final long timeMs, final long durationMs, final long timeUs) throws IOException {
        final PixelFormat format = deep ? PixelFormat.RGBA : PixelFormat.BGRA;
        final int bits = deep ? 16 : 8;
        final AVFrame into = padded(null, FFTool.avPixelFormat(format, bits), from.width(), from.height());
        try {
            final Colorimetry converted = this.scale(from, color, format, bits, from.width(), from.height(), into);
            return new FFFrame(into, format, bits, converted, timeMs, durationMs, timeUs);
        } catch (final IOException | RuntimeException | Error e) {
            avutil.av_frame_free(into);
            throw e;
        }
    }

    // DECODED SOUND AS INTERLEAVED PCM IN THE ENGINE'S CHANNEL ORDER, WITH NOTHING HELD BACK WHILE THE RATE STAYS
    ByteBuffer pcm(final AVFrame frame, final SampleType type, final int rate, final int channels) throws IOException {
        final AVChannelLayout layout = new AVChannelLayout();
        try {
            // A LAYOUT WITHOUT AN ORDER (RAW PCM) IS READ AS THE ENGINE'S ONE OF ITS CHANNEL COUNT
            if (frame.ch_layout().order() == avutil.AV_CHANNEL_ORDER_UNSPEC) FFTool.layout(layout, frame.ch_layout().nb_channels());
            else avutil.av_channel_layout_copy(layout, frame.ch_layout());
            if (this.changed(layout, frame.format(), frame.sample_rate(), type, rate, channels)) this.flush();
            if (this.resampler == null) this.open(layout, frame.format(), frame.sample_rate(), type, rate, channels);
            return this.convert(frame.extended_data(), frame.nb_samples());
        } finally {
            avutil.av_channel_layout_uninit(layout);
        }
    }

    // A PICTURE OF ANY KIND IN THE LAYOUT AND SIZE OF into, WHICH IS FFMPEG'S OWN AND WRITABLE, AND IN THE MATRIX AND RANGE OF color
    void convert(final IFrame source, final AVFrame into, final Colorimetry color) throws IOException {
        if (source instanceof final VkFrame gpu) {
            try (final FFFrame ram = gpu.fetch()) { this.apply(ram.frame(), ram.color(), into, color); }
            return;
        }
        this.apply(source instanceof final FFFrame own ? own.frame() : this.load(source.download()), source.color(), into, color);
    }

    // WHAT A CONVERTER OF ANOTHER RATE STILL HOLDS WHEN frame NEEDS A NEW ONE, OR AT THE END WHEN NULL. NULL WITHOUT ANY
    Samples rest(final AVFrame frame) throws IOException {
        final AVChannelLayout layout = new AVChannelLayout();
        try {
            if (this.resampler == null || this.inputRate == this.outputRate) return null;
            if (frame != null) {
                if (frame.ch_layout().order() == avutil.AV_CHANNEL_ORDER_UNSPEC) FFTool.layout(layout, frame.ch_layout().nb_channels());
                else avutil.av_channel_layout_copy(layout, frame.ch_layout());
                if (!this.changed(layout, frame.format(), frame.sample_rate(), this.outputType, this.outputRate, this.outputChannels)) return null;
            }
            final ByteBuffer tail = this.drain();
            return tail == null || !tail.hasRemaining() ? null : Samples.of(tail, this.outputType, this.outputChannels, this.outputRate);
        } finally {
            avutil.av_channel_layout_uninit(layout);
        }
    }

    // HOW MUCH SOUND IT HOLDS, IN MICROSECONDS
    long heldUs() { return this.resampler == null ? 0L : swresample.swr_get_delay(this.resampler, 1_000_000L); }

    // PRIVATE HELPERS
    // THE PIXELS OF A PICTURE FOR THE SCALER: AS THEY ARE, OR IN A PADDED COPY
    private AVFrame load(final Frame source) throws IOException {
        final int format = FFTool.avPixelFormat(source.format(), source.bits());
        if (format == avutil.AV_PIX_FMT_NONE)
            throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFRESAMPLER_INPUT) + "Failed to convert the picture, FFmpeg has no " + source.bits() + "-bit " + source.format());
        if (fits(source.pixels(), source.width())) {
            if (this.reading == null) this.reading = shell();
            point(this.reading, source.pixels(), source.format(), source.bits(), source.width(), source.height());
            return this.reading.format(format);
        }
        this.loaded = padded(this.loaded, format, source.width(), source.height());
        final ByteBuffer pixels = source.pixels();
        final BytePointer data = pixels.isDirect() ? new BytePointer(pixels) : null;
        int offset = 0;
        for (int p = 0; p < source.format().planes(); p++) {
            final int row = source.format().planeWidth(p, source.width()) * source.format().texelBytes(p, source.bits());
            final int rows = source.format().planeHeight(p, source.height());
            final BytePointer plane = this.loaded.data(p);
            final int stride = this.loaded.linesize(p);
            if (data != null) avutil.av_image_copy_plane(plane, stride, data.getPointer(offset), row, row, rows);
            else for (int y = 0; y < rows; y++) plane.getPointer((long) y * stride).limit(row).asBuffer().put(pixels.slice(pixels.position() + offset + y * row, row));
            offset += row * rows;
        }
        return this.loaded;
    }

    // SCALES AND CONVERTS from INTO to, AND RETURNS THE COLOR IT LEFT WITH
    private Colorimetry scale(final AVFrame from, final Colorimetry color, final PixelFormat format, final int bits, final int width, final int height, final AVFrame to) throws IOException {
        to.format(FFTool.avPixelFormat(format, bits)).width(width).height(height);
        final boolean rgb = format == PixelFormat.RGB || format == PixelFormat.RGBA || format == PixelFormat.BGRA;
        // RGB HAS NO MATRIX: LUMA ALONE FOLLOWS BT.601, AS THE HOUSE-MADE CONVERSION DOES, AND YUV THE ONE ITS SIZE SUGGESTS
        final Colorimetry guess = Colorimetry.guess(format, width, height);
        final Matrix matrix = rgb ? Matrix.RGB : color.matrix() != Matrix.RGB ? color.matrix() : format == PixelFormat.GRAY ? Matrix.BT601 : color.wide() ? Matrix.BT2020 : guess.matrix();
        final boolean full = rgb || format == PixelFormat.GRAY || color.matrix() != Matrix.RGB && color.full();
        final boolean yuv = !rgb && color.matrix() != Matrix.RGB;
        final Colorimetry result = new Colorimetry(matrix, full, !rgb && (yuv ? color.cositedX() : guess.cositedX()), yuv && color.cositedY(), color.transfer(), color.wide());
        this.apply(from, color, to, result);
        return result;
    }

    // SCALES from INTO to, FROM ONE MATRIX AND RANGE INTO ANOTHER
    private void apply(final AVFrame from, final Colorimetry color, final AVFrame to, final Colorimetry into) throws IOException {
        final int source = from.format();
        final int target = to.format();
        final int width = to.width();
        final int height = to.height();
        final boolean moved = this.scaler == null || source != this.fromFormat || from.width() != this.fromWidth || from.height() != this.fromHeight
                || target != this.toFormat || width != this.toWidth || height != this.toHeight;
        if (moved) {
            if (this.scaler != null) swscale.sws_freeContext(this.scaler);
            this.scaler = null;
            if (swscale.sws_isSupportedInput(source) == 0 || swscale.sws_isSupportedOutput(target) == 0)
                throw new UnsupportedFormatException(DataTool.errCode(WaterMedia.ERR_FFRESAMPLER_PAIR) + "Failed to convert the picture, the scaler does not turn " + FFTool.string(avutil.av_get_pix_fmt_name(source), source) + " into " + FFTool.string(avutil.av_get_pix_fmt_name(target), target));
            // THE AREA AVERAGE IS EXACT ON WHOLE FACTORS
            final boolean whole = (width != from.width() || height != from.height()) && from.width() % width == 0 && from.height() % height == 0;
            this.scaler = swscale.sws_getContext(from.width(), from.height(), source, width, height, target, whole ? swscale.SWS_AREA : swscale.SWS_BILINEAR, null, null, (double[]) null);
            if (FFTool.isNull(this.scaler)) {
                this.scaler = null;
                throw new IOException(DataTool.errCode(WaterMedia.ERR_FFRESAMPLER_SCALER) + "Failed to create the scaler from " + from.width() + "x" + from.height() + " to " + width + "x" + height);
            }
            this.fromFormat = source;
            this.fromWidth = from.width();
            this.fromHeight = from.height();
            this.toFormat = target;
            this.toWidth = width;
            this.toHeight = height;
        }
        // WITHOUT THE SOURCE'S MATRIX AND RANGE IT TAKES EVERY PICTURE AS BT.601
        if (moved || !color.equals(this.fromColor) || !into.equals(this.toColor)) {
            final boolean fromRgb = color.matrix() == Matrix.RGB;
            final boolean toRgb = into.matrix() == Matrix.RGB;
            final int details = swscale.sws_setColorspaceDetails(this.scaler, swscale.sws_getCoefficients(coefficients(fromRgb ? into.matrix() : color.matrix())), color.full() ? 1 : 0,
                    swscale.sws_getCoefficients(coefficients(toRgb ? color.matrix() : into.matrix())), into.full() ? 1 : 0, 0, 1 << 16, 1 << 16);
            if (details < 0 && !(fromRgb && toRgb)) LOGGER.warn(IT, "The scaler refused {} into {} (code {}) and keeps its default colorimetry", color, into, details);
            this.fromColor = color;
            this.toColor = into;
        }
        final int rows = swscale.sws_scale(this.scaler, from.data(), from.linesize(), 0, from.height(), to.data(), to.linesize());
        if (rows <= 0) throw FFTool.failure("sws_scale", rows);
    }

    private boolean changed(final AVChannelLayout layout, final int format, final int rate, final SampleType type, final int outRate, final int channels) {
        return this.resampler != null && (format != this.inputFormat || rate != this.inputRate || type != this.outputType || outRate != this.outputRate || channels != this.outputChannels
                || avutil.av_channel_layout_compare(layout, this.inputLayout) != 0);
    }

    private void open(final AVChannelLayout layout, final int format, final int rate, final SampleType type, final int outRate, final int channels) throws IOException {
        final AVChannelLayout output = new AVChannelLayout();
        final SwrContext created = new SwrContext(null);
        try {
            FFTool.layout(output, channels);
            int result = swresample.swr_alloc_set_opts2(created, output, FFTool.avSampleFormat(type), outRate, layout, format, rate, 0, null);
            if (result >= 0) result = swresample.swr_init(created);
            if (result < 0) {
                if (!created.isNull()) swresample.swr_free(created);
                throw FFTool.failure("swr_init", result);
            }
        } finally {
            avutil.av_channel_layout_uninit(output);
        }
        if (this.inputLayout == null) this.inputLayout = new AVChannelLayout();
        avutil.av_channel_layout_copy(this.inputLayout, layout);
        this.resampler = created;
        this.inputFormat = format;
        this.inputRate = rate;
        this.outputType = type;
        this.outputRate = outRate;
        this.outputChannels = channels;
    }

    // WHAT THE RESAMPLER STILL HOLDS, AFTER WHICH IT IS GONE
    private ByteBuffer drain() throws IOException {
        if (this.resampler == null) return null;
        final ByteBuffer tail = this.convert(null, 0);
        swresample.swr_free(this.resampler);
        this.resampler = null;
        return tail;
    }

    private ByteBuffer convert(final PointerPointer<?> data, final int count) throws IOException {
        final int capacity = Math.max(0, swresample.swr_get_out_samples(this.resampler, count));
        final int frame = this.outputChannels * this.outputType.bytes();
        final ByteBuffer pcm = ByteBuffer.allocateDirect(Math.multiplyExact(capacity, frame)).order(ByteOrder.LITTLE_ENDIAN);
        if (capacity == 0) return pcm;
        try (final BytePointer into = new BytePointer(pcm); final PointerPointer<BytePointer> planes = new PointerPointer<>(1)) {
            final int converted = swresample.swr_convert(this.resampler, planes.put(0, into), capacity, data, count);
            if (converted < 0) throw FFTool.failure("swr_convert", converted);
            return pcm.limit(converted * frame);
        }
    }

    private long end(final long timeMs, final int count, final int rate) {
        final long from = timeMs != Frame.NO_TIME ? timeMs : this.nextMs;
        return from == Frame.NO_TIME ? Frame.NO_TIME : from + count * 1_000L / rate;
    }

    // UTILITY
    private static int coefficients(final Matrix matrix) {
        return switch (matrix) {
            case BT601 -> swscale.SWS_CS_ITU601;
            case BT709, RGB -> swscale.SWS_CS_ITU709;
            case BT2020 -> swscale.SWS_CS_BT2020;
        };
    }

    private static boolean fits(final ByteBuffer pixels, final int width) {
        return pixels.isDirect() && width % BLOCK_PIXELS == 0 && FFFrame.address(new BytePointer(pixels)) % ALIGN_BYTES == 0;
    }

    private static AVFrame shell() throws IOException {
        final AVFrame frame = avutil.av_frame_alloc();
        if (FFTool.isNull(frame)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFRESAMPLER_SHELL) + "Failed to allocate the frame of the scaler");
        return frame;
    }

    // MAKES A SHELL NAME THE TIGHT PLANES OF A BUFFER, WHICH IT NEVER OWNS
    private static void point(final AVFrame shell, final ByteBuffer pixels, final PixelFormat format, final int bits, final int width, final int height) {
        final BytePointer data = new BytePointer(pixels);
        long offset = 0;
        for (int p = 0; p < format.planes(); p++) {
            final int row = format.planeWidth(p, width) * format.texelBytes(p, bits);
            shell.data(p, data.getPointer(offset)).linesize(p, row);
            offset += (long) row * format.planeHeight(p, height);
        }
        shell.width(width).height(height);
    }

    private static AVFrame padded(final AVFrame old, final int format, final int width, final int height) throws IOException {
        if (!FFTool.isNull(old) && old.format() == format && old.width() == width && old.height() == height) return old;
        if (old != null) avutil.av_frame_free(old);
        final AVFrame frame = shell();
        frame.format(format).width(width).height(height);
        final int allocated = avutil.av_frame_get_buffer(frame, 0);
        if (allocated >= 0) return frame;
        avutil.av_frame_free(frame);
        throw FFTool.failure("av_frame_get_buffer", allocated);
    }
}
