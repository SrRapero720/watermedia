package org.watermedia.api.util;

/** Supplies a {@code float}, which the JDK has no functional interface for. */
@FunctionalInterface
public interface FloatSupplier {
    /** Returns the value. */
    float getAsFloat();
}
