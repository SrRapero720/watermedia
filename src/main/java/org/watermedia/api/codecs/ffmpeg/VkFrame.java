package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.AVHWFramesContext;
import org.watermedia.natives.ffmpeg.avutil.AVVkFrame;
import org.watermedia.natives.ffmpeg.avutil.AVVulkanDeviceContext;
import org.watermedia.natives.ffmpeg.avutil.AVVulkanFramesContext;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;

/**
 * A picture on the Vulkan device it was decoded on, under the protocol of {@code hwcontext_vulkan.h}: with {@link #lock()} held,
 * wait each image's semaphore at its value, signal a higher one and state what changed through {@link #update}. The GPU reads it
 * through a {@link #retain()} of its own, closed once its fence signals.
 */
public final class VkFrame implements VirtualFrame {
    private final AVFrame frame;
    private final AVHWFramesContext pool;
    private final long poolId;
    private final AVVulkanFramesContext layout;
    private final AVVkFrame images;
    private final PixelFormat format;
    private final int bits;
    private final Colorimetry color;
    private final long timeMs, durationMs;
    private boolean closed;

    // OWNS frame FROM HERE ON. poolId COMES FROM THE VkPool OF ITS PRODUCER
    VkFrame(final AVFrame frame, final long poolId, final PixelFormat format, final int bits, final Colorimetry color, final long timeMs, final long durationMs) {
        this.frame = frame;
        this.pool = new AVHWFramesContext(frame.hw_frames_ctx().data());
        this.poolId = poolId;
        this.layout = new AVVulkanFramesContext(this.pool.hwctx());
        this.images = new AVVkFrame(frame.data(0));
        this.format = format;
        this.bits = bits;
        this.color = color;
        this.timeMs = timeMs;
        this.durationMs = durationMs;
    }

    // PUBLIC API
    @Override public synchronized int width() { return this.open().width() - this.cropLeft(); }
    @Override public synchronized int height() { return this.open().height() - this.cropTop(); }
    @Override public PixelFormat format() { return this.format; }
    @Override public int bits() { return this.bits; }
    @Override public Colorimetry color() { return this.color; }
    @Override public long timeMs() { return this.timeMs; }
    @Override public long durationMs() { return this.durationMs; }

    // THE PICTURE INSIDE ITS IMAGES
    /** Returns the width of the images, which the picture is a part of. */
    public synchronized int codedWidth() { return this.pool().width(); }
    /** Returns the height of the images, which the picture is a part of. */
    public synchronized int codedHeight() { return this.pool().height(); }
    /** Returns the column of the images the picture starts at. */
    public synchronized int cropLeft() { return (int) this.open().crop_left(); }
    /** Returns the row of the images the picture starts at. */
    public synchronized int cropTop() { return (int) this.open().crop_top(); }

    // THE POOL
    /** Returns the number that names the pool, equal in every frame of it and never given to another. */
    public synchronized long poolId() { this.open(); return this.poolId; }
    /** Returns the address of the {@code VkDevice} the images live on. */
    public synchronized long device() { return new AVVulkanDeviceContext(this.pool().device_ctx().hwctx()).act_dev(); }
    /** Returns the pool, for its size and its device. */
    public synchronized AVHWFramesContext pool() { this.open(); return this.pool; }
    /** Returns how the pool makes its images: formats, usage, tiling and flags. */
    public synchronized AVVulkanFramesContext layout() { this.open(); return this.layout; }
    /** Returns a new reference that keeps the pool alive, for the caller to free with {@code av_buffer_unref}. */
    public synchronized AVBufferRef retainPool() { return avutil.av_buffer_ref(this.open().hw_frames_ctx()); }

    // THE IMAGES
    /** Returns how many images hold the planes: one multiplanar image, or one per plane. */
    public synchronized int images() {
        this.open();
        int count = 0;
        while (count < AVFrame.AV_NUM_DATA_POINTERS && this.images.img(count) != 0L) count++;
        return count;
    }
    /** Returns the images with their memory, layout, semaphores and values; the changing ones are read with {@link #lock()} held. */
    public synchronized AVVkFrame image() { this.open(); return this.images; }
    // BOTH WORK OUTSIDE THE MONITOR: A THREAD THAT WAITED FOR THE LOCK INSIDE IT WOULD NEVER LET THE OTHER ONE GIVE IT BACK
    /** Takes the lock that guards the state of the images, which the decoder takes too; close this only after {@link #unlock()}. */
    public void lock() {
        final AVVkFrame image = this.image(); // FIRST: A CLOSED ONE HAS NO POOL TO ASK FOR ITS LOCK
        this.layout.lock_frame().call(this.pool, image);
    }
    /** Releases the lock taken by {@link #lock()}. */
    public void unlock() {
        final AVVkFrame image = this.image();
        this.layout.unlock_frame().call(this.pool, image);
    }

    /** States, with {@link #lock()} held, how the reader left an image: the value its semaphore reaches, its layout, the pending access and its queue family. */
    public synchronized void update(final int image, final long semaphore, final int layout, final long access, final int family) {
        this.image().sem_value(image, semaphore).layout(image, layout).access(image, access).queue_family(image, family);
    }

    /** Returns another handle over the same images, which stay out of the decoder's pool until both close. */
    public synchronized VkFrame retain() throws IOException {
        final AVFrame copy = avutil.av_frame_clone(this.open());
        if (FFTool.isNull(copy)) throw new IOException(DataTool.errCode(WaterMedia.ERR_VKFRAME_RETAIN) + "Failed to retain the GPU picture due to no memory");
        return new VkFrame(copy, this.poolId, this.format, this.bits, this.color, this.timeMs, this.durationMs);
    }

    /** Returns this picture in RAM with its own strides, for an engine that cannot sample it. */
    public FFFrame fetch() throws IOException {
        // THE COPY TAKES THE LOCK OF THE IMAGES, SO IT READS A REFERENCE OF ITS OWN OUTSIDE THE MONITOR (SEE lock)
        final int result;
        final AVFrame ram;
        try (final VkFrame own = this.retain()) {
            ram = avutil.av_frame_alloc();
            if (FFTool.isNull(ram)) throw new IOException(DataTool.errCode(WaterMedia.ERR_VKFRAME_ALLOC) + "Failed to allocate the picture");
            result = FFFrame.transfer(own.frame, ram);
        }
        final FFTool.Pixels pixels = result < 0 ? null : FFTool.pixels(ram.format());
        if (pixels != null) return new FFFrame(ram, pixels.format(), pixels.bits(), this.color, this.timeMs, this.durationMs, this.timeMs == Frame.NO_TIME ? Frame.NO_TIME : this.timeMs * 1_000L);
        final int format = ram.format();
        avutil.av_frame_free(ram);
        if (result < 0) throw FFTool.failure("av_hwframe_transfer_data", result);
        throw new IOException(DataTool.errCode(WaterMedia.ERR_VKFRAME_FORMAT) + "Failed to download the GPU picture due to unknown layout: " + FFTool.string(avutil.av_get_pix_fmt_name(format), format));
    }

    @Override
    public Frame download() throws IOException {
        try (final FFFrame ram = this.fetch()) { return ram.download(); }
    }

    @Override
    public synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        avutil.av_frame_free(this.frame);
    }

    // PRIVATE HELPERS
    private AVFrame open() {
        if (this.closed) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_VKFRAME_CLOSED) + "Failed to read the GPU picture, it is closed");
        return this.frame;
    }
}
