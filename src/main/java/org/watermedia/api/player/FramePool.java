package org.watermedia.api.player;

import org.lwjgl.system.MemoryUtil;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.VirtualFrame;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

// THE RAM OF THE PICTURES A PLAYBACK KEEPS TO SHOW THEM BACKWARDS, REUSED BETWEEN THEM. A DECODER HAS TOO FEW SURFACES TO KEEP THEM THERE
final class FramePool {
    private final ArrayDeque<ByteBuffer> free = new ArrayDeque<>();
    // GUARDED BY this
    private int size;       // BYTES OF THE BUFFERS IT REUSES: THE ONES OF ANOTHER LAYOUT ARE FREED
    private int used;       // BUFFERS NOBODY GAVE BACK YET
    private boolean closed;

    // A BUFFER FOR A PICTURE OF THAT MANY BYTES, WHICH Kept GIVES BACK
    synchronized ByteBuffer take(final int bytes) {
        if (this.size != bytes) this.trim();
        this.size = bytes;
        this.used++;
        final ByteBuffer buffer = this.free.pollLast();
        return buffer != null ? buffer.clear() : MemoryUtil.memAlloc(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    synchronized void give(final ByteBuffer buffer) {
        this.used--;
        if (this.closed || buffer.capacity() != this.size) MemoryUtil.memFree(buffer);
        else this.free.addLast(buffer);
    }

    synchronized int used() { return this.used; }

    // FREES WHAT NOBODY USES
    synchronized void trim() {
        while (!this.free.isEmpty()) MemoryUtil.memFree(this.free.pollLast());
        this.size = 0;
    }

    // FREES IT ALL, WHAT IS STILL IN USE AS SOON AS IT COMES BACK
    synchronized void close() {
        this.closed = true;
        this.trim();
    }

    // NESTED TYPES
    // A PICTURE IN A BUFFER OF THE POOL, ITS PLANES ONE AFTER ANOTHER WITHOUT GAPS
    static final class Kept implements VirtualFrame {
        private final FramePool pool;
        private final Frame frame;
        private boolean closed;

        Kept(final FramePool pool, final Frame frame) {
            this.pool = pool;
            this.frame = frame;
        }

        @Override public int width() { return this.frame.width(); }
        @Override public int height() { return this.frame.height(); }
        @Override public PixelFormat format() { return this.frame.format(); }
        @Override public int bits() { return this.frame.bits(); }
        @Override public Colorimetry color() { return this.frame.color(); }
        @Override public long timeMs() { return this.frame.timeMs(); }
        @Override public long durationMs() { return this.frame.durationMs(); }

        // THE SAME MEMORY, VALID UNTIL close()
        @Override public Frame download() { return this.frame; }

        @Override
        public synchronized void close() {
            if (this.closed) return;
            this.closed = true;
            this.pool.give(this.frame.pixels());
        }
    }
}
