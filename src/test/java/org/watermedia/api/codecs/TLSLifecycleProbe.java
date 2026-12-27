package org.watermedia.api.codecs;

import org.apache.logging.log4j.core.LogEvent;
import org.watermedia.WaterMedia;
import org.watermedia.natives.ffmpeg.avutil.AVDictionary;
import org.watermedia.test.support.LogCapture;
import org.watermedia.test.support.MediaBootstrap;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;

import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_count;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_free;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_get;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_parse_string;
import static org.watermedia.natives.ffmpeg.global.avutil.av_dict_set;

/**
 * Verifies the native TLS bundle built from the JVM truststore in a fresh JVM per scenario: a trusted store yields one
 * deduplicated PEM bundle every connection reuses with verification forced on, named after its content in the temporary
 * directory, which a later start reuses untouched and repairs when damaged or missing without leaving another file, and
 * an empty store refuses the natives for its missing anchors while the load completes.
 */
public final class TLSLifecycleProbe {
    private TLSLifecycleProbe() {}

    public static void run(final Path root, final boolean empty) throws Exception {
        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        X509Certificate anchor = null;
        for (final var manager: factory.getTrustManagers()) {
            if (manager instanceof final X509TrustManager trust && trust.getAcceptedIssuers().length != 0) {
                anchor = trust.getAcceptedIssuers()[0];
                break;
            }
        }
        if (anchor == null) throw new AssertionError("The fixture requires a JVM certificate authority");
        final char[] password = "tls-fixture".toCharArray();
        final Path store = root.resolve(empty ? "empty.p12" : "trusted.p12");
        final KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, password);
        if (!empty) {
            keys.setCertificateEntry("first", anchor);
            keys.setCertificateEntry("duplicate", anchor);
        }
        try (final var output = Files.newOutputStream(store)) { keys.store(output, password); }

        final var properties = new HashMap<String, String>();
        for (final String key: new String[] { "javax.net.ssl.trustStore", "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStorePassword" })
            properties.put(key, System.getProperty(key));
        try {
            System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
            System.setProperty("javax.net.ssl.trustStorePassword", new String(password));
            System.setProperty("javax.net.ssl.trustStore", store.toString());
            final List<LogEvent> startup;
            try (final LogCapture capture = new LogCapture(WaterMedia.ID)) {
                WaterMedia.start("TLS_TEST", MediaBootstrap.tmp(), root, true);
                startup = capture.events();
            }
            final var options = new AVDictionary(null);
            try {
                if (empty) {
                    if (CodecsAPI.ffmpegLoaded() || !CodecsAPI.ffmpegError())
                        throw new AssertionError("An empty truststore did not refuse native HTTPS initialization");
                    // ANY NATIVE FAILURE SETS ffmpegError(), SO THE LOGGED CAUSE PROVES THE EMPTY TRUSTSTORE REFUSED IT; THE
                    // REDACTING LOGGER MAY TURN THE TRACE INTO TEXT, SO THE CODE IS LOOKED FOR IN THE MESSAGE TOO
                    boolean noAnchors = false;
                    for (final LogEvent event: startup) {
                        final String text = event.getMessage().getFormattedMessage() + (event.getThrown() == null ? "" : event.getThrown().getMessage());
                        noAnchors |= text.startsWith("(wm_err:4020) Failed to load FFMPEG") && text.contains("(wm_err:0124) Failed to export the trust anchors");
                    }
                    if (!noAnchors) throw new AssertionError("FFmpeg failed to load for another reason than the empty truststore");
                    // FFMPEG IS OPTIONAL: THE CODECS MODULE LOGS THE NATIVE FAILURE AND THE LOAD COMPLETES
                    if (!WaterMedia.loaded()) throw new AssertionError("The native failure ended the load");
                    try {
                        FFTool.configureTLS(options);
                        throw new AssertionError("A failed TLS initialization still configured a native connection");
                    } catch (final IllegalStateException expected) {
                        if (!expected.getMessage().startsWith("(wm_err:0127)")) throw new AssertionError("The refused configuration failed for another reason", expected);
                    }
                    return;
                }
                if (!CodecsAPI.ffmpegLoaded()) throw new AssertionError("Patched FFmpeg did not load");
                try {
                    FFTool.configureTLS(null);
                    throw new AssertionError("A null TLS dictionary reached the native boundary");
                } catch (final IllegalArgumentException expected) {}
                av_dict_set(options, "tls_verify", "0", 0);
                av_dict_set(options, "ca_file", "untrusted-fixture.pem", 0);
                av_dict_set(options, "verify", "0", 0);
                av_dict_set(options, "cafile", "untrusted-alias.pem", 0);
                av_dict_set(options, "verifyhost", "wrong.invalid", 0);
                av_dict_set(options, "protocol_opts", "tls_verify=0:ca_file=untrusted.pem:verify=0:cafile=untrusted-alias.pem", 0);
                FFTool.configureTLS(options);
                if (!"1".equals(av_dict_get(options, "tls_verify", null, 0).value().getString()))
                    throw new AssertionError("Input configuration preserved insecure TLS verification");
                for (final String alias: new String[] { "verify", "cafile", "verifyhost" }) {
                    final var entry = av_dict_get(options, alias, null, 0);
                    if (entry != null && !entry.isNull()) throw new AssertionError("An insecure TLS alias survived configuration");
                }
                final String ca = av_dict_get(options, "ca_file", null, 0).value().getString(StandardCharsets.UTF_8);
                final var nested = new AVDictionary(null);
                try {
                    final String protocols = av_dict_get(options, "protocol_opts", null, 0).value().getString(StandardCharsets.UTF_8);
                    if (av_dict_parse_string(nested, protocols, "=", ":", 0) < 0 || av_dict_count(nested) != 2
                            || !"1".equals(av_dict_get(nested, "tls_verify", null, 0).value().getString())
                            || !ca.equals(av_dict_get(nested, "ca_file", null, 0).value().getString(StandardCharsets.UTF_8)))
                        throw new AssertionError("Nested connections did not retain the exact trusted CA path and verification policy");
                } finally { av_dict_free(nested); }
                final Path bundle = Path.of(ca);
                if (!Files.isRegularFile(bundle)) throw new AssertionError("The TLS bundle is not a regular file");
                try (final var input = Files.newInputStream(bundle)) {
                    final var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
                    if (certificates.size() != 1 || !Arrays.equals(anchor.getEncoded(), certificates.iterator().next().getEncoded()))
                        throw new AssertionError("The PEM bundle did not match the JVM's deduplicated trust anchors");
                }
                // THE BUNDLE LIVES FOR THE WHOLE PROCESS: A LATER CONNECTION GETS THE SAME FILE
                FFTool.configureTLS(options);
                if (!Files.isRegularFile(bundle) || !ca.equals(av_dict_get(options, "ca_file", null, 0).value().getString(StandardCharsets.UTF_8)))
                    throw new AssertionError("A second configuration did not reuse the process bundle");

                // THE BUNDLE SITS IN THE WATERMEDIA TEMPORARY DIRECTORY UNDER A NAME TAKEN FROM ITS CONTENT
                final byte[] pem = Files.readAllBytes(bundle);
                if (!WaterMedia.tmp().equals(bundle.getParent()) || !bundle.getFileName().toString().equals("watermedia-ca-" + HexFormat.of().formatHex(DataTool.sha256(pem), 0, 8) + ".pem"))
                    throw new AssertionError("The TLS bundle is not named after its content in the temporary directory: " + bundle);
                final var before = new TreeSet<String>();
                try (final var entries = Files.newDirectoryStream(WaterMedia.tmp(), "watermedia-ca-*")) {
                    for (final Path entry: entries) before.add(entry.getFileName().toString());
                }

                // A LATER START FINDS THE BUNDLE INTACT AND NEVER WRITES IT: THE DATE SET HERE SURVIVES
                final FileTime untouched = FileTime.fromMillis(1_000_000_000_000L);
                Files.setLastModifiedTime(bundle, untouched);
                FFTool.startTLS();
                if (!untouched.equals(Files.getLastModifiedTime(bundle)) || !Arrays.equals(pem, Files.readAllBytes(bundle)))
                    throw new AssertionError("A later start rewrote an intact bundle");

                // ANY OTHER CONTENT IS REPAIRED: A FORGED BYTE, AN APPENDED TAIL, A WRITE CUT BY A KILL AND A DELETED FILE
                final byte[] forged = pem.clone();
                forged[forged.length / 2] ^= 1;
                for (final byte[] damaged: new byte[][] { forged, Arrays.copyOf(pem, pem.length + 64), Arrays.copyOf(pem, pem.length / 2), null }) {
                    if (damaged == null) Files.delete(bundle);
                    else Files.write(bundle, damaged);
                    FFTool.startTLS();
                    if (!Arrays.equals(pem, Files.readAllBytes(bundle)))
                        throw new AssertionError("A later start did not repair the bundle: " + (damaged == null ? "deleted" : damaged.length + " of " + pem.length + " bytes"));
                    FFTool.configureTLS(options);
                    if (!ca.equals(av_dict_get(options, "ca_file", null, 0).value().getString(StandardCharsets.UTF_8)))
                        throw new AssertionError("A repaired bundle moved to another file");
                }

                // EVERY START SHARED THE ONE FILE OF THIS TRUSTSTORE: NONE LEFT ANOTHER ENTRY BEHIND
                final var after = new TreeSet<String>();
                try (final var entries = Files.newDirectoryStream(WaterMedia.tmp(), "watermedia-ca-*")) {
                    for (final Path entry: entries) after.add(entry.getFileName().toString());
                }
                if (!before.equals(after)) throw new AssertionError("Later starts changed the bundles of the temporary directory: " + before + " -> " + after);
            } finally { av_dict_free(options); }
        } finally {
            for (final var entry: properties.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }
}
