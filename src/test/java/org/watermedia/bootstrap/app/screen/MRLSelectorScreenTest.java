package org.watermedia.bootstrap.app.screen;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.watermedia.api.platform.Platform;
import org.watermedia.api.platform.PlatformAPI;
import org.watermedia.api.player.MRL;
import org.watermedia.api.player.PlayerAPI;
import org.watermedia.api.util.HttpHeaders;
import org.watermedia.api.util.MediaQuality;
import org.watermedia.api.util.MediaType;
import org.watermedia.bootstrap.app.AppContext;
import org.watermedia.bootstrap.app.MediaCatalog;
import org.watermedia.bootstrap.app.ui.TextRenderer;
import org.watermedia.test.support.Fixtures;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.test.support.Origin;
import org.watermedia.test.support.PlayerWait;
import org.watermedia.test.support.RecordingBackend;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;
import static org.lwjgl.glfw.GLFW.GLFW_RELEASE;

/** Verifies which thumbnails the MRL selector opens for a row, and that every load of a row or of its thumbnail draws the screen. */
@DisplayName("MRL selector")
public class MRLSelectorScreenTest {
    private static final URI MEDIA = URI.create("https://example.org/media");
    private static final long WAIT_MS = 20_000L;
    private static final URI PLATFORM = URI.create("https://example.org/own.png");

    // UTILITY
    private static MRL.Source source(final MediaType type, final URI thumbnail) {
        return new MRL.Source(type, thumbnail, null, new HttpHeaders(), Map.of(MediaQuality.UNKNOWN, MEDIA), null, null);
    }

    private static URI generated(final int index) { return URI.create("water://virtual/" + "a".repeat(64) + "-" + index + "-thumbnail"); }

    @Test
    @DisplayName("The ones of the platform go first, then a single generated one, and none beside a picture")
    void order() {
        final MRL.Source first = source(MediaType.AUDIO, generated(0));
        final MRL.Source second = source(MediaType.AUDIO, generated(1));
        final MRL.Source own = source(MediaType.VIDEO, PLATFORM);
        final MRL.Source picture = source(MediaType.IMAGE, null);
        assertEquals(List.of(generated(0)), MRLSelectorScreen.thumbnails(List.of(first, second)), "an album opens one song");
        assertEquals(List.of(PLATFORM, generated(0)), MRLSelectorScreen.thumbnails(List.of(first, second, own)));
        assertEquals(List.of(PLATFORM), MRLSelectorScreen.thumbnails(List.of(first, own, picture)), "a picture shows itself");
        assertEquals(List.of(), MRLSelectorScreen.thumbnails(List.of(picture)));
    }

    @Test
    @DisplayName("Every time a row or its thumbnail loads again the screen is drawn, not only the first one")
    void redraws() throws Exception {
        assumeTrue(MediaBootstrap.ffmpegAvailable(), "FFmpeg natives unavailable");
        final URI link = URI.create("watertest://selector/" + System.nanoTime());
        final AtomicReference<CountDownLatch> gate = new AtomicReference<>(new CountDownLatch(0));
        final AtomicReference<Instant> expires = new AtomicReference<>();
        final AppContext ctx = new AppContext();
        new RecordingBackend().install();
        try (final Origin origin = Origin.of(Fixtures.readAll(Fixtures.PNG_STATIC), "image/png")) {
            final URI thumbnail = origin.uri(".png");
            final Platform platform = new Platform() {
                @Override public String name() { return "MRLSelectorScreenTest"; }

                @Override
                public Resolution resolve(final URI uri) {
                    if (!link.equals(uri)) return null;
                    try { gate.get().await(); }
                    catch (final InterruptedException e) { Thread.currentThread().interrupt(); }
                    return new Resolution(expires.get(), new Source(MediaType.VIDEO, thumbnail, null, new HttpHeaders(), List.of(new Quality(MEDIA, 0, 0)), null, null));
                }
            };
            PlatformAPI.register(platform);
            final MRLSelectorScreen screen = new MRLSelectorScreen(new TextRenderer(), ctx, action -> {});
            try {
                ctx.media.selectedGroup = new MediaCatalog.URIGroup("Test", new MediaCatalog.TestURI[] { new MediaCatalog.TestURI("One", link.toString(), false) });
                screen.onEnter();
                for (int round = 0; round < 3; round++) {
                    // THE ROW LOADS
                    gate.set(new CountDownLatch(1));
                    if (round > 0) {
                        // THE LINK EXPIRES BEHIND THE SCREEN
                        gate.get().countDown();
                        expires.set(Instant.now());
                        final MRL expired = ctx.media.groupMRLs.get("One").reload();
                        assertTrue(PlayerWait.awaitCondition(() -> expired.status() == MRL.Status.EXPIRED, WAIT_MS));
                        gate.set(new CountDownLatch(1));
                        expires.set(null);
                        // ENTER LOADS IT AGAIN, AND A CLICK DROPS IT SO THE NEXT FRAME DOES
                        if (round == 1) screen.dispatchKey(GLFW_KEY_ENTER, GLFW_RELEASE);
                        else ctx.media.groupMRLs.remove("One");
                    }
                    origin.hold();
                    if (round > 0) PlayerAPI.mrl(thumbnail).reload();
                    screen.update();
                    assertDrawn(ctx, gate.get()::countDown, "the row of round " + round);
                    assertTrue(ctx.media.groupMRLs.get("One").await(WAIT_MS));

                    // ITS THUMBNAIL LOADS, WHICH A ROW DROPPED BY A CLICK KEEPS
                    if (round == 2) break;
                    screen.update();
                    assertDrawn(ctx, origin::release, "the thumbnail of round " + round);
                    assertTrue(PlayerAPI.mrl(thumbnail).await(WAIT_MS));
                    screen.update();
                }
            } finally {
                screen.onExit();
                PlatformAPI.unregister(platform);
            }
        } finally {
            RecordingBackend.uninstall();
        }
    }

    // THE LOOP OF THE APP SLEEPS UNTIL SOMETHING ASKS FOR A FRAME
    private static void assertDrawn(final AppContext ctx, final Runnable load, final String what) {
        while (ctx.processExecutor()) ;
        ctx.consumeRenderRequest();
        assertFalse(ctx.renderRequested());
        load.run();
        assertTrue(PlayerWait.awaitCondition(ctx::renderRequested, WAIT_MS), what + " asks for no frame");
        ctx.processExecutor();
    }
}
