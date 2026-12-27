package org.watermedia.api.platform.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.watermedia.api.platform.Platform.Quality;
import org.watermedia.api.util.Track;
import org.watermedia.tools.M3UTool;
import org.watermedia.tools.M3UTool.Master;

import java.io.IOException;
import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** Verifies what the platforms take from an HLS playlist: the qualities with a resolution and the audio the master keeps apart, or the playlist itself. */
@DisplayName("Platform HLS ladders")
public class WebRequestsTest {
    private static final URI PLAYLIST = URI.create("https://cdn.test/live/master.m3u8");

    @Test
    @DisplayName("A master gives its variants with a resolution and its separate audio")
    void masterLadder() throws IOException {
        final Master master = assertInstanceOf(Master.class, M3UTool.parse("""
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="en.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,FRAME-RATE=60,AUDIO="a"
                1080p.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=128000,AUDIO="a"
                audio.m3u8
                """, PLAYLIST));
        final WebRequests.Ladder ladder = WebRequests.ladder(PLAYLIST, master);
        assertEquals(List.of(new Quality(PLAYLIST.resolve("1080p.m3u8"), 1920, 1080, 60f)), ladder.qualities());
        assertEquals(List.of(new Track("English", "en", PLAYLIST.resolve("en.m3u8"))), ladder.audioTracks());
    }

    @Test
    @DisplayName("Without a master, or with one that names no resolution, the playlist is the only quality and carries its own sound")
    void playlistItself() throws IOException {
        final WebRequests.Ladder raw = new WebRequests.Ladder(List.of(new Quality(PLAYLIST, 0, 0)), List.of());
        assertEquals(raw, WebRequests.ladder(PLAYLIST, null));
        final Master audio = assertInstanceOf(Master.class, M3UTool.parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\naudio.m3u8\n", PLAYLIST));
        assertEquals(raw, WebRequests.ladder(PLAYLIST, audio));
    }
}
