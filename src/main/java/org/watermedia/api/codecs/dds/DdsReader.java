package org.watermedia.api.codecs.dds;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecException;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.MediaMetadata;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.MediaType;
import org.watermedia.tools.DataTool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Reads the block-compressed frames of a DDS as slices of one direct buffer, which a GPU engine uploads as they are. */
public final class DdsReader {
    private static final long MAX_TEXTURE_BYTES = 512L << 20;

    private DdsReader() {}

    /** Returns every frame of a DDS from the buffer's position. A direct buffer is sliced, a heap one is copied once. */
    public static ImageData read(final ByteBuffer file) throws CodecException {
        final DdsHeader.Info info = DdsHeader.read(file);
        final long[] delays = delays(file, info);
        final int frameBytes = (int) info.frameBytes();
        final ByteBuffer texture = file.slice(file.position() + DdsHeader.BYTES, info.arraySize() * frameBytes);
        final ByteBuffer blocks = texture.isDirect() ? texture : ByteBuffer.allocateDirect(texture.remaining()).put(texture).flip();

        final List<Frame> frames = new ArrayList<>(info.arraySize());
        long timeMs = 0L;
        for (int i = 0; i < info.arraySize(); i++) {
            frames.add(new Frame(blocks.slice(i * frameBytes, frameBytes).order(ByteOrder.LITTLE_ENDIAN), info.width(), info.height(), info.format(), 8, Colorimetry.SRGB, timeMs, delays[i]));
            timeMs += delays[i];
        }
        return new ImageData(frames, info.width(), info.height(), info.format(), timeMs, frames.size() > 1 ? ImageData.REPEAT_FOREVER : 1);
    }

    /** Returns what a DDS holds without reading its blocks. */
    public static MediaInfo info(final ByteBuffer file) throws CodecException {
        final DdsHeader.Info info = DdsHeader.read(file);
        long durationMs = 0L;
        for (final long delay: delays(file, info)) durationMs += delay;
        final int frames = info.arraySize();
        return new MediaInfo(Muldex.DDS, durationMs, List.of(new MediaInfo.Track(0, info.format().name(), MediaType.IMAGE, info.width(), info.height(), info.format(), 8, Colorimetry.SRGB,
                true, false, durationMs > 0 ? frames * 1_000f / durationMs : 0f, frames, frames > 1 ? ImageData.REPEAT_FOREVER : 1, 0, 0, 0L, null, null)), MediaMetadata.EMPTY);
    }

    // THE DELAYS OF THE FOOTER, ALL ZERO WITHOUT ONE, ONCE THE FILE IS KNOWN TO HOLD EVERY BLOCK IT DECLARES
    private static long[] delays(final ByteBuffer file, final DdsHeader.Info info) throws CodecException {
        final long bytes = info.arraySize() * info.frameBytes();
        if (bytes > MAX_TEXTURE_BYTES) throw new CodecException(DataTool.errCode(WaterMedia.ERR_DDSREADER_SIZE) + "Failed to read the DDS due to excessive size: " + bytes + " bytes");
        if (file.remaining() < DdsHeader.BYTES + bytes) throw new CodecException(DataTool.errCode(WaterMedia.ERR_DDSREADER_TRUNCATED) + "Failed to read the DDS due to truncated data: need " + (DdsHeader.BYTES + bytes) + " bytes");
        final long[] delays = DdsHeader.readFooter(file.duplicate().position(file.position() + DdsHeader.BYTES + (int) bytes), info.arraySize());
        long total = 0L;
        for (final long delay: delays) {
            if (delay < 0 || delay > Long.MAX_VALUE - total) throw new CodecException(DataTool.errCode(WaterMedia.ERR_DDSREADER_DELAYS) + "Failed to read the DDS due to invalid frame delays");
            total += delay;
        }
        return delays;
    }
}
