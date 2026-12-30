package org.watermedia.api.codecs;

import org.watermedia.api.util.Colorimetry;
import org.watermedia.api.util.PixelFormat;

import java.io.IOException;

/** What every picture has, wherever it lives. */
public interface IFrame {
    /** Returns the width in pixels. */
    int width();
    /** Returns the height in pixels. */
    int height();
    /** Returns the pixel layout. */
    PixelFormat format();
    /** Returns the bits each sample spans in the buffer: 8, 10, 12, 16, or 32 for float. */
    int bits();
    /** Returns how its values map to color: matrix, range and HDR transfer. */
    Colorimetry color();
    /** Returns when it shows, in milliseconds from the start, or {@link Frame#NO_TIME}. */
    long timeMs();
    /** Returns how long it shows in milliseconds, 0 when unknown. */
    long durationMs();
    /** Returns this picture in RAM, copying it when it lives elsewhere. */
    Frame download() throws IOException;
}
