package org.watermedia.test.support;

import org.watermedia.api.codecs.common.Registry;

import java.util.List;

/** Swaps the formats mods registered, which stay for the whole JVM, for none or the toy ones while it is open, so a test never depends on the ones run before. */
public final class RegisteredFormats implements AutoCloseable {
    private final List<Registry.Format> formats;
    private final List<Registry.Format> before;

    @SuppressWarnings("unchecked")
    private RegisteredFormats(final boolean toy) {
        ToyFormat.register();
        try {
            final var field = Registry.class.getDeclaredField("FORMATS");
            field.setAccessible(true);
            this.formats = (List<Registry.Format>) field.get(null);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError("Failed to reach the registered formats", e);
        }
        this.before = List.copyOf(this.formats);
        this.formats.removeIf(format -> !toy || !format.muldex().name().startsWith("WMTOY"));
    }

    /** Leaves no format registered. */
    public static RegisteredFormats none() { return new RegisteredFormats(false); }

    /** Leaves only the ones of {@link ToyFormat}. */
    public static RegisteredFormats toy() { return new RegisteredFormats(true); }

    /** Puts every format back. */
    @Override
    public void close() {
        this.formats.removeAll(this.before);
        this.formats.addAll(0, this.before);
    }
}
