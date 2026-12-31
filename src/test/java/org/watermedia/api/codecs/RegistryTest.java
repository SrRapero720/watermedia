package org.watermedia.api.codecs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.watermedia.api.codecs.common.Registry;
import org.watermedia.api.util.MediaType;
import org.watermedia.test.support.RegisteredFormats;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Verifies the registry of codecs and formats through {@link CodecsAPI} and {@link Codec#kind(String)}; no test starts WaterMedia. */
@DisplayName("Registry")
public class RegistryTest {

    @Nested
    @DisplayName("Kind")
    class Kind {

        @Test
        @DisplayName("Known names tell picture from sound")
        void knownNames() {
            for (final String name: List.of(Codec.H264, Codec.HEVC, Codec.AV1, Codec.VP8, Codec.VP9, Codec.PRORES))
                assertEquals(MediaType.VIDEO, Codec.kind(name), name);
            for (final String name: List.of(Codec.OPUS, Codec.VORBIS, Codec.AAC, Codec.MP3, Codec.FLAC, Codec.PCM))
                assertEquals(MediaType.AUDIO, Codec.kind(name), name);
            for (final String name: List.of(Codec.PNG, Codec.GIF, Codec.VP8L, Codec.JPEG, Codec.NETPBM, Codec.SVG, Codec.BC1, Codec.BC3, Codec.BC7))
                assertEquals(MediaType.IMAGE, Codec.kind(name), name);
        }

        @Test
        @DisplayName("Names ignore case and an unknown one is null")
        void caseAndUnknown() {
            assertEquals(MediaType.VIDEO, Codec.kind("h264"));
            assertEquals(MediaType.AUDIO, Codec.kind("Opus"));
            assertNull(Codec.kind("PRUEBA_NOBODY"));
        }
    }

    @Nested
    @DisplayName("Signatures")
    class Signatures {

        @Test
        @DisplayName("A source is asked for as much as the longest signature, and for nothing while no format opens any")
        void longest() {
            try (final RegisteredFormats formats = RegisteredFormats.none()) {
                assertEquals(0, Registry.signature());
                CodecsAPI.register(new Muldex("PRUEBAREG_WRITTEN", Codec.VP8), MediaType.VIDEO, magic("PrBaWritten"), null, GoodMuxer.class);
                assertEquals(0, Registry.signature(), "one that is only written opens nothing");
                CodecsAPI.register(new Muldex("PRUEBAREG_SHORT", Codec.VP8), MediaType.VIDEO, magic("PrBaS"), GoodDemuxer.class, null);
                assertEquals(11, Registry.signature());
            }
        }
    }

    @Nested
    @DisplayName("Codecs")
    class Codecs {

        @Test
        @DisplayName("A registered codec answers its kind, ignoring case")
        void registered() {
            CodecsAPI.register("pruebaReg_a", MediaType.IMAGE, GoodDecoder.class, GoodEncoder.class);
            assertEquals(MediaType.IMAGE, Codec.kind("PRUEBAREG_A"));
            assertEquals(MediaType.IMAGE, Codec.kind("pruebareg_a"));
        }

        @Test
        @DisplayName("One side may be missing, not both")
        void oneSide() {
            CodecsAPI.register("PRUEBAREG_DEC", MediaType.AUDIO, GoodDecoder.class, null);
            CodecsAPI.register("PRUEBAREG_ENC", MediaType.VIDEO, null, GoodEncoder.class);
            assertEquals(MediaType.AUDIO, Codec.kind("PRUEBAREG_DEC"));
            assertEquals(MediaType.VIDEO, Codec.kind("PRUEBAREG_ENC"));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("PRUEBAREG_NONE", MediaType.VIDEO, null, null));
            assertNull(Codec.kind("PRUEBAREG_NONE"));
        }

        @Test
        @DisplayName("A name registered twice is refused, ignoring case")
        void takenName() {
            CodecsAPI.register("PRUEBAREG_TWICE", MediaType.VIDEO, GoodDecoder.class, null);
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("pruebareg_twice", MediaType.AUDIO, GoodDecoder.class, null));
            assertEquals(MediaType.VIDEO, Codec.kind("PRUEBAREG_TWICE"), "the first one stays");
        }

        @Test
        @DisplayName("A class without its public constructor is refused and leaves the name free")
        void constructorCheck() {
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("PRUEBAREG_CTOR", MediaType.VIDEO, BareDecoder.class, null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("PRUEBAREG_CTOR", MediaType.VIDEO, GoodDecoder.class, BareEncoder.class));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("PRUEBAREG_CTOR", MediaType.VIDEO, HiddenDecoder.class, null));
            assertNull(Codec.kind("PRUEBAREG_CTOR"));
            CodecsAPI.register("PRUEBAREG_CTOR", MediaType.VIDEO, GoodDecoder.class, null);
            assertEquals(MediaType.VIDEO, Codec.kind("PRUEBAREG_CTOR"));
        }

        @Test
        @DisplayName("Only IMAGE, VIDEO and AUDIO are kinds of codec")
        void kinds() {
            for (final MediaType kind: List.of(MediaType.SUBTITLES, MediaType.UNKNOWN))
                assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register("PRUEBAREG_KIND", kind, GoodDecoder.class, null), kind.name());
        }
    }

    @Nested
    @DisplayName("Formats")
    class Formats {

        @Test
        @DisplayName("sniff answers the type of a registered magic")
        void sniffed() {
            CodecsAPI.register(new Muldex("PRUEBAREG_CLIP", Codec.VP8), MediaType.VIDEO, magic("PrBaClp1"), GoodDemuxer.class, GoodMuxer.class);
            assertEquals(MediaType.VIDEO, CodecsAPI.sniff(ByteBuffer.wrap(magic("PrBaClp1 and its body"))));
            assertNotEquals(MediaType.VIDEO, CodecsAPI.sniff(ByteBuffer.wrap(magic("PrBaClp"))), "half a magic is not a match");
        }

        @Test
        @DisplayName("An empty magic never answers a sniff")
        void emptyMagic() {
            final ByteBuffer unknown = ByteBuffer.wrap(magic("PrBaNobodyKnowsThis"));
            final MediaType before = CodecsAPI.sniff(unknown.duplicate());
            CodecsAPI.register(new Muldex("PRUEBAREG_FORCED", Codec.VP8), MediaType.AUDIO, new byte[0], GoodDemuxer.class, null);
            assertEquals(before, CodecsAPI.sniff(unknown));
        }

        @Test
        @DisplayName("A taken name is refused, the ones of the constants included")
        void takenName() {
            CodecsAPI.register(new Muldex("PRUEBAREG_FMT", Codec.VP8), MediaType.VIDEO, new byte[0], GoodDemuxer.class, null);
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(new Muldex("pruebareg_fmt", Codec.VP9), MediaType.VIDEO, new byte[0], GoodDemuxer.class, null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(Muldex.PNG, MediaType.IMAGE, new byte[0], GoodDemuxer.class, null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(new Muldex("mp4", Codec.H264), MediaType.VIDEO, new byte[0], GoodDemuxer.class, null));
        }

        @Test
        @DisplayName("A class without its public constructor, or no class at all, is refused")
        void constructorCheck() {
            final Muldex muldex = new Muldex("PRUEBAREG_FCTOR", Codec.VP8);
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(muldex, MediaType.VIDEO, new byte[0], BareDemuxer.class, null));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(muldex, MediaType.VIDEO, new byte[0], GoodDemuxer.class, BareMuxer.class));
            assertThrows(IllegalArgumentException.class, () -> CodecsAPI.register(muldex, MediaType.VIDEO, new byte[0], null, null));
        }

        @Test
        @DisplayName("A registered format offers its available codecs only on the sides it has")
        void sides() {
            CodecsAPI.register("PRUEBAREG_BOTH", MediaType.VIDEO, GoodDecoder.class, GoodEncoder.class);
            CodecsAPI.register("PRUEBAREG_READ", MediaType.VIDEO, GoodDecoder.class, null);
            final Muldex both = new Muldex("PRUEBAREG_S1", "PRUEBAREG_READ", "PRUEBAREG_BOTH");
            final Muldex reads = new Muldex("PRUEBAREG_S2", "PRUEBAREG_READ", "PRUEBAREG_BOTH");
            final Muldex writes = new Muldex("PRUEBAREG_S3", "PRUEBAREG_READ", "PRUEBAREG_BOTH");
            CodecsAPI.register(both, MediaType.VIDEO, new byte[0], GoodDemuxer.class, GoodMuxer.class);
            CodecsAPI.register(reads, MediaType.VIDEO, new byte[0], GoodDemuxer.class, null);
            CodecsAPI.register(writes, MediaType.VIDEO, new byte[0], null, GoodMuxer.class);
            assertEquals(List.of("PRUEBAREG_READ", "PRUEBAREG_BOTH"), both.decoders());
            assertEquals(List.of("PRUEBAREG_BOTH"), both.encoders());
            assertEquals(List.of("PRUEBAREG_READ", "PRUEBAREG_BOTH"), reads.decoders());
            assertEquals(List.of(), reads.encoders());
            assertEquals(List.of(), writes.decoders());
            assertEquals(List.of("PRUEBAREG_BOTH"), writes.encoders());
        }
    }

    // UTILITY
    private static byte[] magic(final String text) { return text.getBytes(StandardCharsets.US_ASCII); }

    // FAKES
    public static class GoodDecoder extends Decoder {
        public GoodDecoder(final MediaInfo.Track track) { super(track); }
        @Override public void packet(final Packet packet) { if (packet != null) packet.close(); }
        @Override public void flush() {}
        @Override public void close() {}
    }

    public static final class BareDecoder extends GoodDecoder {
        public BareDecoder() { super(null); }
    }

    public static final class HiddenDecoder extends GoodDecoder {
        HiddenDecoder(final MediaInfo.Track track) { super(track); }
    }

    public static class GoodEncoder extends Encoder {
        public GoodEncoder(final MediaInfo.Track track, final Encoding encoding) { super(track, encoding); }
        @Override public Packet packet() { return null; }
        @Override public void close() {}
    }

    public static final class BareEncoder extends GoodEncoder {
        public BareEncoder(final MediaInfo.Track track) { super(track, Encoding.DEFAULT); }
    }

    public static class GoodDemuxer extends Demuxer {
        public GoodDemuxer(final ByteBuffer source) {}
        @Override public MediaInfo info() { return new MediaInfo(Muldex.WEBM, 0L, List.of(), MediaMetadata.EMPTY); }
        @Override protected Packet read() { return null; }
        @Override protected boolean move(final long timeMs) { return false; }
    }

    public static final class BareDemuxer extends GoodDemuxer {
        public BareDemuxer() { super(null); }
    }

    public static class GoodMuxer extends Muxer {
        public GoodMuxer(final OutputStream target, final Encoding encoding) { super(Muldex.WEBM, encoding); }
        @Override protected void write(final int index, final Packet packet) {}
        @Override protected void finish() {}
        @Override protected void discard() {}
    }

    public static final class BareMuxer extends GoodMuxer {
        public BareMuxer(final OutputStream target) { super(target, Encoding.DEFAULT); }
    }
}
