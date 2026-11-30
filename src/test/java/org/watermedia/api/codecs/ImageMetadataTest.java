package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ImageMetadata} invariants: the read-only {@code EMPTY} singleton, empty-collection accessors (never
 * {@code null}), the blank and empty filtering of {@code put()} and the setters, which trim what they keep, and the
 * control and bidi characters the normalized fields drop.
 */
@DisplayName("ImageMetadata")
public class ImageMetadataTest {
    // BUILT FROM CODE POINTS SO THE SOURCE FILE ITSELF CARRIES NO DIRECTION OVERRIDE
    private static final char RLO = (char) 0x202E;
    private static final char PDF = (char) 0x202C;

    @Test
    @DisplayName("EMPTY refuses every change and reports itself empty")
    void emptyIsReadOnly() {
        assertThrows(UnsupportedOperationException.class, () -> ImageMetadata.EMPTY.title("x"), "title");
        assertThrows(UnsupportedOperationException.class, () -> ImageMetadata.EMPTY.author("x"), "author");
        assertThrows(UnsupportedOperationException.class, () -> ImageMetadata.EMPTY.put("k", "v"), "put");
        assertTrue(ImageMetadata.EMPTY.empty(), "EMPTY reports itself empty");
    }

    @Test
    @DisplayName("The collection accessors of new metadata are empty, never null")
    void collectionsAreNeverNull() {
        final ImageMetadata md = new ImageMetadata();
        assertNotNull(md.authors(), "authors");
        assertTrue(md.authors().isEmpty(), "authors");
        assertNotNull(md.comments(), "comments");
        assertTrue(md.comments().isEmpty(), "comments");
        assertNotNull(md.values(), "values");
        assertTrue(md.values().isEmpty(), "values");
        assertTrue(md.empty(), "new metadata is empty");
    }

    @Test
    @DisplayName("The setters and put() drop blank and empty values and trim the ones they keep")
    void blankValuesAreDropped() {
        final ImageMetadata md = new ImageMetadata();
        md.title("  ").author("  ").put("blank", "  ").put("emptyBytes", new byte[0]).put("emptyList", List.of());
        assertNull(md.title(), "a blank title is dropped");
        assertTrue(md.authors().isEmpty(), "a blank author is dropped");
        assertTrue(md.values().isEmpty(), "blank text, empty bytes and an empty list are dropped");
        assertTrue(md.empty(), "only blank and empty values were added, so the metadata stays empty");

        md.title(" Hello ").author("Jane").put("k", "v");
        assertEquals("Hello", md.title(), "the title is stored trimmed");
        assertEquals(List.of("Jane"), md.authors());
        assertEquals("v", md.value("k"));
        assertFalse(md.empty(), "real values make the metadata non-empty");
    }

    @Test
    @DisplayName("Normalized fields drop control characters and bidi overrides but keep tabs and line feeds")
    void controlCharactersAreDropped() {
        // AN ANSI ESCAPE, A CARRIAGE RETURN, A C1 CONTROL AND A RIGHT-TO-LEFT OVERRIDE AROUND REAL TEXT
        final ImageMetadata md = new ImageMetadata()
                .title("\u001B[31mRed\u001B[0m title\r")
                .author(RLO + "evil" + PDF + " name")
                .comment("line one\nline\ttwo\u0085");
        assertEquals("[31mRed[0m title", md.title(), "the escape and carriage return are gone");
        assertEquals(List.of("evil name"), md.authors(), "the bidi override and its pop are gone");
        assertEquals(List.of("line one\nline\ttwo"), md.comments(), "line feeds and tabs stay, the C1 control goes");
        assertNull(new ImageMetadata().title("\u0000\u001B" + RLO).title(), "a value made only of controls is dropped");
        // DIRECTION MARKS (ARABIC LETTER MARK, LRM, RLM) AND THE LINE AND PARAGRAPH SEPARATORS A LOG WOULD BREAK ON
        final String marks = "" + (char) 0x061C + (char) 0x200E + (char) 0x200F + (char) 0x2028 + (char) 0x2029;
        assertEquals("ab", new ImageMetadata().description("a" + marks + "b").description(), "direction marks and separators are gone");
    }
}
