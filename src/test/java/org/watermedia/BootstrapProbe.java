package org.watermedia;

import me.srrapero720.waterconfig.WaterConfig;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.bytedeco.javacpp.Loader;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.codecs.TLSLifecycleProbe;
import org.watermedia.api.codecs.decoders.FFDecoder;
import org.watermedia.api.network.NetworkAPI;
import org.watermedia.api.player.MRL;
import org.watermedia.api.player.PlayerAPI;
import org.watermedia.api.player.ServerMediaPlayer;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.Origin;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.tools.FFTool;
import org.watermedia.tools.IOTool;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;

import static org.watermedia.natives.ffmpeg.global.avutil.LIBAVUTIL_VERSION_MAJOR;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_free;

/** Exercises one WaterMedia load per process: the load is final, so every scenario gets its own JVM. */
public final class BootstrapProbe {
    /** Folder of the kept test folder whose subfolders link the bundled natives as one kind of custom build each. */
    public static final String CUSTOM = "custom";
    /** Environment variable naming a folder with a stock FFmpeg build, the only way to reach natives without the WaterMedia patches. */
    public static final String CUSTOM_STOCK = "WATERMEDIA_TEST_CUSTOM_FFMPEG";
    private static final String[] LIBRARIES = { "avutil", "swresample", "avcodec", "avformat", "swscale", "avfilter" };

    private BootstrapProbe() {}

    // INTERNAL API
    public static void main(final String[] arguments) throws Exception {
        final String scenario = arguments[0];
        final Path root = Path.of("").toAbsolutePath();
        WaterConfig.setPath(root.resolve("config"));
        WaterMediaConfig.network.server = WaterMediaConfig.Network.Server.OFF;
        WaterMediaConfig.network.timeout = 1_000;
        WaterMediaConfig.codecs.ffmpeg.disable = !scenario.startsWith("native") && !scenario.startsWith("tls") && !scenario.startsWith("custom");
        switch (scenario) {
            case "tls" -> TLSLifecycleProbe.run(root, false);
            case "tls-empty" -> TLSLifecycleProbe.run(root, true);
            case "custom" -> custom(root, custom("libraries"), "macos".equals(IOTool.os()) ? "on macOS" : null);
            case "custom-complete" -> customComplete(root, custom("complete"));
            case "custom-incomplete" -> custom(root, custom("incomplete"), "due to missing");
            case "custom-bindings" -> custom(root, custom("partial"), "due to partial JNI bindings");
            case "custom-broken" -> customBroken(root, custom("broken"));
            case "custom-stock" -> customStock(root, Path.of(System.getenv(CUSTOM_STOCK)));
            case "native-failure" -> nativeFailure(root);
            case "native-libva" -> nativeLibva(root);
            case "native-foreign-javacpp" -> foreignJavaCPP(root);
            case "native-other-ffmpeg" -> otherFFmpeg(root);
            case "optional-failure" -> optionalFailure(root);
            case "server" -> server(root);
            case "native" -> nativeLoad(root);
            case "client" -> client(root);
            case "config" -> config(root);
            default -> throw new IllegalArgumentException("Unknown scenario: " + scenario);
        }
        System.out.println("PROBE_OK " + scenario);
    }

    // UTILITY
    // AN INSTALLED BINARIES MODULE THAT CANNOT PROVISION ITS NATIVES ENDS THE LOAD BEFORE THE MODULES BEHIND IT
    private static void nativeFailure(final Path root) throws Exception {
        // A FILE WHERE THE INSTALL DIRECTORY MUST GO MAKES THE FFMPEG INSTALL FAIL
        Files.createDirectories(root.resolve("temp"));
        Files.writeString(root.resolve("temp/ffmpeg"), "untrusted native base");
        try {
            WaterMedia.start("PROBE", root.resolve("temp"), root, true);
            throw new AssertionError("Startup accepted a failed installed binaries module");
        } catch (final IllegalStateException expected) {
            if (WaterMedia.loaded() || WaterMedia.loading() != null || expected.getCause() == null
                    || !expected.getMessage().contains(WaterMediaBinaries.class.getSimpleName()))
                throw new AssertionError("The failure did not name the binaries module with its cause", expected);
            if (WaterMedia.step() != 1 || WaterMedia.steps() != 5)
                throw new AssertionError("Progress did not stop at the failed module: " + WaterMedia.step() + "/" + WaterMedia.steps());
        }
        if (WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID) != null) throw new AssertionError("Failed installation published a native path");
        if (NetworkAPI.serverEnabled()) throw new AssertionError("A network module that never started reported the file server up");
        try {
            PlayerAPI.mrl("https://example.invalid/clip.mp4");
            throw new AssertionError("A failed load resolved media");
        } catch (final IllegalStateException expected) {}
        requireFinal(root);
    }

    // A PART A MODULE CAN LIVE WITHOUT FAILS, THE MODULE LOGS IT AND THE LOAD STILL COMPLETES
    private static void optionalFailure(final Path root) throws Exception {
        // A FILE WHERE THE INSTALL DIRECTORY MUST GO MAKES THE ISPC INSTALL FAIL (A BUILD WITHOUT ITS NATIVES HAS NOTHING TO INSTALL)
        Files.createDirectories(root.resolve("temp"));
        Files.writeString(root.resolve("temp/ispc"), "untrusted native base");
        // THE FILE SERVER BINDS THE LOOPBACK ADDRESS; A WILDCARD SOCKET WOULD NOT CONFLICT WITH IT ON EVERY OS
        try (final ServerSocket occupied = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            WaterMediaConfig.network.server = WaterMediaConfig.Network.Server.ALWAYS;
            WaterMediaConfig.network.serverPort = occupied.getLocalPort();
            WaterMedia.start("PROBE", root.resolve("temp"), root, true);
        }
        if (!WaterMedia.loaded() || WaterMedia.loading() != null || WaterMedia.step() != WaterMedia.steps())
            throw new AssertionError("An occupied port did not leave the load complete: " + WaterMedia.step() + "/" + WaterMedia.steps());
        if (WaterMediaBinaries.pathOf(WaterMediaBinaries.ISPC_ID) != null) throw new AssertionError("A failed ISPC install published a native path");
        // THE REST OF THE MODULE WORKS: AN UPLOAD IS ACCEPTED WITHOUT AN ILLEGAL STATE AND FAILS ON ITS OWN
        // (ServiceLifecycleProbe CHECKS THE MESSAGE A MISCONFIGURED REMOTE FAILS IT WITH)
        WaterMediaConfig.network.remoteUrl = "remote.invalid/upload";
        final NetworkAPI.UploadStatus upload = NetworkAPI.upload(Files.writeString(root.resolve("upload.bin"), "payload").toFile());
        if (!PlayerWait.awaitCondition(upload::failed, 5_000) || upload.completed()) throw new AssertionError("The misconfigured upload did not fail");
        requireFinal(root);
    }

    // A DEDICATED SERVER WALKS EVERY MODULE, BUT THE CLIENT ONES DECIDE BY THEMSELVES TO DO NOTHING THERE
    private static void server(final Path root) {
        WaterMedia.start("PROBE", root.resolve("temp"), root, false);
        if (!WaterMedia.loaded() || WaterMedia.steps() != 5 || WaterMedia.step() != 5)
            throw new AssertionError("The server did not walk every module: " + WaterMedia.step() + "/" + WaterMedia.steps());
        for (final String id: new String[] { WaterMediaBinaries.FFMPEG_ID, WaterMediaBinaries.ISPC_ID, WaterMediaBinaries.YTDLP_ID, WaterMediaBinaries.BOTGUARD_ID })
            if (WaterMediaBinaries.pathOf(id) != null) throw new AssertionError("Server initialized the native path of " + id);
        if (Files.exists(root.resolve("temp/ffmpeg")) || Files.exists(root.resolve("temp/ispc"))) throw new AssertionError("Server extracted client natives");
        try {
            PlayerAPI.mrl("https://example.invalid/clip.mp4");
            throw new AssertionError("A server resolved media");
        } catch (final IllegalStateException expected) {}
        // THE SYNC CLOCK IS THE ONE PLAYER A SERVER HOSTS
        final ServerMediaPlayer player = PlayerAPI.serverPlayer();
        player.release();
        requireFinal(root);
    }

    // THE BUNDLED FFMPEG AND THE ISPC NATIVES OF A BUILD THAT HAS THEM INSTALL INTO THE FOLDER OF THEIR VERSION, DATED BY THIS START, AND
    // THE EXECUTABLES GET THEIR CACHE PATHS
    private static void nativeLoad(final Path root) {
        final Path tmp = MediaBootstrap.tmp();
        WaterMedia.start("PROBE", tmp, root, true);
        if (!WaterMedia.loaded() || !CodecsAPI.ffmpegLoaded() || CodecsAPI.ffmpegError()) throw new AssertionError("Required FFmpeg did not load");
        final Path installed = WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID);
        if (installed == null || !tmp.resolve("ffmpeg").equals(installed.getParent()) || !Files.isRegularFile(installed.resolve("usage.date")))
            throw new AssertionError("Native module did not publish its dated installation: " + installed);
        final Path ispc = WaterMediaBinaries.pathOf(WaterMediaBinaries.ISPC_ID);
        if (WaterMediaBinaries.class.getResource("/META-INF/ispc-" + IOTool.platformClassifier() + ".properties") == null) {
            if (ispc != null) throw new AssertionError("A build without ISPC natives published " + ispc);
        } else if (ispc == null || !tmp.resolve("ispc").equals(ispc.getParent()) || !Files.isRegularFile(ispc.resolve("usage.date")))
            throw new AssertionError("Native module did not publish its dated ISPC installation: " + ispc);
        if (!tmp.resolve("yt-dlp").equals(WaterMediaBinaries.pathOf(WaterMediaBinaries.YTDLP_ID)))
            throw new AssertionError("Executable paths were not published");
        requireFinal(root);
    }

    // THE GPU DRIVERS OF LINUX ONLY LOAD IN THE LIBVA OF THE SYSTEM: ITS LIBVA AND LIBDRM ARE THE ONLY ONES IN THE PROCESS, AND THE BUNDLED
    // COPIES THE ONLY ONES WHERE IT LACKS ANY OF THEM
    private static void nativeLibva(final Path root) throws IOException {
        WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
        if (!CodecsAPI.ffmpegLoaded()) throw new AssertionError("Required FFmpeg did not load");
        final Path installed = WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID).toRealPath();
        // ldd ASKS THE LINKER THAT LOADS LIBAVUTIL WHETHER THE SYSTEM HAS EVERYTHING IT NEEDS
        final Process linker = new ProcessBuilder("ldd", installed.resolve("libavutil.so." + LIBAVUTIL_VERSION_MAJOR).toString()).redirectErrorStream(true).start();
        final boolean system = !new String(linker.getInputStream().readAllBytes(), StandardCharsets.UTF_8).contains("not found");
        final TreeSet<Path> loaded = new TreeSet<>();
        for (final String line: Files.readAllLines(Path.of("/proc/self/maps")))
            if (line.matches(".*/lib(?:va|va-drm|drm)\\.so\\S*")) loaded.add(Path.of(line.substring(line.indexOf('/'))));
        if (loaded.size() != 3) throw new AssertionError("The process holds more or less than one libva, one libva-drm and one libdrm: " + loaded);
        for (final Path file: loaded)
            if (file.startsWith(installed) == system) throw new AssertionError("The system " + (system ? "has" : "lacks") + " its own libva and libdrm, yet the process holds " + loaded);
        requireFinal(root);
    }

    // DISABLED FFMPEG PUBLISHES NO NATIVE STATE, AND A CANCELLED WAIT NEVER CANCELS THE LOAD BEHIND IT
    private static void client(final Path root) throws Exception {
        WaterMedia.start("PROBE", root.resolve("temp"), root, true);
        if (!WaterMedia.loaded() || WaterMedia.steps() != 5 || WaterMedia.step() != 5)
            throw new AssertionError("The client did not walk every module: " + WaterMedia.step() + "/" + WaterMedia.steps());
        if (CodecsAPI.ffmpegLoaded() || CodecsAPI.ffmpegError() || CodecsAPI.vulkanDecode()) throw new AssertionError("Disabled FFmpeg published native state");
        if (Files.exists(root.resolve("temp/ffmpeg"))) throw new AssertionError("Disabled FFmpeg was extracted");
        if (!root.resolve("temp/yt-dlp").equals(WaterMediaBinaries.pathOf(WaterMediaBinaries.YTDLP_ID)))
            throw new AssertionError("Executable paths were not published");
        // THE ORIGIN ANSWERS ONLY AFTER THE INTERRUPTED WAIT GAVE UP, SO THE LOAD MUST OUTLIVE THAT WAIT AND STILL SUCCEED
        WaterMediaConfig.network.timeout = 5_000;
        try (final Origin origin = Origin.of(new byte[] { 1, 2, 3 }, "image/png")) {
            origin.hold();
            final URI slow = origin.uri(".png");
            final MRL previous = PlayerAPI.mrl(slow);
            if (!origin.awaitEntered(5_000L)) throw new AssertionError("Request never started");
            Thread.currentThread().interrupt();
            try {
                if (previous.await(10_000) || !Thread.currentThread().isInterrupted())
                    throw new AssertionError("MRL wait ignored cancellation");
            } finally {
                Thread.interrupted();
            }
            if (PlayerAPI.mrl(slow) != previous) throw new AssertionError("The cached MRL was replaced");
            origin.release();
            if (!previous.await(10_000) || previous.status() != MRL.Status.LOADED) throw new AssertionError("The interrupted wait cancelled the load: " + previous.status());
        }
        requireFinal(root);
    }

    // THE HOST OWNS THE WATERCONFIG FOLDER, AS THE APP DOES WITH ITS HOME: THE LOAD WRITES THERE AND NEVER MOVES IT TO THE cwd IT GETS
    private static void config(final Path root) {
        final Path folder = root.resolve("instance/config");
        WaterConfig.setPath(folder);
        WaterMedia.start("PROBE", root.resolve("temp"), root.resolve("data"), false);
        if (!WaterMedia.loaded()) throw new AssertionError("The load did not complete");
        if (!Files.isRegularFile(folder.resolve("watermedia.toml"))) throw new AssertionError("The config did not go to the folder the host set");
        if (Files.exists(root.resolve("config")) || Files.exists(root.resolve("data/config"))) throw new AssertionError("The config was written outside the folder the host set");
        requireFinal(root);
    }

    // THE SUBFOLDER OF THE KEPT TEST FOLDER WHERE BootstrapProcessTest LINKED ONE KIND OF CUSTOM BUILD
    private static Path custom(final String kind) {
        return MediaBootstrap.tmp().resolve(CUSTOM).resolve(kind).toAbsolutePath().normalize();
    }

    // THE CLASS PATH STARTS WITH THE OLDER JAVACPP OF ANOTHER MOD: AN ERROR NAMES ITS JAR, THERE IS NO VIDEO AND THE LOAD GOES ON
    private static void foreignJavaCPP(final Path root) {
        final String jar = Path.of(System.getProperty("java.class.path").split(File.pathSeparator)[0]).getFileName().toString();
        boolean named = false;
        try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
            WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
            for (final LogEvent event: capture.events()) {
                final String cause = event.getThrown() == null ? "" : String.valueOf(event.getThrown().getMessage());
                named |= event.getLevel() == Level.ERROR && cause.startsWith("(wm_err:4021) ") && cause.contains(jar);
            }
        }
        if (!named) throw new AssertionError("No error named " + jar);
        if (CodecsAPI.ffmpegLoaded() || !CodecsAPI.ffmpegError()) throw new AssertionError("FFmpeg started on the JavaCPP of another mod");
        requireFinal(root);
    }

    // ANOTHER MOD LOADED ITS OWN FFMPEG THROUGH THE SAME JAVACPP, WHICH LISTS BOTH: OURS STILL LOADS AND COUNTS AS BUNDLED
    private static void otherFFmpeg(final Path root) throws Exception {
        final Field loaded = Loader.class.getDeclaredField("loadedLibraries");
        loaded.setAccessible(true);
        @SuppressWarnings("unchecked") final Map<String, String> libraries = (Map<String, String>) loaded.get(null);
        for (final String name: LIBRARIES) {
            libraries.put(name + "-1", root.resolve(name + "-1.dll").toString());
            libraries.put(name + "@.1", root.resolve("lib" + name + ".so.1").toString());
            libraries.put("jni" + name, root.resolve("jni" + name + ".dll").toString());
        }
        WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
        if (!CodecsAPI.ffmpegLoaded() || !FFTool.bundled()) throw new AssertionError("The FFmpeg of another mod was taken for ours");
        requireFinal(root);
    }

    // BARE LIBRARIES LOAD INSTEAD OF THE BUNDLED ONES UNDER THE BUNDLED BINDINGS (refusal NULL); AN UNUSABLE FOLDER IS NAMED IN A
    // WARNING WITH ITS refusal AND THE BUNDLED BUILD LOADS
    private static void custom(final Path root, final Path folder, final String refusal) {
        WaterMediaConfig.codecs.ffmpeg.customPath = folder;
        final List<LogEvent> startup;
        try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
            WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
            startup = capture.events();
        }
        if (!CodecsAPI.ffmpegLoaded()) throw new AssertionError("FFmpeg did not load");
        final boolean used = refusal == null;
        final Path installed = WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID).toAbsolutePath().normalize();
        requireOrigins(used ? folder : installed, installed);
        if (FFTool.bundled() == used) throw new AssertionError("The natives were recorded as " + (used ? "bundled" : "custom"));
        if (!used) {
            boolean warned = false;
            for (final LogEvent event: startup) {
                final String text = event.getMessage().getFormattedMessage();
                warned |= event.getLevel() == Level.WARN && text.startsWith("Ignoring codecs.ffmpeg.customPath") && text.contains(refusal);
            }
            if (!warned) throw new AssertionError("No warning named why the custom folder was ignored: " + refusal);
        }
        requireFinal(root);
    }

    // A COMPLETE NATIVE SET (EVERY LIBRARY AND EVERY JNI BINDING) LOADS ALONE: JAVACPP NEVER LOOKS INTO THE BINARIES
    private static void customComplete(final Path root, final Path folder) {
        WaterMediaConfig.codecs.ffmpeg.customPath = folder;
        WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
        if (!CodecsAPI.ffmpegLoaded()) throw new AssertionError("The complete native set did not load");
        requireOrigins(folder, folder);
        if (FFTool.bundled()) throw new AssertionError("A custom native set was recorded as bundled");
        if (!folder.toString().equals(System.getProperty("org.bytedeco.javacpp.platform.preloadpath")))
            throw new AssertionError("The complete set shared the preload path: " + System.getProperty("org.bytedeco.javacpp.platform.preloadpath"));
        requireFinal(root);
    }

    // A LIBRARY OF THE FOLDER THAT FAILS TO LOAD MAKES JAVACPP TAKE THE BUNDLED ONE: TWO BUILDS NEVER RUN TOGETHER, FFMPEG STAYS OFF
    private static void customBroken(final Path root, final Path folder) {
        if ("macos".equals(IOTool.os())) {
            custom(root, folder, "on macOS");
            return;
        }
        WaterMediaConfig.codecs.ffmpeg.customPath = folder;
        final List<LogEvent> startup;
        try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
            WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
            startup = capture.events();
        }
        if (CodecsAPI.ffmpegLoaded() || !CodecsAPI.ffmpegError()) throw new AssertionError("FFmpeg started with libraries of two builds");
        boolean mixed = false;
        for (final LogEvent event: startup) {
            final String text = event.getMessage().getFormattedMessage() + (event.getThrown() == null ? "" : event.getThrown().getMessage());
            mixed |= text.startsWith("(wm_err:4020) Failed to load FFMPEG") && text.contains("(wm_err:4022) Failed to start FFMPEG due to libraries from different folders");
        }
        if (!mixed) throw new AssertionError("FFmpeg failed for another reason than the libraries of two builds");
        if (!WaterMedia.loaded()) throw new AssertionError("The native failure ended the load");
        requireFinal(root);
    }

    // A STOCK BUILD (NO WATERMEDIA PATCHES) LOADS: ITS OWN TLS VERIFIES NESTED CONNECTIONS AND CREDENTIAL HEADERS NEVER REACH IT
    private static void customStock(final Path root, final Path folder) {
        WaterMediaConfig.codecs.ffmpeg.customPath = folder;
        WaterMedia.start("PROBE", MediaBootstrap.tmp(), root, true);
        if (!CodecsAPI.ffmpegLoaded()) throw new AssertionError("The stock FFmpeg did not load");
        requireOrigins(folder.toAbsolutePath().normalize(), WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID).toAbsolutePath().normalize());
        if (FFTool.bundled() || FFTool.patched()) throw new AssertionError("A stock build was recorded as bundled or patched");
        final URI input = URI.create("https://example.org/live.m3u8");
        final AVDictionary plain = new AVDictionary();
        final AVDictionary credentials = new AVDictionary();
        try {
            FFDecoder.inputOptions(plain, input, new HttpHeaders().set("Referer", "https://example.org/"));
            for (final String name: new String[] { "Authorization", "cookie", "X-WaterMedia-Token" }) {
                try {
                    FFDecoder.inputOptions(credentials, input, new HttpHeaders().set("Referer", "https://example.org/").set(name, "secret"));
                    throw new AssertionError("A stock build accepted a " + name + " header");
                } catch (final IllegalStateException expected) {
                    if (!expected.getMessage().startsWith("(wm_err:4582)")) throw new AssertionError("The " + name + " header was refused for another reason", expected);
                }
            }
        } finally {
            av_dict_free(plain);
            av_dict_free(credentials);
        }
        requireFinal(root);
    }

    // EVERY FFMPEG LIBRARY CAME FROM ONE FOLDER AND EVERY JNI BINDING FROM ONE FOLDER
    private static void requireOrigins(final Path libraries, final Path bindings) {
        int found = 0;
        for (final Map.Entry<String, String> file: Loader.getLoadedLibraries().entrySet()) {
            for (final String name: LIBRARIES) {
                final boolean library = file.getKey().startsWith(name + "-") || file.getKey().startsWith(name + "@");
                if (!library && !file.getKey().equals("jniwm" + name)) continue;
                final Path parent = Path.of(file.getValue()).toAbsolutePath().getParent().normalize();
                if (!parent.equals(library ? libraries : bindings)) throw new AssertionError(file.getKey() + " loaded from " + parent + " instead of " + (library ? libraries : bindings));
                found++;
            }
        }
        if (found != LIBRARIES.length * 2) throw new AssertionError("Only " + found + " of the FFmpeg libraries and bindings loaded: " + Loader.getLoadedLibraries().keySet());
    }

    // THE LOAD HAPPENS ONCE PER PROCESS, WHATEVER STATE IT LEFT
    private static void requireFinal(final Path root) {
        try {
            WaterMedia.start("PROBE", root.resolve("temp"), root, true);
            throw new AssertionError("WaterMedia accepted a second start");
        } catch (final IllegalStateException expected) {}
        // EVERY MODULE KNOWS BY ITSELF THAT IT WAS LOADED: A SECOND CONSTRUCTION THROWS
        final List<Supplier<WaterMedia.Module>> modules = List.of(WaterMediaConfig::new, WaterMediaBinaries::new, NetworkAPI::new, CodecsAPI::new, PlayerAPI::new);
        for (final Supplier<WaterMedia.Module> module: modules) {
            try {
                throw new AssertionError("A module accepted a second construction: " + module.get().getClass().getSimpleName());
            } catch (final IllegalStateException expected) {
                if (!expected.getMessage().endsWith("is already loaded")) throw new AssertionError("Unexpected refusal", expected);
            }
        }
    }
}
