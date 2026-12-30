package org.watermedia.test.support;

import org.watermedia.api.codecs.MediaMetadata;

import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What the codecs of 3.0 before their rewrite delivered, kept in {@code src/test/resources/recorded}. A file holds cases:
 * the lines that start with {@code "= "} name one or more, and the ones below are what each of them gave, where
 * {@code "* 3 "} in front of a line repeats it.
 */
public final class Recorded {
    private static final int MAX_TEXT = 160; // LONGER TEXTS AND ARRAYS ARE KEPT AS THEIR SIZE AND HASH

    private final String file;
    private final Map<String, List<String>> cases = new HashMap<>();

    /** Reads one of the recorded files. */
    public Recorded(final String file) {
        this.file = file;
        final List<String> names = new ArrayList<>();
        List<String> body = new ArrayList<>();
        final List<String> lines;
        try { lines = Files.readAllLines(Fixtures.RESOURCES.resolve("recorded").resolve(file), StandardCharsets.UTF_8); }
        catch (final IOException e) { throw new AssertionError("Failed to read the recorded results", e); }
        for (final String line: lines) {
            if (!line.startsWith("= ")) {
                final String[] repeated = line.startsWith("* ") ? line.split(" ", 3) : new String[] { "", "1", line };
                body.addAll(Collections.nCopies(Integer.parseInt(repeated[1]), repeated[2]));
                continue;
            }
            if (!body.isEmpty()) {
                names.clear();
                body = new ArrayList<>();
            }
            names.add(line);
            assertEquals(null, this.cases.put(line.substring(2), body), line + " is twice in " + file);
        }
    }

    /** Returns what a case gave. */
    public List<String> of(final String name) {
        final List<String> lines = this.cases.get(escape(name));
        assertNotNull(lines, () -> name + " was not recorded in " + this.file);
        return lines;
    }

    /** Compares what a case gives with what it gave. */
    public void same(final String name, final List<String> actual) {
        assertEquals(String.join("\n", this.of(name)), String.join("\n", actual), name);
    }

    /** Returns the CRC-32C of a buffer from its position, which stays. */
    public static String hash(final ByteBuffer bytes) {
        final CRC32C crc = new CRC32C();
        crc.update(bytes.duplicate());
        return Long.toHexString(crc.getValue());
    }

    /** Returns the CRC-32C of some lines. */
    public static String hash(final List<String> lines) { return hash(ByteBuffer.wrap(String.join("\n", lines).getBytes(StandardCharsets.UTF_8))); }

    /** Describes an error by its type and message, without the code each site owns nor the words of the XML parser of the JDK, which it translates. */
    public static String outcome(final Throwable error) {
        return escape(error.getClass().getSimpleName() + ": " + error.getMessage().replaceAll("\\(wm_err:\\d+\\) ", "").replaceFirst("(?s)( due to malformed XML).*", "$1"));
    }

    /** Describes metadata, one line per field or value it has. */
    public static List<String> metadata(final MediaMetadata metadata) {
        return metadata(metadata.values(), metadata.title(), metadata.description(), metadata.authors(), metadata.copyright(), metadata.comments(), metadata.creationTime(), metadata.software(), metadata.source());
    }

    /** Describes metadata given its values and its fields, in the order of {@link #metadata(MediaMetadata)}. */
    public static List<String> metadata(final Map<String, Object> values, final Object... fields) {
        final String[] names = { "title", "description", "authors", "copyright", "comments", "creation", "software", "source" };
        final List<String> out = new ArrayList<>();
        for (int i = 0; i < names.length; i++) if (fields[i] != null && !fields[i].equals(List.of())) out.add(names[i] + ": " + text(fields[i]));
        new TreeMap<>(values).forEach((key, value) -> out.add(escape(key) + ": " + text(value)));
        return out;
    }

    // UTILITY
    private static String text(final Object value) {
        final String text = escape(plain(value));
        return text.length() <= MAX_TEXT ? text : text.length() + " characters " + hash(List.of(text));
    }

    // THE TYPE OF A SCALAR COUNTS, AND ARRAYS AND LISTS AT ANY DEPTH SHOW THEIR CONTENT
    private static String plain(final Object value) {
        if (value instanceof final String text) return '"' + text + '"';
        if (value instanceof final Map<?, ?> map) {
            final Map<String, String> out = new TreeMap<>();
            map.forEach((key, entry) -> out.put(String.valueOf(key), plain(entry)));
            return out.toString();
        }
        if (value instanceof final List<?> list) return list.stream().map(Recorded::plain).toList().toString();
        if (value.getClass().isArray()) {
            final String[] out = new String[Array.getLength(value)];
            for (int i = 0; i < out.length; i++) out[i] = String.valueOf(Array.get(value, i));
            return value.getClass().getComponentType().getSimpleName() + Arrays.toString(out);
        }
        return value.getClass().getSimpleName() + " " + value;
    }

    // ONE LINE OF PRINTABLE ASCII
    private static String escape(final String text) {
        final StringBuilder out = new StringBuilder();
        for (final char c: text.toCharArray()) out.append(c >= ' ' && c < 0x7F && c != '\\' ? String.valueOf(c) : String.format("\\%04x", (int) c));
        return out.toString();
    }
}
