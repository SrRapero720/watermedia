package org.watermedia.api.platform.web;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.watermedia.api.platform.Platform.Quality;
import org.watermedia.api.platform.Platform.Source;
import org.watermedia.api.platform.PlatformException;
import org.watermedia.api.util.MediaType;
import org.watermedia.api.util.Track;
import org.watermedia.tools.JSONTool;

import java.net.URI;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Verifies how {@link YtDlpPlatform} turns yt-dlp's audio formats into a source offline: one audio track per language,
 * the original first by {@code language_preference}, named after the display name YouTube puts in {@code format_note}
 * without its original or dubbed mark; a single best track when no format names its language; and the original
 * language on an audio-only source. The JSON mirrors yt-dlp 2026.10.26 output for a dubbed and a single-language
 * YouTube video. On YouTube the HLS renditions replace the direct audio whenever they carry as many languages and the
 * HLS variants the direct videos of their height (yt-dlp 2026.12.12 output), as YouTube refuses a suspected session
 * everything past the first minute of a direct format.
 */
@DisplayName("yt-dlp audio tracks (offline)")
public class YtDlpPlatformTest {

    // UTILITY

    private static Source extract(final String formats) throws PlatformException { return extract(new YouTubePlatform(), formats); }

    private static Source extract(final YtDlpPlatform platform, final String formats) throws PlatformException {
        final JsonObject info = JSONTool.parse("{\"webpage_url\":\"https://www.youtube.com/watch?v=test\",\"title\":\"Test\",\"formats\":[" + formats + "]}", JsonObject.class);
        return platform.extract(info).sources().get(0);
    }

    // A VIDEO-ONLY FORMAT, SO THE SOURCE IS A VIDEO WHOSE AUDIO COMES FROM THE TRACKS
    private static String video(final String id, final int height) {
        return "{\"format_id\":\"" + id + "\",\"url\":\"https://cdn.test/" + id + "\",\"protocol\":\"https\",\"vcodec\":\"avc1\",\"acodec\":\"none\","
                + "\"width\":" + height * 16 / 9 + ",\"height\":" + height + ",\"http_headers\":{\"User-Agent\":\"yt-dlp\"}}";
    }

    // AN AUDIO-ONLY FORMAT; A NULL language OR preference IS LEFT OUT, A NEGATIVE abr TOO (HLS RENDITIONS REPORT NONE)
    private static String audio(final String id, final String language, final Integer preference, final String note, final double abr) {
        return "{\"format_id\":\"" + id + "\",\"url\":\"https://cdn.test/" + id + "\",\"protocol\":\"https\",\"vcodec\":\"none\",\"acodec\":\"opus\""
                + (language == null ? "" : ",\"language\":\"" + language + "\"")
                + (preference == null ? "" : ",\"language_preference\":" + preference)
                + ",\"format_note\":\"" + note + "\"" + (abr < 0 ? "" : ",\"abr\":" + abr + ",\"tbr\":" + abr) + "}";
    }

    // AN HLS VIDEO-ONLY VARIANT, WHICH yt-dlp LISTS BEFORE THE DIRECT FORMAT OF ITS HEIGHT
    private static String variant(final String id, final int height) {
        return "{\"format_id\":\"" + id + "\",\"url\":\"https://cdn.test/" + id + "\",\"protocol\":\"m3u8_native\",\"vcodec\":\"avc1\",\"acodec\":\"none\","
                + "\"width\":" + height * 16 / 9 + ",\"height\":" + height + ",\"http_headers\":{\"User-Agent\":\"yt-dlp\"}}";
    }

    // AN HLS AUDIO RENDITION AS YOUTUBE'S MANIFEST GIVES IT: NO AUDIO CODEC AND NO BITRATE, 233 THE LOW ONE AND 234 THE HIGH ONE
    private static String rendition(final String id, final String language, final Integer preference, final String note) {
        return "{\"format_id\":\"" + id + "\",\"url\":\"https://cdn.test/" + id + "\",\"protocol\":\"m3u8_native\",\"vcodec\":\"none\",\"quality\":-1,\"abr\":null,\"tbr\":null"
                + (language == null ? "" : ",\"language\":\"" + language + "\"")
                + (preference == null ? "" : ",\"language_preference\":" + preference)
                + ",\"format_note\":\"" + note + "\"}";
    }

    private static URI url(final String id) { return URI.create("https://cdn.test/" + id); }

    // NESTED TYPES

    @Nested
    @DisplayName("Video sources")
    class Video {

        @Test
        @DisplayName("A dubbed video keeps one track per language, the original first, then the default, the others by bitrate and the descriptive last")
        void oneTrackPerLanguage() throws PlatformException {
            final Source source = extract(String.join(",",
                    video("137", 1080), video("136", 720),
                    audio("251-0", "ml", -1, "Malayalam, medium", 122.78),
                    audio("233-3", "es", null, "Español - dubbed", -1),
                    audio("251-8", "es", -1, "Spanish, medium", 128.34),
                    audio("140-9", "es", -1, "Spanish, medium", 129.48),
                    audio("251-30", "en-desc", -10, "English descriptive, medium", 130.0),
                    audio("251-23", "en-US", 10, "English (US) original (default), medium", 125.30),
                    audio("140-23", "en-US", 10, "English (US) original (default), medium", 129.47),
                    audio("251-5", "fr", 5, "French (default), low", 60.0)));
            assertEquals(MediaType.VIDEO, source.type());
            assertEquals(List.of(
                    new Track("English (US)", "en-US", url("140-23")),
                    new Track("French", "fr", url("251-5")),
                    new Track("Spanish", "es", url("140-9")),
                    new Track("Malayalam", "ml", url("251-0")),
                    new Track("English descriptive", "en-desc", url("251-30"))), source.audioTracks());
        }

        @Test
        @DisplayName("Without languages the single best audio stays the only track, unnamed, as a quality note names nothing")
        void singleLanguage() throws PlatformException {
            final Source source = extract(String.join(",",
                    video("137", 1080),
                    audio("233", null, null, "Default, low", -1),
                    audio("140", null, -1, "medium", 129.80),
                    audio("251-drc", null, -1, "medium, DRC", 107.43)));
            assertEquals(List.of(new Track(null, null, url("140"))), source.audioTracks());
        }

        @Test
        @DisplayName("Once formats name their language, one that names none is not a track of its own")
        void unnamedFormatJoinsNoTrack() throws PlatformException {
            final Source source = extract(String.join(",",
                    video("137", 1080),
                    audio("233", null, null, "Default, low", -1),
                    audio("140", "en", -1, "English, medium", 129.80)));
            assertEquals(List.of(new Track("English", "en", url("140"))), source.audioTracks());
        }
    }

    @Nested
    @DisplayName("One format per height")
    class PerHeight {

        // A DIRECT 1080p FORMAT OF THE GIVEN VIDEO CODEC, FRAME RATE, RANGE AND AUDIO CODEC
        private static String format(final String id, final String codec, final int fps, final String range, final String audio) {
            return "{\"format_id\":\"" + id + "\",\"url\":\"https://cdn.test/" + id + "\",\"protocol\":\"https\",\"vcodec\":\"" + codec + "\",\"acodec\":\"" + audio + "\","
                    + "\"width\":1920,\"height\":1080,\"fps\":" + fps + ",\"dynamic_range\":\"" + range + "\"}";
        }

        @ParameterizedTest(name = "{displayName}: {0}")
        @DisplayName("The better format of a height plays")
        @CsvSource({
                "the higher frame rate, avc1.64, 30, SDR, none, vp9, 60, SDR, none, second",
                "never a lower frame rate, avc1.64, 60, SDR, none, avc1.64, 30, SDR, none, first",
                "the later one of a codec, avc1.4d, 30, SDR, none, avc1.64, 30, SDR, none, second",
                "no other codec on a tie, avc1.64, 30, SDR, none, av01.0, 30, SDR, none, first",
                "no HDR on a tie, vp9.0, 30, SDR, none, vp9.2, 30, HDR10, none, first",
                "never a muxed one over a video-only one, avc1.64, 30, SDR, none, avc1.64, 60, SDR, mp4a, first"
        })
        void betterFormat(final String rule, final String codec1, final int fps1, final String range1, final String audio1,
                          final String codec2, final int fps2, final String range2, final String audio2, final String expected) throws PlatformException {
            final Source source = extract(format("first", codec1, fps1, range1, audio1) + "," + format("second", codec2, fps2, range2, audio2));
            assertEquals(List.of(url(expected)), source.qualities().stream().map(Quality::uri).toList(), rule);
        }
    }

    @Nested
    @DisplayName("YouTube HLS renditions")
    class Renditions {

        @Test
        @DisplayName("The high HLS rendition replaces the direct audio, unnamed as \"Default\" names nothing, beside the HLS variant of each height")
        void replaceTheDirectAudio() throws PlatformException {
            final Source source = extract(String.join(",",
                    rendition("233", "en", null, "Default, low"), rendition("234", "en", null, "Default, high"),
                    audio("140", "en", -1, "medium", 129.523), audio("251", "en", -1, "medium", 123.671),
                    variant("232", 720), video("136", 720), variant("270", 1080), video("137", 1080)));
            assertEquals(List.of(new Track(null, "en", url("234"))), source.audioTracks());
            assertEquals(List.of(url("232"), url("270")), source.qualities().stream().map(Quality::uri).toList());
        }

        @Test
        @DisplayName("A direct video stays out when HLS has its height, wherever yt-dlp lists it, and in for a height only it has")
        void hlsVariantOfEachHeight() throws PlatformException {
            final Source source = extract(String.join(",",
                    rendition("234", null, null, "Default, high"),
                    video("160", 144), variant("269", 144), variant("270", 1080), video("137", 1080), video("313", 2160)));
            assertEquals(List.of(url("269"), url("270"), url("313")), source.qualities().stream().map(Quality::uri).toList());
        }

        @Test
        @DisplayName("A dubbed video takes every language from HLS, the original first and each one under the bare name of its language in that language")
        void dubsComeFromHls() throws PlatformException {
            final Source source = extract(String.join(",",
                    rendition("233-1", "bn", null, "bn - dubbed"), rendition("233-2", "de", null, "Deutsch - dubbed"), rendition("233-7", "it", null, "Italiano - dubbed"),
                    rendition("234-1", "bn", null, "bn - dubbed"), rendition("234-2", "de", null, "Deutsch - dubbed"), rendition("234-7", "it", null, "Italiano - dubbed"),
                    rendition("233-23", "en-US", 10, "American English - original (original)"),
                    rendition("234-23", "en-US", 10, "American English - original (original)"),
                    audio("140-12", "bn", -1, "Bangla, medium", 129.48), audio("140-4", "de", -1, "German, medium", 129.48),
                    audio("140-18", "it", -1, "Italian, medium", 129.48), audio("140-23", "en-US", 10, "English (US) original (default), medium", 129.47),
                    variant("270", 1080), video("137", 1080)));
            // YOUTUBE HAS NO NAME FOR SOME DUBS AND SENDS THEIR CODE, WHICH THE JVM NAMES
            final String bangla = Locale.forLanguageTag("bn").getDisplayName(Locale.forLanguageTag("bn"));
            assertNotEquals("bn", bangla, "The test JVM has no name for the language");
            assertEquals(List.of(
                    new Track("American English", "en-US", url("234-23")),
                    new Track(bangla, "bn", url("234-1")),
                    new Track("Deutsch", "de", url("234-2")),
                    new Track("Italiano", "it", url("234-7"))), source.audioTracks());
        }

        @Test
        @DisplayName("Direct dubs stay when the HLS manifest carries fewer languages, so no dub is lost")
        void directDubsStay() throws PlatformException {
            final Source source = extract(String.join(",",
                    rendition("233", null, null, "Default, low"), rendition("234", null, null, "Default, high"),
                    audio("140-9", "es", -1, "Spanish, medium", 129.48),
                    audio("140-23", "en-US", 10, "English (US) original (default), medium", 129.47),
                    variant("270", 1080), video("137", 1080)));
            assertEquals(List.of(
                    new Track("English (US)", "en-US", url("140-23")),
                    new Track("Spanish", "es", url("140-9"))), source.audioTracks());
        }

        @Test
        @DisplayName("An audio-only source plays the high HLS rendition too")
        void audioOnly() throws PlatformException {
            final Source source = extract(String.join(",",
                    rendition("233", null, null, "Default, low"), rendition("234", null, null, "Default, high"),
                    audio("140", null, -1, "medium", 129.523)));
            assertEquals(MediaType.AUDIO, source.type());
            assertEquals(url("234"), source.qualities().get(0).uri());
        }

        @Test
        @DisplayName("Any other yt-dlp site keeps its direct audio, picked by bitrate")
        void otherSitesKeepDirectAudio() throws PlatformException {
            final Source source = extract(new YtDlpPlatform(), String.join(",",
                    rendition("233", "en", null, "Default, low"), rendition("234", "en", null, "Default, high"),
                    audio("140", "en", -1, "medium", 129.523),
                    variant("270", 1080), video("137", 1080)));
            assertEquals(List.of(new Track(null, "en", url("140"))), source.audioTracks());
        }
    }

    @Nested
    @DisplayName("Audio-only sources")
    class AudioOnly {

        @Test
        @DisplayName("An audio-only source plays the original language over a dub with a higher bitrate")
        void originalLanguage() throws PlatformException {
            final Source source = extract(String.join(",",
                    audio("140-9", "es", -1, "Spanish, medium", 140.0),
                    audio("140-23", "en-US", 10, "English (US) original (default), medium", 129.47)));
            assertEquals(MediaType.AUDIO, source.type());
            assertEquals(url("140-23"), source.qualities().get(0).uri());
            assertEquals(List.of(), source.audioTracks());
        }
    }
}
