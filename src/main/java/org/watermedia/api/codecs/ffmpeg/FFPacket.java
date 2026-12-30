package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.Packet;
import org.watermedia.natives.ffmpeg.avcodec.AVPacket;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.global.avcodec;
import org.watermedia.natives.ffmpeg.global.avutil;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import java.io.IOException;
import java.nio.ByteBuffer;

/** A packet over FFmpeg's own, with its side data and its exact timestamps, which already count from the start of the source. */
public final class FFPacket extends Packet {
    private static final ByteBuffer EMPTY = ByteBuffer.allocateDirect(0);

    private final FFTrack source;
    private final long pts, dts, duration;
    private final boolean corrected;
    private AVPacket packet; // GUARDED BY this, null ONCE CLOSED OR TAKEN

    FFPacket(final FFTrack track, final AVPacket packet, final boolean corrected) {
        super(track, packet.size() <= 0 || FFTool.isNull(packet.data()) ? EMPTY : packet.data().limit(packet.size()).asBuffer(), track.ms(packet.pts()),
                track.ms(packet.dts() == avutil.AV_NOPTS_VALUE ? packet.pts() : packet.dts()), track.us(Math.max(0L, packet.duration())) / 1_000L,
                (packet.flags() & avcodec.AV_PKT_FLAG_KEY) != 0);
        this.source = track;
        this.pts = packet.pts();
        this.dts = packet.dts();
        this.duration = packet.duration();
        this.corrected = corrected;
        this.packet = packet;
    }

    // PUBLIC API
    @Override
    public synchronized ByteBuffer data() {
        if (this.packet == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFPACKET_CLOSED) + "Failed to read the packet, it is closed");
        return super.data();
    }

    /** Returns when it shows in {@link #timeBase()} units, or {@code AV_NOPTS_VALUE}. */
    public long pts() { return this.pts; }
    /** Returns when it is decoded in {@link #timeBase()} units, or {@code AV_NOPTS_VALUE}. */
    public long dts() { return this.dts; }
    /** Returns how long it lasts in {@link #timeBase()} units, 0 when unknown. */
    public long duration() { return this.duration; }
    /** Returns the unit of its timestamps. */
    public AVRational timeBase() { return this.source.timeBase(); }
    /** Returns whether the clock of its source jumped since the last seek, so its time was moved to follow the one before. */
    public boolean corrected() { return this.corrected; }

    @Override
    public synchronized void close() {
        if (this.packet != null) avcodec.av_packet_free(this.packet);
        this.packet = null;
    }

    // INTERNAL API
    /** Returns FFmpeg's packet, which this one keeps owning, or null once closed. */
    public synchronized AVPacket packet() { return this.packet; }

    /** Returns another handle over the same bytes and timestamps, for a packet that is decoded more than once. */
    public synchronized FFPacket retain() throws IOException {
        if (this.packet == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFPACKET_RETAIN_CLOSED) + "Failed to retain the packet, it is closed");
        final AVPacket copy = avcodec.av_packet_clone(this.packet);
        if (FFTool.isNull(copy)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFPACKET_RETAIN) + "Failed to retain the packet due to no memory");
        return new FFPacket(this.source, copy, this.corrected);
    }

    // HANDS THE NATIVE PACKET OF ANY PACKET OVER TO THE CALLER, WHO FREES IT, AND CLOSES packet ALSO WHEN IT FAILS. ONE THAT IS NOT OF
    // FFMPEG IS COPIED ONCE, WITH THE ZEROES ITS DECODERS READ PAST THE END
    static AVPacket take(final Packet packet, final FFTrack track) throws IOException {
        if (packet instanceof final FFPacket own) synchronized (own) {
            final AVPacket taken = own.packet;
            own.packet = null;
            if (taken == null) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFPACKET_TAKEN) + "Failed to feed the packet, it is closed");
            // ANOTHER TRACK MAY COUNT IN ANOTHER UNIT
            if (own.source != track) avcodec.av_packet_rescale_ts(taken, own.source.timeBase(), track.timeBase());
            return taken;
        }
        try (packet) {
            final ByteBuffer data = packet.data();
            final AVPacket copy = avcodec.av_packet_alloc();
            if (FFTool.isNull(copy)) throw new IOException(DataTool.errCode(WaterMedia.ERR_FFPACKET_ALLOC) + "Failed to allocate the packet");
            final int allocated = avcodec.av_new_packet(copy, data.remaining());
            if (allocated < 0) {
                avcodec.av_packet_free(copy);
                throw FFTool.failure("av_new_packet", allocated);
            }
            if (data.hasRemaining()) copy.data().limit(data.remaining()).asBuffer().put(data);
            final AVRational millis = avutil.av_make_q(1, 1_000);
            copy.pts(packet.timeMs() == Frame.NO_TIME ? avutil.AV_NOPTS_VALUE : avutil.av_rescale_q(packet.timeMs(), millis, track.timeBase()));
            copy.dts(packet.decodeMs() == Frame.NO_TIME ? avutil.AV_NOPTS_VALUE : avutil.av_rescale_q(packet.decodeMs(), millis, track.timeBase()));
            copy.duration(avutil.av_rescale_q(packet.durationMs(), millis, track.timeBase()));
            if (packet.key()) copy.flags(copy.flags() | avcodec.AV_PKT_FLAG_KEY);
            return copy;
        }
    }
}
