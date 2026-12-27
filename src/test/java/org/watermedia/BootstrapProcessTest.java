package org.watermedia;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.test.support.MediaBootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.watermedia.test.support.MediaBootstrap.runProbe;

/**
 * Verifies the one-shot WaterMedia load in fresh JVMs: the modules each side walks with and without the client
 * libraries or the Binaries classes, a failed native install, a file server that cannot bind, the installed natives,
 * the libva and libdrm a Linux system brings, the native TLS bundle, custom FFmpeg folders, config files that go to the
 * folder the host set on WaterConfig and a load that stays final whatever state it left.
 */
@DisplayName("WaterMedia load")
public class BootstrapProcessTest {
    private static final String NOT_A_LIBRARY = "not a library";

    @TempDir Path directory;

    @Test @DisplayName("a server without the client libraries walks every module and provisions nothing") void serverWalksEveryModuleWithoutClientLibraries() throws Exception { runProbe(BootstrapProbe.class, this.directory, "server", true); }
    @Test @DisplayName("a server without the Binaries classes walks the other four modules") void serverWithoutBinariesWalksTheOtherModules() throws Exception { runProbe(WithoutBinariesProbe.class, this.directory, "server-no-binaries", false); }
    @Test @DisplayName("a client without the Binaries classes disables video and still decodes images") void clientWithoutBinariesKeepsImagesAvailable() throws Exception { runProbe(WithoutBinariesProbe.class, this.directory, "client-no-binaries", false); }
    @Test @DisplayName("a client with FFmpeg disabled publishes no native state and an interrupted MRL wait keeps its load") void clientWithDisabledFFmpegPublishesNoNativeState() throws Exception { runProbe(BootstrapProbe.class, this.directory, "client", false); }
    @Test @DisplayName("enabled natives publish their verified installation and the executable paths") void enabledNativesPublishTheirInstallation() throws Exception { runProbe(BootstrapProbe.class, this.directory, "native", false); }
    @Test @EnabledOnOs(OS.LINUX) @DisplayName("on Linux the libva and libdrm of the system load instead of the bundled copies") void systemLibvaReplacesTheBundledOne() throws Exception { runProbe(BootstrapProbe.class, this.directory, "native-libva", false); }
    @Test @DisplayName("an older JavaCPP that another mod puts before ours leaves no video and an error with its jar") void foreignJavaCPPIsNamed() throws Exception { runProbe(BootstrapProbe.class, this.directory, "native-foreign-javacpp", false, System.getProperty("watermedia.test.foreignJavacpp")); }
    @Test @DisplayName("the FFmpeg another mod loads through the same JavaCPP never counts as part of ours") void otherFFmpegIsLeftOut() throws Exception { runProbe(BootstrapProbe.class, this.directory, "native-other-ffmpeg", false); }
    @Test @DisplayName("a failed native install ends the load before the modules behind it") void failedNativeInstallEndsTheLoad() throws Exception { runProbe(BootstrapProbe.class, this.directory, "native-failure", false); }
    @Test @DisplayName("a file server that cannot bind its port leaves the load complete and uploads working") void occupiedServerPortKeepsTheLoadComplete() throws Exception { runProbe(BootstrapProbe.class, this.directory, "optional-failure", false); }
    @Test @DisplayName("the native TLS bundle holds the truststore's authorities and keeps verification on") void nativeAuthoritiesFollowTheTruststore() throws Exception { runProbe(BootstrapProbe.class, this.directory, "tls", false); }
    @Test @DisplayName("an empty truststore disables natives without failing the load") void emptyTruststoreDisablesNativesWithoutFailingTheLoad() throws Exception { runProbe(BootstrapProbe.class, this.directory, "tls-empty", false); }
    @Test @DisplayName("the config files go to the folder the host set on WaterConfig, whatever working directory the load gets") void configGoesToTheFolderTheHostSet() throws Exception { runProbe(BootstrapProbe.class, this.directory, "config", true); }

    @Test @DisplayName("a custom folder with every FFmpeg library loads it under the bundled bindings") void customFolderReplacesTheBundledLibraries() throws Exception {
        natives("libraries", name -> !name.contains("jni"), null);
        runProbe(BootstrapProbe.class, this.directory, "custom", false);
    }

    @Test @DisplayName("a complete native set in the custom folder loads alone, without the Binaries folder") void completeNativeSetLoadsAlone() throws Exception {
        natives("complete", name -> true, null);
        runProbe(BootstrapProbe.class, this.directory, "custom-complete", false);
    }

    @Test @DisplayName("a complete native set in the custom folder gives FFmpeg to a client without Binaries") void completeNativeSetWithoutBinaries() throws Exception {
        natives("complete", name -> true, null);
        runProbe(WithoutBinariesProbe.class, this.directory, "client-custom-set", false);
    }

    @Test @DisplayName("a custom folder missing a library is ignored with a warning and the bundled FFmpeg loads") void incompleteCustomFolderKeepsTheBundledBuild() throws Exception {
        natives("incomplete", name -> name.contains("avutil") && !name.contains("jni"), null);
        runProbe(BootstrapProbe.class, this.directory, "custom-incomplete", false);
    }

    @Test @DisplayName("a custom folder with only part of the JNI bindings is ignored with a warning and the bundled FFmpeg loads") void partialBindingsKeepTheBundledBuild() throws Exception {
        natives("partial", name -> !name.contains("jni") || name.contains("jniwmavutil"), null);
        runProbe(BootstrapProbe.class, this.directory, "custom-bindings", false);
    }

    @Test @DisplayName("a custom library that fails to load never runs beside the bundled ones") void brokenCustomLibraryKeepsFFmpegOff() throws Exception {
        natives("broken", name -> !name.contains("jni"), "swresample");
        runProbe(BootstrapProbe.class, this.directory, "custom-broken", false);
    }

    @Test @DisplayName("a stock FFmpeg build loads with its own nested TLS checks and refuses credential headers") void stockBuildRefusesCredentials() throws Exception {
        assumeTrue(System.getenv(BootstrapProbe.CUSTOM_STOCK) != null, "Set " + BootstrapProbe.CUSTOM_STOCK + " to a folder with a stock FFmpeg 9 build");
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "Bundled FFmpeg natives are unavailable");
        runProbe(BootstrapProbe.class, this.directory, "custom-stock", false);
    }

    // UTILITY
    // ONE KIND OF CUSTOM BUILD IN THE KEPT TEST FOLDER: HARD LINKS TO THE BUNDLED NATIVES keep ACCEPTS (A COPY ONLY WHERE LINKS FAIL), THE
    // ONE NAMED broken REPLACED BY A FILE THAT IS NO LIBRARY. LINKS COST NO SPACE AND ONLY PROBES LOAD THEM
    private static void natives(final String kind, final Predicate<String> keep, final String broken) throws IOException {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "Bundled FFmpeg natives are unavailable");
        final Path installed = WaterMediaBinaries.pathOf(WaterMediaBinaries.FFMPEG_ID);
        final Path folder = Files.createDirectories(MediaBootstrap.tmp().resolve(BootstrapProbe.CUSTOM).resolve(kind));
        // A NEW INSTALL WRITES NEW FILES: AN ENTRY WHOSE SIZE OR DATE NO LONGER MATCHES ITS SOURCE IS DELETED, SO AN OLD NATIVE FREES ITS SPACE
        try (final var entries = Files.newDirectoryStream(folder)) {
            for (final Path entry: entries) {
                final String name = entry.getFileName().toString();
                final Path source = installed.resolve(name);
                final boolean current = broken != null && name.contains(broken) ? Files.size(entry) == NOT_A_LIBRARY.length()
                        : keep.test(name) && Files.isRegularFile(source) && Files.size(entry) == Files.size(source)
                        && Files.getLastModifiedTime(entry).equals(Files.getLastModifiedTime(source));
                if (!current) Files.delete(entry);
            }
        }
        try (final var sources = Files.newDirectoryStream(installed)) {
            for (final Path source: sources) {
                final String name = source.getFileName().toString();
                final Path target = folder.resolve(name);
                if (name.equals("usage.date") || !keep.test(name) || Files.exists(target)) continue;
                if (broken != null && name.contains(broken)) Files.writeString(target, NOT_A_LIBRARY);
                else try { Files.createLink(target, source); }
                catch (final IOException | UnsupportedOperationException e) { Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES); }
            }
        }
    }
}
