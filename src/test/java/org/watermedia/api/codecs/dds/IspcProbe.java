package org.watermedia.api.codecs.dds;

import me.srrapero720.waterconfig.WaterConfig;
import org.watermedia.WaterMedia;
import org.watermedia.WaterMediaConfig;
import org.watermedia.api.codecs.Codec;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.Encoding;
import org.watermedia.api.codecs.Frame;
import org.watermedia.api.codecs.MediaInfo;
import org.watermedia.api.codecs.UnsupportedFormatException;
import org.watermedia.api.util.PixelFormat;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.test.support.MediaBootstrap;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Exercises one load of the ISPC natives per process, since its outcome stays for the life of it. */
public final class IspcProbe {
    private IspcProbe() {}

    public static void main(final String[] arguments) throws Exception {
        final String scenario = arguments[0];
        final Path root = Path.of("").toAbsolutePath();
        if (scenario.equals("no-binaries")) {
            withoutBinaries();
            System.out.println("PROBE_OK " + scenario);
            return;
        }
        WaterConfig.setPath(root.resolve("config"));
        WaterMediaConfig.network.server = WaterMediaConfig.Network.Server.OFF;
        WaterMediaConfig.codecs.ffmpeg.disable = !scenario.equals("early");
        switch (scenario) {
            case "no-ffmpeg" -> {
                WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
                together();
                check(!CodecsAPI.ffmpegLoaded() && System.getProperty("org.bytedeco.javacpp.platform.preloadpath") == null, "FFmpeg stays off and its folder unset");
                encode();
            }
            case "early" -> {
                check(!Ispc.available(), "nothing loads before WaterMedia");
                WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
                final String folder = System.getProperty("org.bytedeco.javacpp.platform.preloadpath");
                check(CodecsAPI.ffmpegLoaded(), "FFmpeg loads after an early question");
                check(Ispc.available(), "ISPC loads next to FFmpeg");
                check(folder.equals(System.getProperty("org.bytedeco.javacpp.platform.preloadpath")), "the folder of FFmpeg is untouched");
                encode();
            }
            case "missing", "corrupt" -> {
                // ONLY THE COPY OF THIS PROBE IS DAMAGED, AFTER ITS INSTALL WAS VERIFIED
                WaterMedia.start("PROBE", root.resolve("temp"), root, true);
                final Path glue = WaterMediaBinaries.pathOf(WaterMediaBinaries.ISPC_ID).resolve(System.mapLibraryName("jniISPC"));
                if (scenario.equals("missing")) Files.delete(glue);
                else Files.writeString(glue, "not a library");
                refused();
            }
            case "failed-install" -> {
                Files.createDirectories(root.resolve("temp"));
                Files.writeString(root.resolve("temp/ispc"), "a file where the folder goes");
                WaterMedia.start("PROBE", root.resolve("temp"), root, true);
                refused();
            }
            default -> throw new IllegalArgumentException("Unknown scenario: " + scenario);
        }
        System.out.println("PROBE_OK " + scenario);
    }

    // UTILITY
    private static void check(final boolean valid, final String what) {
        if (!valid) throw new AssertionError("Expected that " + what);
    }

    private static void refused() {
        check(!Ispc.available() && !Ispc.available(), "a failed load leaves no encoder");
        try {
            new BcEncoder(MediaInfo.Track.video(0, Codec.BC7, 8, 8, 30f), null);
            throw new AssertionError("An encoder opened without its natives");
        } catch (final UnsupportedFormatException expected) {}
    }

    // THE FIRST QUESTION COMES FROM MANY THREADS AT ONCE
    private static void together() throws Exception {
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            final List<Callable<Boolean>> questions = new ArrayList<>();
            for (int i = 0; i < 8; i++) questions.add(Ispc::available);
            for (final Future<Boolean> answer: pool.invokeAll(questions)) check(answer.get(), "every thread sees ISPC loaded");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void encode() throws Exception {
        try (final BcEncoder encoder = new BcEncoder(MediaInfo.Track.video(0, Codec.BC7, 8, 8, 30f), Encoding.DEFAULT)) {
            encoder.frame(Frame.of(ByteBuffer.allocate(256), 8, 8, PixelFormat.BGRA));
            encoder.frame(null);
            check(encoder.packet().data().remaining() == 64, "four blocks come out");
        }
    }

    // THE Binaries CLASSES HIDDEN BEHIND A CLASS LOADER
    private static void withoutBinaries() throws Exception {
        final List<URL> classpath = new ArrayList<>();
        for (final String entry: System.getProperty("java.class.path").split(File.pathSeparator)) classpath.add(Path.of(entry).toAbsolutePath().toUri().toURL());
        try (final URLClassLoader isolated = new URLClassLoader(classpath.toArray(URL[]::new), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("org.watermedia.binaries.")) throw new ClassNotFoundException(name);
                return super.loadClass(name, resolve);
            }

            @Override
            public URL getResource(final String name) { return name.startsWith("org/watermedia/binaries/") ? null : super.getResource(name); }
        }) {
            final Path root = Path.of("").toAbsolutePath();
            Thread.currentThread().setContextClassLoader(isolated); // THE CONFIG READS ITS CLASSES THROUGH IT
            final Class<?> waterMedia = Class.forName(WaterMedia.class.getName(), true, isolated);
            waterMedia.getMethod("start", String.class, Path.class, Path.class, boolean.class).invoke(null, "PROBE", root.resolve("temp"), root, true);
            check((boolean) waterMedia.getMethod("loaded").invoke(null), "WaterMedia loads without Binaries");
            check(!(boolean) Class.forName(Ispc.class.getName(), true, isolated).getMethod("available").invoke(null), "there is no ISPC without Binaries");
        }
    }
}
