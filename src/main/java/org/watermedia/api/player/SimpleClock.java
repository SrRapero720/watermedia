package org.watermedia.api.player;

import org.watermedia.WaterMedia;
import org.watermedia.api.util.FloatSupplier;
import org.watermedia.tools.DataTool;

import java.util.function.LongSupplier;

/** A clock the host owns, such as the timeline of an editor: the player only reads it and it takes no orders from the player. */
public final class SimpleClock extends MasterClock {
    private final LongSupplier timeMs;
    private final FloatSupplier speed;

    /** Creates a clock over the media time in milliseconds and its speed, 0 while it is held. */
    public SimpleClock(final LongSupplier timeMs, final FloatSupplier speed) {
        if (timeMs == null || speed == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_SIMPLECLOCK_NULL) + "Failed to create the clock due to null time or speed");
        this.timeMs = timeMs;
        this.speed = speed;
    }

    // PUBLIC API
    @Override
    public long timeMs() { return this.timeMs.getAsLong(); }

    @Override
    public float speed() { return this.speed.getAsFloat(); }
}
