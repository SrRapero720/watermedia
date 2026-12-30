package org.watermedia;

import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Decoder;
import org.watermedia.api.codecs.Demuxer;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.ImageData;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.Muldex;
import org.watermedia.api.codecs.Muxer;
import org.watermedia.api.codecs.Packet;
import org.watermedia.api.codecs.Resampler;
import org.watermedia.api.codecs.Samples;
import org.watermedia.api.codecs.Transmuxer;
import org.watermedia.api.player.ALEngine;
import org.watermedia.api.player.GFXEngine;
import org.watermedia.api.player.MRL;
import org.watermedia.api.player.MediaPlayer;
import org.watermedia.api.player.PlayerAPI;
import org.watermedia.api.player.SFXEngine;
import org.watermedia.api.player.SFXEngine.SpatialAudio;
import org.watermedia.api.player.ServerMediaPlayer;
import org.watermedia.api.player.SimpleClock;
import org.watermedia.api.player.VKContext;
import org.watermedia.api.util.FloatSupplier;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.api.util.SampleType;
import org.watermedia.api.util.Warning;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Compiled counterparts of the public API guide's integration examples. */
public final class ApiGuideExample {
    private ApiGuideExample() {}

    public static boolean start(final Path temporaryDirectory, final Path workingDirectory) {
        WaterMedia.start("My application", temporaryDirectory, workingDirectory, true);
        return WaterMedia.loaded();
    }

    public static MRL refresh(final MRL mrl) {
        return mrl.reload();
    }

    public static GFXEngine graphics(final String type, final Thread renderThread, final Executor executor,
                                     final VKContext context, final Runnable onFrame) {
        return switch (type) {
            case "GL" -> PlayerAPI.glEngine(renderThread, executor);
            case "VK" -> PlayerAPI.vkEngine(context);
            case "AWT" -> PlayerAPI.awtEngine(onFrame);
            case "JFX" -> PlayerAPI.jfxEngine(onFrame);
            case "HEADLESS" -> PlayerAPI.headlessEngine(false);
            default -> throw new IllegalArgumentException("Unknown graphics engine");
        };
    }

    public static SFXEngine audio(final String type) {
        return switch (type) {
            case "AL" -> PlayerAPI.alEngine();
            case "SPATIAL" -> PlayerAPI.alEngine(true);
            case "JS" -> PlayerAPI.jsEngine();
            default -> throw new IllegalArgumentException("Unknown audio engine");
        };
    }

    public static boolean position(final MediaPlayer player, final double x, final double y, final double z) {
        return player.spatialAudio(new SpatialAudio(x, y, z, 8.0f, 64.0f, 1.0f, false, null));
    }

    // A STEREO PICTURE: THE PRIMARY SINK PLAYS THE LEFT EDGE AND A NEW ONE THE RIGHT EDGE
    public static ALEngine.Sink stereo(final MediaPlayer player, final double leftX, final double rightX, final double y, final double z) {
        final ALEngine.Sink left = player.sinks().get(0);
        left.mix(ALEngine.Mix.LEFT);
        left.spatialAudio(new SpatialAudio(leftX, y, z, 8.0f, 64.0f, 1.0f, false, null));
        final ALEngine.Sink right = player.addSink(ALEngine.Mix.RIGHT);
        right.spatialAudio(new SpatialAudio(rightX, y, z, 8.0f, 64.0f, 1.0f, false, null));
        return right;
    }

    // A DUBBED VIDEO: PREFER THE VIEWER'S LANGUAGE AT THE NEXT START, OR SWITCH TO A LISTED TRACK RIGHT AWAY
    public static boolean dub(final MediaPlayer player, final String language) {
        player.audioLanguage(language);
        for (final MediaPlayer.AudioTrack track: player.audioTracks())
            if (language.equalsIgnoreCase(track.lang())) return player.audioTrack(track);
        return false;
    }

    public static MediaPlayer play(final MRL mrl, final Supplier<GFXEngine> graphics, final Supplier<SFXEngine> audio) {
        if (mrl.status() != MRL.Status.LOADED) throw new IllegalStateException("Media has not loaded");
        final MediaPlayer player = PlayerAPI.player(mrl, 0, graphics, audio);
        if (player == null) throw new IllegalStateException("Source is unavailable or its backend failed");
        try {
            if (!player.start()) throw new IllegalStateException("Player refused to start");
            return player;
        } catch (final RuntimeException | Error failure) {
            player.release();
            throw failure;
        }
    }

    public static void controls(final MediaPlayer player) {
        player.pause(true);
        player.pause(false);
        player.seek(15_000);
        player.volume(50);
        player.mute(true);
        player.speed(1.25f);
        player.repeat(true);
        player.scale(1_280, 720);
    }

    public static ServerMediaPlayer clock(final long durationMs, final Consumer<MediaPlayer.PlayerState> transport) {
        final ServerMediaPlayer clock = PlayerAPI.serverPlayer();
        clock.syncDuration(durationMs);
        clock.start();
        // THE HOST SENDS A SNAPSHOT AGAIN WHENEVER clock.revision() MOVES
        transport.accept(clock.snapshot());
        return clock;
    }

    public static void follow(final MediaPlayer player, final MediaPlayer.PlayerState snapshot) {
        player.tolerance(500L);
        player.sync(snapshot);
    }

    // A TIMELINE THE HOST OWNS DRIVES THE PLAYER, WHICH GOES BACK TO ITS OWN CLOCK WITH NULL
    public static boolean timeline(final MediaPlayer player, final LongSupplier timeMs, final FloatSupplier speed) {
        return player.clock(new SimpleClock(timeMs, speed));
    }

    public static MRL thumbnail(final MRL.Source source) {
        final URI thumbnail = source.thumbnail();
        return thumbnail == null ? null : PlayerAPI.mrl(thumbnail);
    }

    public static ImageData picture(final byte[] encoded, final Path copy) throws IOException {
        final ImageData image = CodecsAPI.decode(encoded, PixelFormat.RGBA);
        CodecsAPI.encode(Muldex.PNG, copy, image);
        return image;
    }

    public static String describe(final Path file) throws IOException {
        final MediaInfo info = CodecsAPI.probe(file);
        final MediaInfo.Track video = info.video();
        final MediaInfo.Track audio = info.audio();
        return CodecsAPI.sniff(file) + " " + info.muldex() + " " + (video == null ? "-" : video.codec()) + " " + (audio == null ? "-" : audio.codec());
    }

    public static void frames(final Path file, final long fromMs, final Consumer<Frame> screen) throws IOException {
        try (final Demuxer demuxer = CodecsAPI.demuxer(file)) {
            demuxer.resample(Resampler.frames(PixelFormat.BGRA, 64, 36));
            demuxer.seek(fromMs);
            for (Frame frame; (frame = demuxer.frame()) != null;) screen.accept(frame);
        }
    }

    public static void sound(final InputStream stream, final Consumer<Samples> speaker) throws IOException {
        try (final Demuxer demuxer = CodecsAPI.demuxer(stream)) {
            demuxer.resample(Resampler.samples(SampleType.S16, 48_000, 2));
            for (Samples samples; (samples = demuxer.samples()) != null;) speaker.accept(samples);
        }
    }

    // THE LOW LEVEL, FOR A HOST WITH A THREAD PER TRACK: THIS ONE READS AND DECODES IN TURNS
    public static long packets(final ByteBuffer source) throws IOException {
        long frames = 0L;
        try (final Demuxer demuxer = CodecsAPI.demuxer(source); final Decoder decoder = demuxer.decoder(demuxer.info().video())) {
            demuxer.select(demuxer.info().video());
            Packet packet;
            do {
                packet = demuxer.packet();
                decoder.packet(packet);
                while (decoder.frame() != null) frames++;
            } while (packet != null);
        }
        return frames;
    }

    public static List<Warning> record(final Path target, final List<ByteBuffer> pictures, final ByteBuffer pcm) throws IOException {
        try (final Muxer muxer = CodecsAPI.muxer(Muldex.WEBM, Encoding.DEFAULT.quality(70), target)) {
            muxer.video(320, 180, 30, Codec.VP9, Codec.VP8);
            muxer.audio(48_000, 2, Codec.OPUS);
            for (final ByteBuffer picture: pictures) muxer.frame(Frame.of(picture, 320, 180, PixelFormat.BGRA));
            muxer.samples(Samples.of(pcm, SampleType.S16, 48_000, 2));
            return muxer.warnings();
        }
    }

    public static boolean convert(final Path source, final Path target) throws IOException {
        try (final Transmuxer transmuxer = CodecsAPI.transmuxer(source, Muldex.MKV, target)) {
            return transmuxer.run();
        }
    }
}
