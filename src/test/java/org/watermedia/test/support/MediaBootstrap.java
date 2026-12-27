package org.watermedia.test.support;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.tools.IOTool;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared client bootstrap, the folder the tests keep between runs and child-JVM probes; required native jobs fail
 * instead of silently skipping missing binaries.
 */
public final class MediaBootstrap {
    /** The one folder the tests keep in the system temporary directory; deleting it only costs the next run a new FFmpeg extraction. */
    public static final Path ROOT = Path.of(System.getProperty("java.io.tmpdir"), "watermedia-test").toAbsolutePath();
    private static final String TMP_PROPERTY = "watermedia.test.tmp"; // HANDS THE FOLDER OF A TEST JVM TO ITS PROBES
    private static final long PROBE_TIMEOUT_MS = 45_000L;
    private static final long KILL_TIMEOUT_MS = 5_000L;
    private static boolean attempted;
    private static boolean ffmpeg;
    private static Throwable failure;
    private static Path tmp;
    private static FileChannel claim; // KEEPS THE LOCK OF THE CLAIMED FOLDER UNTIL THE JVM EXITS

    private MediaBootstrap() {}

    /**
     * Returns the WaterMedia temporary directory of this test JVM: a numbered folder of {@link #ROOT} that keeps its
     * FFmpeg install between runs and starts with an empty media cache, or the folder of the JVM that started this probe.
     */
    public static synchronized Path tmp() {
        if (tmp != null) return tmp;
        final String inherited = System.getProperty(TMP_PROPERTY);
        if (inherited != null) return tmp = Path.of(inherited);
        try {
            // TEST JVMS RUNNING AT ONCE CLAIM ONE NUMBERED FOLDER EACH, SO A RUN ALONE ALWAYS GETS THE FIRST ONE AND ITS FFMPEG
            for (int i = 0; ; i++) {
                final Path folder = Files.createDirectories(ROOT.resolve(Integer.toString(i)));
                final FileChannel channel = FileChannel.open(folder.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                if (channel.tryLock() == null) {
                    channel.close();
                    continue;
                }
                claim = channel;
                // THE CACHE KEYS HOLD LOOPBACK PORTS THAT AN ORIGIN OF ANOTHER RUN CAN GET AGAIN, SO ITS ENTRIES NEVER OUTLIVE A RUN
                IOTool.deleteTree(folder.resolve("cache"));
                return tmp = folder;
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("No test folder could be claimed under " + ROOT, e);
        }
    }

    /** Starts the shared client bootstrap once per test JVM, failing with its cause when it cannot start. */
    public static void client() { ffmpegAvailable(); }

    /** Returns whether the shared client bootstrap loaded FFmpeg; with {@code watermedia.test.requireNatives} a missing FFmpeg fails. */
    public static synchronized boolean ffmpegAvailable() {
        if (!attempted) {
            attempted = true;
            try {
                if (!WaterMedia.loaded()) WaterMedia.start("WMTEST", tmp(), Path.of("").toAbsolutePath(), true);
                ffmpeg = CodecsAPI.ffmpegLoaded();
            } catch (final Exception | LinkageError e) {
                failure = e;
            }
        }
        // EVERY LATER CALLER FAILS WITH THE BOOTSTRAP CAUSE INSTEAD OF A MISLEADING ERROR OF ITS OWN
        if (failure != null) throw new AssertionError("The client bootstrap failed", failure);
        if (!ffmpeg && Boolean.getBoolean("watermedia.test.requireNatives"))
            throw new AssertionError("Required FFmpeg natives did not load");
        return ffmpeg;
    }

    /** Runs a lifecycle scenario in a fresh JVM with isolated files, the {@link #tmp()} of this one, optional client bindings and {@code first} before its class path; every failure carries the probe's log. */
    public static void runProbe(final Class<?> type, final Path directory, final String scenario, final boolean omitBindings, final String... first) throws Exception {
        runProbe(type, directory, scenario, omitBindings, Map.of(), first);
    }

    /** Runs a probe like {@link #runProbe(Class, Path, String, boolean, String...)} with {@code environment} added to the variables of its JVM. */
    public static void runProbe(final Class<?> type, final Path directory, final String scenario, final boolean omitBindings, final Map<String, String> environment,
                                final String... first) throws Exception {
        final String classpath = Stream.concat(Arrays.stream(first), Arrays.stream(System.getProperty("watermedia.test.classpath", System.getProperty("java.class.path"))
                        .split(File.pathSeparator)))
                .filter(path -> !omitBindings || !Path.of(path).getFileName().toString().toLowerCase(Locale.ROOT)
                        .matches("(?:lwjgl|javacpp|javafx|joml).*\\.jar"))
                .map(path -> Path.of(path).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        final Path output = directory.resolve(scenario + ".log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfile.encoding=UTF-8", "-D" + TMP_PROPERTY + "=" + tmp(), "-cp", classpath, type.getName(), scenario)
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(environment);
        final Process process = builder.start();
        final boolean exited;
        try {
            exited = process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } finally {
            // A HUNG PROBE DIES BEFORE ITS LOG IS READ, SO THE LOG IS COMPLETE AND NO LONGER WRITTEN
            if (process.isAlive()) process.destroyForcibly().waitFor(KILL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        // LENIENT DECODING: A STRAY BYTE OUTSIDE UTF-8 MUST NOT HIDE THE LOG
        final String log = new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
        final String probe = type.getSimpleName() + " " + scenario;
        assertTrue(exited, probe + " timed out after " + PROBE_TIMEOUT_MS + " ms:\n" + log);
        assertEquals(0, process.exitValue(), probe + " failed:\n" + log);
        assertTrue(log.contains("PROBE_OK " + scenario), probe + " ended without PROBE_OK:\n" + log);
    }
}
