package org.watermedia.bootstrap.app.screen;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.watermedia.api.player.MRL;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.MediaType;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Verifies which thumbnails the MRL selector opens for a row. */
@DisplayName("MRL selector")
public class MRLSelectorScreenTest {
    private static final URI MEDIA = URI.create("https://example.org/media");
    private static final URI PLATFORM = URI.create("https://example.org/own.png");

    // UTILITY
    private static MRL.Source source(final MediaType type, final URI thumbnail) {
        return new MRL.Source(type, thumbnail, null, new HttpHeaders(), Map.of(MediaQuality.UNKNOWN, MEDIA), null, null);
    }

    private static URI generated(final int index) { return URI.create("water://virtual/" + "a".repeat(64) + "-" + index + "-thumbnail"); }

    @Test
    @DisplayName("The ones of the platform go first, then a single generated one, and none beside a picture")
    void order() {
        final MRL.Source first = source(MediaType.AUDIO, generated(0));
        final MRL.Source second = source(MediaType.AUDIO, generated(1));
        final MRL.Source own = source(MediaType.VIDEO, PLATFORM);
        final MRL.Source picture = source(MediaType.IMAGE, null);
        assertEquals(List.of(generated(0)), MRLSelectorScreen.thumbnails(List.of(first, second)), "an album opens one song");
        assertEquals(List.of(PLATFORM, generated(0)), MRLSelectorScreen.thumbnails(List.of(first, second, own)));
        assertEquals(List.of(PLATFORM), MRLSelectorScreen.thumbnails(List.of(first, own, picture)), "a picture shows itself");
        assertEquals(List.of(), MRLSelectorScreen.thumbnails(List.of(picture)));
    }
}
