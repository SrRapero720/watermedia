package org.watermedia.api.codecs.ffmpeg;

import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.Pointer;
import org.watermedia.natives.ffmpeg.avformat.AVIOInterruptCB.Callback_Pointer;
import org.watermedia.tools.IOTool;

import java.io.IOException;
import java.io.InputStream;

/**
 * Cuts the blocking I/O of one {@link FFSource} from any thread. It exists before the source, so an open can be cut too:
 * {@link #abort()} is final, {@link #interrupt()} lasts until the next seek.
 */
public final class FFAbort {
    // ONE CALLBACK FOR EVERY SOURCE, READING THE FLAG ITS opaque POINTS AT: JAVACPP BINDS AT MOST 10 LIVE INSTANCES PER CALLBACK CLASS
    static final Callback_Pointer INTERRUPT = new Callback_Pointer() {
        @Override
        public int call(final Pointer opaque) {
            // NOTHING THROWN MAY CROSS THE C OF FFMPEG: WITHOUT ITS FLAG THE CALL IS CUT
            try { return opaque == null || opaque.isNull() ? 1 : new IntPointer(opaque).get(); }
            catch (final Throwable e) { return 1; }
        }
    };

    final IntPointer flag = new IntPointer(new int[1]); // FREED BY JAVACPP ONCE NOBODY HOLDS THIS OBJECT, AND ITS SOURCE DOES
    private volatile boolean aborted;
    // GUARDED BY this
    private Thread waiter;      // WAITS OUTSIDE FFMPEG BEFORE THE OPEN
    private Thread reader;      // INSIDE A read() OF THE STREAM
    private InputStream stream; // CLOSED BY AN ABORT: FFMPEG'S FLAG DOES NOT WAKE A read() OF JAVA
    private boolean woken;
    private boolean shielded;

    // PUBLIC API
    /** Ends every read, seek and open of its source for good and wakes the thread inside one; returns at once. */
    public void abort() {
        final InputStream closing;
        synchronized (this) {
            this.aborted = true;
            this.flag.put(1);
            if (this.waiter != null) this.waiter.interrupt();
            if (this.reader != null && !this.reader.isInterrupted()) {
                this.woken = true;
                this.reader.interrupt();
            }
            closing = this.stream;
            this.stream = null;
        }
        IOTool.closeQuietly(closing);
    }

    /** Cuts the read or seek in progress short without ending the source; the next seek clears it. */
    public synchronized void interrupt() { if (!this.shielded) this.flag.put(1); }

    /** Returns whether {@link #abort()} was called. */
    public boolean aborted() { return this.aborted; }

    /** Returns whether an abort or an interrupt is in force. */
    public boolean raised() { return this.flag.get() != 0; }

    /** Sets the thread an abort also interrupts while it waits outside FFmpeg, such as for a cached copy, or null for none. */
    public synchronized void waiter(final Thread thread) {
        this.waiter = thread;
        if (thread != null && this.aborted) thread.interrupt();
    }

    // INTERNAL API
    synchronized void clear() { if (!this.aborted) this.flag.put(0); }

    // A REOPEN CLOSES THE SOURCE FIRST, SO ONLY AN ABORT MAY CUT IT
    synchronized void shield(final boolean on) {
        this.shielded = on;
        if (!this.aborted) this.flag.put(0);
    }

    // THE STREAM AN ABORT CLOSES, AT ONCE WHEN IT ALREADY CAME
    public void stream(final InputStream source) {
        synchronized (this) {
            if (!this.aborted) this.stream = source;
            if (!this.aborted) return;
        }
        IOTool.closeQuietly(source);
    }

    // READS THE STREAM WITH ITS THREAD KNOWN, AND TAKES BACK THE INTERRUPT AN ABORT WOKE IT WITH
    int read(final InputStream source, final byte[] into, final int length) throws IOException {
        synchronized (this) { this.reader = Thread.currentThread(); }
        try {
            // A STREAM THAT GIVES NOTHING IS ASKED FOR ONE BYTE, WHICH BLOCKS UNTIL IT COMES
            final int read = source.read(into, 0, length);
            if (read != 0) return read;
            final int single = source.read();
            if (single < 0) return -1;
            into[0] = (byte) single;
            return 1;
        } finally {
            synchronized (this) {
                this.reader = null;
                if (this.woken) Thread.interrupted();
                this.woken = false;
            }
        }
    }
}
