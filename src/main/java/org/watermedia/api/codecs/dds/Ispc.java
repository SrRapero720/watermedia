package org.watermedia.api.codecs.dds;

import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;
import org.bytedeco.javacpp.Loader;
import org.watermedia.WaterMedia;
import org.watermedia.binaries.WaterMediaBinaries;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ispc.ISPC;
import org.watermedia.tools.DataTool;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;

import static org.watermedia.WaterMedia.LOGGER;

/** Loads the ISPC natives that encode BC1, BC3 and BC7, which only WaterMedia: Binaries installs and which work without FFmpeg. */
public final class Ispc {
    private static final Marker IT = MarkerManager.getMarker(Ispc.class.getSimpleName());

    // THE LIBRARY FIRST, THEN THE JNI GLUE THAT LINKS TO IT, BY THE NAMES JAVACPP GIVES THEM
    private static final String[] LIBRARIES = { "ispc_texcomp", "jniISPC" };

    private static volatile Boolean available; // null UNTIL THE FIRST QUESTION AFTER WATERMEDIA LOADED

    private Ispc() {}

    // INTERNAL API
    /** Returns whether BCn can be encoded here, loading the natives on the first call after WaterMedia started. It never throws. */
    public static boolean available() {
        final Boolean known = available;
        if (known != null) return known;
        // JAVACPP READS ITS PROPERTIES ONCE: USING IT BEFORE CodecsAPI SETS THE FOLDER OF FFMPEG WOULD LEAVE FFMPEG WITHOUT IT
        return WaterMedia.loaded() && load();
    }

    // PRIVATE HELPERS
    private static synchronized boolean load() {
        if (available != null) return available;
        boolean loaded = false;
        try {
            // BINARIES IS OPTIONAL: getResource() SEES ITS JAR WITHOUT LINKING THE CLASS
            final Path folder = Ispc.class.getClassLoader().getResource("org/watermedia/binaries/WaterMediaBinaries.class") == null ? null : WaterMediaBinaries.pathOf(WaterMediaBinaries.ISPC_ID);
            if (folder == null) {
                LOGGER.warn(IT, "BCn encoding is unavailable: WaterMedia Binaries installed no ISPC natives");
                return available = false;
            }

            // ANOTHER MOD CAN REPLACE OUR JAVACPP WITH AN OLDER ONE THAT FORGETS THE NAMES OF OUR BINDINGS, SEE CodecsAPI.startFFmpeg
            if (!"jniwmavutil".equals(Loader.loadProperties(AVFrame.class, Loader.loadProperties(), true).getProperty("platform.library"))) {
                final CodeSource origin = Loader.class.getProtectionDomain().getCodeSource();
                throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_ISPC_FOREIGN) + "Failed to load ISPC due to another module replacing JavaCPP with an older one: "
                        + (origin == null || origin.getLocation() == null ? "unknown jar" : origin.getLocation()) + ", remove that module/mod");
            }

            // ONCE LOADED UNDER THEIR NAMES, THE Loader.load() OF THE BINDINGS FINDS BOTH AND SEARCHES NO OTHER FOLDER
            for (final String name: LIBRARIES) {
                final Path library = folder.toAbsolutePath().resolve(System.mapLibraryName(name));
                if (!Files.isRegularFile(library)) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_ISPC_MISSING) + "Failed to load ISPC due to missing " + library);
                Loader.loadLibrary(ISPC.class, new URL[] { library.toUri().toURL() }, name);
            }
            try (final ISPC.bc7_enc_settings settings = new ISPC.bc7_enc_settings()) {
                ISPC.GetProfile_ultrafast(settings);
                if (settings.channels() != 3) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_ISPC_PROFILE) + "Failed to load ISPC, its natives do not match their bindings");
            }
            LOGGER.info(IT, "ISPC loaded from {}", folder);
            loaded = true;
        } catch (final Exception | LinkageError e) {
            LOGGER.error(IT, DataTool.errCode(WaterMedia.ERR_ISPC_LOG) + "Failed to load ISPC, BCn encoding is unavailable", e);
        }
        return available = loaded;
    }
}
