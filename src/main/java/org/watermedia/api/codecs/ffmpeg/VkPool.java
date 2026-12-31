package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;

import java.util.concurrent.atomic.AtomicLong;

import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_ref;
import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_unref;

// NUMBERS THE POOLS THE FRAMES OF ONE PRODUCER COME FROM, NEVER TWICE THE SAME. FFMPEG NAMES A POOL ONLY BY ITS ADDRESS, WHICH
// THE NEXT ONE OFTEN GETS, AND KEEPS user_opaque AND free OF A DECODER'S POOL FOR ITSELF
final class VkPool {
    private static final AtomicLong SERIAL = new AtomicLong();

    private AVBufferRef ref; // THE CURRENT POOL, HELD UNTIL THE NEXT ONE COMES: WHILE IT LIVES NO OTHER HAS ITS ADDRESS
    private long id;

    // THE NUMBER OF THE POOL OF A FRAME, A NEW ONE WHEN IT IS NOT THE POOL OF THE FRAME BEFORE
    long of(final AVFrame frame) {
        if (this.ref != null && this.ref.data().address() == frame.hw_frames_ctx().data().address()) return this.id;
        this.close();
        this.ref = av_buffer_ref(frame.hw_frames_ctx()); // NULL WITHOUT MEMORY: THE NEXT FRAME GETS ANOTHER NUMBER
        return this.id = SERIAL.incrementAndGet();
    }

    void close() {
        if (this.ref != null) av_buffer_unref(this.ref);
        this.ref = null;
    }
}
