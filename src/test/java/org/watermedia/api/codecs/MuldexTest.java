package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.codecs.ffmpeg.FFCodecs;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies the {@link Muldex} contract: identity by name, the declared codecs of every constant and what each side offers. */
@DisplayName("Muldex")
public class MuldexTest {
    private static final List<Muldex> ALL = List.of(Muldex.PNG, Muldex.GIF, Muldex.WEBP, Muldex.JPEG, Muldex.NETPBM, Muldex.SVG,
            Muldex.DDS, Muldex.MP4, Muldex.MOV, Muldex.MKV, Muldex.WEBM, Muldex.OGG, Muldex.MP3, Muldex.M4A);

    @Nested
    @DisplayName("Identity")
    class Identity {

        @Test
        @DisplayName("Two formats are equal when their names are, whatever they carry")
        void equalByName() {
            final Muldex one = new Muldex("PRUEBAID", Codec.H264);
            final Muldex two = new Muldex("PRUEBAID", Codec.OPUS, Codec.AAC);
            assertEquals(one, two);
            assertEquals(one.hashCode(), two.hashCode());
            assertNotEquals(one, new Muldex("PRUEBAID2", Codec.H264));
            assertNotEquals(one, null);
        }

        @Test
        @DisplayName("The name is in uppercase")
        void uppercaseName() {
            assertEquals("PRUEBAID", new Muldex("pruebaId", Codec.H264).name());
            assertEquals(new Muldex("PRUEBAID", Codec.H264), new Muldex("pruebaid", Codec.H264));
        }
    }

    @Nested
    @DisplayName("Codecs")
    class Codecs {

        @Test
        @DisplayName("Every constant carries its codecs in order of preference")
        void declaredCodecs() {
            assertEquals(List.of("PNG"), Muldex.PNG.codecs());
            assertEquals(List.of("GIF"), Muldex.GIF.codecs());
            assertEquals(List.of("VP8L", "VP8"), Muldex.WEBP.codecs());
            assertEquals(List.of("JPEG"), Muldex.JPEG.codecs());
            assertEquals(List.of("NETPBM"), Muldex.NETPBM.codecs());
            assertEquals(List.of("SVG"), Muldex.SVG.codecs());
            assertEquals(List.of("BC1", "BC3", "BC7"), Muldex.DDS.codecs());
            assertEquals(List.of("H264", "HEVC", "AV1", "VP9", "AAC", "OPUS", "MP3", "FLAC"), Muldex.MP4.codecs());
            assertEquals(List.of("H264", "HEVC", "PRORES", "AAC", "PCM"), Muldex.MOV.codecs());
            assertEquals(List.of("H264", "HEVC", "AV1", "VP8", "VP9", "PRORES", "AAC", "OPUS", "VORBIS", "MP3", "FLAC", "PCM"), Muldex.MKV.codecs());
            assertEquals(List.of("AV1", "VP9", "VP8", "OPUS", "VORBIS"), Muldex.WEBM.codecs());
            assertEquals(List.of("OPUS", "VORBIS", "FLAC"), Muldex.OGG.codecs());
            assertEquals(List.of("MP3"), Muldex.MP3.codecs());
            assertEquals(List.of("AAC"), Muldex.M4A.codecs());
        }

        @Test
        @DisplayName("The lists cannot be changed, nor through the array they came from")
        void immutable() {
            final String[] names = { Codec.VP8, Codec.OPUS };
            final Muldex muldex = new Muldex("PRUEBAIMM", names);
            names[0] = Codec.H264;
            assertEquals(List.of(Codec.VP8, Codec.OPUS), muldex.codecs());
            assertThrows(UnsupportedOperationException.class, () -> muldex.codecs().add(Codec.AV1));
        }

        @Test
        @DisplayName("Decoders and encoders are the available part of the codecs, in the same order")
        void availableSubset() {
            for (final Muldex muldex: ALL) {
                for (final List<String> side: List.of(muldex.decoders(), muldex.encoders())) {
                    final List<String> expected = new ArrayList<>(muldex.codecs());
                    expected.retainAll(side);
                    assertEquals(expected, side, muldex.name());
                }
            }
        }

        @Test
        @DisplayName("The side a format lacks is empty")
        void missingSide() {
            for (final Muldex muldex: List.of(Muldex.WEBP, Muldex.JPEG, Muldex.NETPBM, Muldex.SVG))
                assertTrue(muldex.encoders().isEmpty(), muldex.name() + " is read only");
            assertTrue(Muldex.DDS.decoders().isEmpty(), "DDS goes to the GPU as it is");
        }

        @Test
        @DisplayName("VORBIS is read but never written")
        void vorbisReadOnly() {
            // ASKED TO THE ENCODERS OF FFMPEG ALONE: ANOTHER TEST REGISTERS AN ENCODER FOR IT, AND THE REGISTRY LIVES AS LONG AS THE JVM
            assertEquals(0, FFCodecs.names(Codec.VORBIS).length);
            for (final Muldex muldex: List.of(Muldex.MKV, Muldex.WEBM, Muldex.OGG)) assertTrue(muldex.codecs().contains(Codec.VORBIS), muldex.name());
        }
    }
}
