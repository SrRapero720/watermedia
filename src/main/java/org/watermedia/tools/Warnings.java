package org.watermedia.tools;

import org.apache.logging.log4j.Marker;
import org.watermedia.api.util.Warning;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.watermedia.WaterMedia.LOGGER;

/** The live warnings of one object: each code is listed once while it applies, and any thread may walk the view. */
public final class Warnings {
    private final CopyOnWriteArrayList<Warning> list = new CopyOnWriteArrayList<>();
    private final List<Warning> view = Collections.unmodifiableList(this.list);

    /** Returns the read-only live view. */
    public List<Warning> view() { return this.view; }

    /** Lists and logs a warning unless its code is already there. */
    public synchronized void add(final Marker it, final int code, final String message) {
        for (final Warning warning: this.list) if (warning.code() == code) return;
        this.list.add(new Warning(code, message));
        LOGGER.warn(it, "{}{}", DataTool.warnCode(code), message);
    }

    /** Lists the warnings another object already logged. */
    public synchronized void join(final List<Warning> others) {
        for (final Warning other: others) if (this.list.stream().noneMatch(warning -> warning.code() == other.code())) this.list.add(other);
    }

    /** Drops a warning that no longer applies. */
    public synchronized void remove(final int code) { this.list.removeIf(warning -> warning.code() == code); }

    /** Drops every warning. */
    public synchronized void clear() { this.list.clear(); }
}
