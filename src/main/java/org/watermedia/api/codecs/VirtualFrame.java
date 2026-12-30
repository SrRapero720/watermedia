package org.watermedia.api.codecs;

import java.io.Closeable;

/** A picture that lives outside RAM, such as a GPU image. Closing it gives it back to its pool. */
public interface VirtualFrame extends IFrame, Closeable {
    /** Gives the picture back; a second call does nothing. */
    @Override
    void close();
}
