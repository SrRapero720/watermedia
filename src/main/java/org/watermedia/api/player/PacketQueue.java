package org.watermedia.api.player;

import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.ffmpeg.FFPacket;

import java.util.ArrayDeque;
import java.util.List;

// THE PACKETS OF ONE TRACK BETWEEN THE THREAD THAT READS THEM AND THE ONE THAT DECODES THEM. IT OWNS WHAT IT HOLDS AND CLOSES WHAT NOBODY
// TAKES. ITS READER DECIDES HOW MUCH IS ENOUGH, SO A put NEVER WAITS
final class PacketQueue {
    // WHAT THE OBJECTS OF A PACKET WEIGH BESIDES ITS PAYLOAD, SO A FLOOD OF EMPTY ONES STILL REACHES THE BYTE LIMIT OF ITS READER
    static final int ENTRY_BYTES = 256;
    // THE LONGEST A PACKET MAY SAY IT PLAYS: A BROKEN DURATION NEVER PASSES FOR ENOUGH MEDIA ALONE
    static final long PACKET_LIMIT_MS = 10_000L;

    private final ArrayDeque<Entry> packets = new ArrayDeque<>();
    // GUARDED BY this
    private boolean aborted;
    private boolean working; // THE ENTRY TAKEN LAST IS A SPAN, WHICH GIVES ITS FRAMES UNTIL THE NEXT take
    private long totalBytes;
    private long totalMs;
    private int count; // PACKETS AND SPANS, WITHOUT THE END MARKS

    // ENQUEUES A PACKET, OR CLOSES IT WHEN THE QUEUE WAS ABORTED
    synchronized void put(final Packet packet, final int generation) {
        if (this.aborted) {
            packet.close();
            return;
        }
        final int bytes = packet.data().remaining() + ENTRY_BYTES;
        final long duration = Math.min(packet.durationMs(), PACKET_LIMIT_MS);
        this.packets.addLast(new Entry(packet, null, generation, bytes, duration));
        this.totalBytes += bytes;
        this.totalMs += duration;
        this.count++;
        this.notifyAll();
    }

    // ENQUEUES WHAT PLAYS BACKWARDS AS ONE ENTRY, OR CLOSES IT WHEN THE QUEUE WAS ABORTED
    synchronized void put(final Span span, final int generation) {
        if (this.aborted) {
            span.close();
            return;
        }
        this.packets.addLast(new Entry(null, span, generation, span.bytes(), 1L));
        this.totalBytes += span.bytes();
        this.totalMs++;
        this.count++;
        this.notifyAll();
    }

    // MARKS THE END OF THE INPUT FOR A GENERATION: THE DECODER DRAINS WHEN THE MARK COMES OUT
    synchronized void finish(final int generation) {
        if (this.aborted) return;
        this.packets.addLast(new Entry(null, null, generation, 0, 0L));
        this.notifyAll();
    }

    // THE NEXT ENTRY, WAITING WHILE THERE IS NONE. ITS PACKET BELONGS TO THE CALLER, AND ONE WITHOUT IT IS THE END OF THE INPUT. null ONCE THE
    // QUEUE IS ABORTED OR THE WAIT INTERRUPTED
    synchronized Entry take() {
        this.working = false;
        while (this.packets.isEmpty() && !this.aborted) {
            try {
                this.wait();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (this.aborted) return null;
        final Entry entry = this.poll();
        this.working = entry.span() != null;
        return entry;
    }

    // CLOSES EVERYTHING BEFORE THE LAST KEYFRAME AT OR BEFORE A TIME, WHERE A DECODER THAT CANNOT KEEP UP GOES ON, OR RETURNS false WITHOUT ONE
    synchronized boolean skip(final long timeMs) {
        int position = 0;
        int last = -1;
        for (final Entry entry: this.packets) {
            if (entry.packet() == null) break;
            if (entry.packet().key() && entry.packet().timeMs() != Frame.NO_TIME && entry.packet().timeMs() <= timeMs) last = position;
            position++;
        }
        for (int i = 0; i < last; i++) this.poll().packet().close();
        return last >= 0;
    }

    // CLOSES EVERY PENDING PACKET, AS THE READER DOES WHEN IT SERVES A SEEK
    synchronized void flush() {
        while (!this.packets.isEmpty()) {
            final Entry entry = this.poll();
            if (entry.packet() != null) entry.packet().close();
            if (entry.span() != null) entry.span().close();
        }
    }

    // WHETHER IT HOLDS ENOUGH TO STOP READING: SO MANY BYTES, OR SO MUCH MEDIA IN MORE THAN A FEW PACKETS
    synchronized boolean holds(final long bytes, final int packets, final long ms) {
        return this.totalBytes >= bytes || this.count > packets && this.durationMs() >= ms;
    }

    synchronized boolean empty() { return this.count == 0; }

    // WHETHER A SPAN WAITS HERE OR IS STILL DECODING
    synchronized boolean working() { return this.count > 0 || this.working; }

    // WHETHER THE END OF THE INPUT CLOSES IT: NOTHING MORE COMES BEHIND WHAT IS QUEUED UNTIL A SEEK
    synchronized boolean closed() { return !this.packets.isEmpty() && this.packets.peekLast().end(); }

    synchronized long byteSize() { return this.totalBytes; }

    // THE MEDIA QUEUED: THE LENGTHS OF ITS PACKETS, ELSE THE DISTANCE FROM THE FIRST TO THE LAST WHEN THEY STATE NONE, AND AT LEAST 1 WHILE ONE WAITS
    synchronized long durationMs() {
        if (this.count == 0) return 0L;
        if (this.totalMs > 0L) return this.totalMs;
        // PACKETS ALWAYS COME BEFORE THE END MARK OF THEIR GENERATION, SO THE HEAD IS ONE
        final long first = this.packets.peekFirst().packet().decodeMs();
        final long last = this.lastMs();
        return first == Frame.NO_TIME || last == Frame.NO_TIME ? 1L : Math.max(1L, last - first);
    }

    // WHERE THE LAST PACKET SITS IN ITS TRACK, Frame.NO_TIME WHEN IT DOES NOT SAY OR THERE IS NONE
    synchronized long lastMs() {
        final Entry last = this.last();
        return last == null ? Frame.NO_TIME : last.packet().decodeMs();
    }

    // WHETHER A CLOCK JUMP OF THE SOURCE MOVED THE TIME OF THE LAST PACKET, WHICH THEN NO LONGER NAMES THE PICTURES
    synchronized boolean corrected() {
        final Entry last = this.last();
        return last != null && last.packet() instanceof final FFPacket packet && packet.corrected();
    }

    // WAKES THE DECODER FOR GOOD AND CLOSES WHAT IS LEFT
    synchronized void abort() {
        this.aborted = true;
        this.flush();
        this.notifyAll();
    }

    // PRIVATE HELPERS. CALL THEM UNDER this
    private Entry poll() {
        final Entry entry = this.packets.pollFirst();
        this.totalBytes -= entry.bytes();
        this.totalMs -= entry.durationMs();
        if (!entry.end()) this.count--;
        return entry;
    }

    private Entry last() {
        // AT MOST ONE END MARK CLOSES THE QUEUE
        final var entries = this.packets.descendingIterator();
        while (entries.hasNext()) {
            final Entry entry = entries.next();
            if (entry.packet() != null) return entry;
        }
        return null;
    }

    // NESTED TYPES
    // A PACKET, A SPAN OR THE END OF THE INPUT WHEN BOTH ARE null, AND WHAT IT COUNTED FOR
    record Entry(Packet packet, Span span, int generation, int bytes, long durationMs) {
        boolean end() { return this.packet == null && this.span == null; }
    }

    // WHAT PLAYS BACKWARDS AT ONCE: PACKETS OF ONE TRACK IN THE ORDER THEY DECODE, THE FIRST ONE A KEYFRAME, OF WHICH ONLY fromMs TO untilMs PLAYS.
    // A span THAT REACHES THE START OF THE MEDIA HAS NO fromMs (Long.MIN_VALUE)
    record Span(List<Packet> packets, long fromMs, long untilMs, int bytes) {
        void close() { this.packets.forEach(Packet::close); }
    }
}
