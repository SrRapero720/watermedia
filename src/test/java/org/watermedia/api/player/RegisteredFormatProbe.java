package org.watermedia.api.player;

import org.watermedia.WaterMedia;
import org.watermedia.api.codecs.CodecsAPI;
import org.watermedia.api.player.MediaPlayer.Status;
import org.watermedia.api.util.MediaType;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.ToyFormat;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Plays a registered video in a JVM without the Binaries module, where no FFmpeg loads. */
public final class RegisteredFormatProbe {
    private static final long TIMEOUT_MS = 15_000L;

    private RegisteredFormatProbe() {}

    /** Isolates itself from FFmpeg and plays. */
    public static void main(final String[] arguments) throws Exception {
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
            Thread.currentThread().setContextClassLoader(isolated);
            isolated.loadClass(Isolated.class.getName()).getMethod("run").invoke(null);
        }
        System.out.println("PROBE_OK " + arguments[0]);
        System.exit(0);
    }

    /** The part that runs without FFmpeg. */
    public static final class Isolated {
        private Isolated() {}

        /** Plays a registered video to its end and checks that the player shows its pictures and closes everything. */
        public static void run() throws Exception {
            final Path root = Path.of("").toAbsolutePath();
            WaterMedia.start("NOFFMPEG", root.resolve("temp"), root, true);
            if (CodecsAPI.ffmpegLoaded()) throw new AssertionError("FFmpeg is still there");
            final MRL plain = PlayerAPI.mrl(ToyFormat.write(root.resolve("before.toy"), MediaType.VIDEO, 20, 40).toUri());
            plain.await(TIMEOUT_MS);
            if (PlayerAPI.player(plain, HeadlessGFXEngine::new, () -> null) != null) throw new AssertionError("Nothing plays a video before a format is registered");

            ToyFormat.register();
            final MRL mrl = PlayerAPI.mrl(ToyFormat.write(root.resolve("clip.toy"), MediaType.VIDEO, 20, 40).toUri());
            mrl.await(TIMEOUT_MS);
            final HeadlessGFXEngine gfx = new HeadlessGFXEngine();
            final MediaPlayer player = PlayerAPI.player(mrl, () -> gfx, () -> null);
            if (player == null) throw new AssertionError("No player for " + mrl.status() + " " + mrl.exception());
            player.scale(ToyFormat.SIZE / 2, ToyFormat.SIZE / 2);
            player.start();
            if (!PlayerWait.awaitStatus(player, TIMEOUT_MS, Status.ENDED)) throw new AssertionError("Landed " + player.status() + " at " + player.time(), player.exception());
            if (gfx.uploadCount() < 5 || gfx.width() != ToyFormat.SIZE / 2) throw new AssertionError(gfx.uploadCount() + " pictures of " + gfx.width());
            player.release();
            if (ToyFormat.OPEN.get() != 0 || ToyFormat.PACKETS.get() != 0) throw new AssertionError("Left open: " + ToyFormat.OPEN + " and " + ToyFormat.PACKETS + " packets");
        }
    }
}
