package org.watermedia;

import org.bytedeco.javacpp.Loader;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.platform.PlatformAPI;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.tools.FFTool;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Exercises the client and server load without the optional Binaries module, behind a class loader that hides it. */
public final class WithoutBinariesProbe {
    private WithoutBinariesProbe() {}

    public static void main(final String[] arguments) throws Exception {
        if (arguments.length != 1 || !("server-no-binaries".equals(arguments[0]) || "client-no-binaries".equals(arguments[0]) || "client-custom-set".equals(arguments[0])))
            throw new IllegalArgumentException("Unknown bootstrap scenario");
        final boolean client = arguments[0].startsWith("client");
        // A COMPLETE NATIVE SET OF codecs.ffmpeg.customPath IS THE ONLY FFMPEG A CLIENT WITHOUT BINARIES CAN LOAD
        final Path set = "client-custom-set".equals(arguments[0]) ? MediaBootstrap.tmp().resolve(BootstrapProbe.CUSTOM).resolve("complete").toAbsolutePath().normalize() : null;
        final var classpath = new ArrayList<URL>();
        for (final String entry: System.getProperty("java.class.path").split(File.pathSeparator))
            classpath.add(Path.of(entry).toAbsolutePath().toUri().toURL());
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (final URLClassLoader isolated = new URLClassLoader(classpath.toArray(URL[]::new), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("org.watermedia.binaries.")) throw new ClassNotFoundException(name);
                return super.loadClass(name, resolve);
            }
            @Override
            public URL getResource(final String name) {
                return name.startsWith("org/watermedia/binaries/") ? null : super.getResource(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(isolated);
            try {
                Class.forName("org.watermedia.binaries.WaterMediaBinaries", false, isolated);
                throw new AssertionError("Binaries remained visible to the isolated server");
            } catch (final ClassNotFoundException expected) {}
            final Class<?> config = Class.forName(WaterMediaConfig.class.getName(), true, isolated);
            final Object network = config.getField("network").get(null);
            // OFF IS THE FIRST CONSTANT OF THE ISOLATED Server ENUM
            final Object[] servers = Class.forName(WaterMediaConfig.Network.Server.class.getName(), true, isolated).getEnumConstants();
            network.getClass().getField("server").set(network, servers[0]);
            if (set != null) {
                final Object settings = config.getField("codecs").get(null);
                final Object ffmpeg = settings.getClass().getField("ffmpeg").get(settings);
                ffmpeg.getClass().getField("customPath").set(ffmpeg, set);
            }
            final Class<?> waterMedia = Class.forName(WaterMedia.class.getName(), true, isolated);
            final Path root = Path.of("").toAbsolutePath();
            waterMedia.getMethod("start", String.class, Path.class, Path.class, boolean.class)
                    .invoke(null, "WITHOUT_BINARIES", root.resolve("temp"), root, client);
            if (!(boolean) waterMedia.getMethod("loaded").invoke(null)) throw new AssertionError("Startup failed without binaries");
            // THE MISSING MODULE IS NEVER CREATED: BOTH SIDES WALK THE OTHER FOUR
            final int steps = (int) waterMedia.getMethod("steps").invoke(null);
            if (steps != 4 || (int) waterMedia.getMethod("step").invoke(null) != steps)
                throw new AssertionError("Module count did not match the installed set: " + steps);
            // THE PLATFORM REGISTRY MUST ENLIST WITHOUT LINKING THE yt-dlp HANDLERS
            final Class<?> platforms = Class.forName(PlatformAPI.class.getName(), true, isolated);
            if (((List<?>) platforms.getMethod("platforms").invoke(null)).isEmpty())
                throw new AssertionError("Built-in platforms were not enlisted without binaries");
            if (set != null) {
                final Class<?> codecs = Class.forName(CodecsAPI.class.getName(), true, isolated);
                if (!(boolean) codecs.getMethod("ffmpegLoaded").invoke(null)) throw new AssertionError("The complete native set did not load without binaries");
                if ((boolean) Class.forName(FFTool.class.getName(), true, isolated).getMethod("bundled").invoke(null))
                    throw new AssertionError("A custom native set was recorded as bundled");
                // EVERY LIBRARY AND JNI BINDING THE ISOLATED JAVACPP LOADED CAME FROM THE SET
                int found = 0;
                for (final Map.Entry<?, ?> file: ((Map<?, ?>) Class.forName(Loader.class.getName(), true, isolated).getMethod("getLoadedLibraries").invoke(null)).entrySet()) {
                    final String key = file.getKey().toString();
                    if (!key.startsWith("av") && !key.startsWith("sw") && !key.startsWith("jni")) continue;
                    final Path parent = Path.of(file.getValue().toString()).toAbsolutePath().getParent().normalize();
                    if (!parent.equals(set)) throw new AssertionError(key + " loaded from " + parent + " instead of the native set " + set);
                    found++;
                }
                if (found != 12) throw new AssertionError("The native set loaded " + found + " of its 12 libraries and bindings");
            } else if (client) {
                final Class<?> codecs = Class.forName(CodecsAPI.class.getName(), true, isolated);
                if ((boolean) codecs.getMethod("ffmpegLoaded").invoke(null) || (boolean) codecs.getMethod("ffmpegError").invoke(null))
                    throw new AssertionError("Absent binaries must disable video without a native initialization error");
                final ByteBuffer image = ByteBuffer.wrap("P6\n1 1\n255\nABC".getBytes(StandardCharsets.US_ASCII));
                final Object reader = codecs.getMethod("reader", ByteBuffer.class).invoke(null, image);
                try (final AutoCloseable closeable = (AutoCloseable) reader) {
                    final Object decoded = reader.getClass().getMethod("readAll").invoke(reader);
                    if ((int) decoded.getClass().getMethod("width").invoke(decoded) != 1)
                        throw new AssertionError("Image decoding failed without binaries");
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
        System.out.println("PROBE_OK " + arguments[0]);
    }
}
