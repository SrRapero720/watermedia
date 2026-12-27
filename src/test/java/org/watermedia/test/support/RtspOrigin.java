package org.watermedia.test.support;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loopback RTSP camera sending an MPEG transport stream as RTP over the RTSP connection, at its own pace and from its first
 * byte in every session. Like a real one it closes a session whose client sent no request for the announced timeout.
 */
public final class RtspOrigin implements AutoCloseable {
    private static final int PACKET_BYTES = 7 * 188; // THE TRANSPORT PACKETS THAT FIT IN ONE RTP PACKET
    private static final int CLOCK_HZ = 90_000;

    private final ServerSocket server;
    private final byte[] stream;
    private final long bytesPerSec;
    private final int timeoutSec;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessions = new AtomicInteger();
    private final AtomicInteger expired = new AtomicInteger();

    private RtspOrigin(final byte[] stream, final long bytesPerSec, final int timeoutSec) throws IOException {
        this.stream = stream;
        this.bytesPerSec = bytesPerSec;
        this.timeoutSec = timeoutSec;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.workers.execute(this::accept);
    }

    /** Boots a camera on a random loopback port that sends {@code stream} at {@code bytesPerSec} and drops a client silent for {@code timeoutSec}. */
    public static RtspOrigin start(final byte[] stream, final long bytesPerSec, final int timeoutSec) {
        try {
            return new RtspOrigin(stream, bytesPerSec, timeoutSec);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to start the RTSP origin", e);
        }
    }

    /** Returns the address of the camera. */
    public URI uri() { return URI.create("rtsp://" + this.server.getInetAddress().getHostAddress() + ":" + this.server.getLocalPort() + "/live"); }

    /** Returns the number of sessions that started to play. */
    public int sessions() { return this.sessions.get(); }
    /** Returns the number of sessions closed because their client went silent. */
    public int expired() { return this.expired.get(); }

    @Override
    public void close() {
        try { this.server.close(); }
        catch (final IOException ignored) {}
        for (final Socket socket: this.sockets) {
            try { socket.close(); }
            catch (final IOException ignored) {}
        }
        this.workers.shutdownNow();
    }

    // HELPERS
    private void accept() {
        while (true) {
            try {
                final Socket socket = this.server.accept();
                this.sockets.add(socket);
                this.workers.execute(() -> this.handle(socket));
            } catch (final IOException e) {
                return; // THE SERVER SOCKET CLOSED
            }
        }
    }

    // ANSWERS THE REQUESTS OF ONE CLIENT UNTIL IT LEAVES OR GOES SILENT FOR THE TIMEOUT
    private void handle(final Socket socket) {
        try (socket) {
            socket.setSoTimeout(this.timeoutSec * 1_000);
            final InputStream in = new BufferedInputStream(socket.getInputStream());
            final OutputStream out = socket.getOutputStream();
            while (true) {
                final StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    final int value = in.read();
                    if (value < 0) return;
                    // THE CLIENT'S OWN RTCP REPORTS TRAVEL BETWEEN REQUESTS: '$', THE CHANNEL AND THE LENGTH
                    if (head.isEmpty() && value == '$') {
                        in.read();
                        in.skipNBytes(in.read() << 8 | in.read());
                        continue;
                    }
                    head.append((char) value);
                }
                String sequence = "0";
                for (final String line: head.toString().split("\r\n"))
                    if (line.toLowerCase(Locale.ROOT).startsWith("cseq:")) sequence = line.substring("cseq:".length()).strip();

                final String method = head.substring(0, head.indexOf(" "));
                final String headers;
                String body = "";
                switch (method) {
                    case "OPTIONS" -> headers = "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n";
                    case "DESCRIBE" -> {
                        body = "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=camera\r\nt=0 0\r\nm=video 0 RTP/AVP 33\r\na=rtpmap:33 MP2T/" + CLOCK_HZ + "\r\na=control:track\r\n";
                        headers = "Content-Type: application/sdp\r\nContent-Length: " + body.length() + "\r\n";
                    }
                    case "SETUP" -> headers = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\nSession: 1;timeout=" + this.timeoutSec + "\r\n";
                    default -> headers = "Session: 1\r\n";
                }
                synchronized (out) {
                    out.write(("RTSP/1.0 200 OK\r\nCSeq: " + sequence + "\r\n" + headers + "\r\n" + body).getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                if (method.equals("TEARDOWN")) return;
                if (method.equals("PLAY")) {
                    this.sessions.incrementAndGet();
                    this.workers.execute(() -> this.send(socket, out));
                }
            }
        } catch (final SocketTimeoutException e) {
            this.expired.incrementAndGet();
        } catch (final IOException e) {
            // THE CLIENT LEFT OR THE ORIGIN CLOSED
        } finally {
            this.sockets.remove(socket);
        }
    }

    // SENDS THE WHOLE STREAM ONCE, EACH PACKET WHEN ITS TIME COMES; THE CLOSED SOCKET ENDS IT
    private void send(final Socket socket, final OutputStream out) {
        final long began = System.nanoTime();
        try {
            for (int at = 0, sequence = 0; at < this.stream.length && !socket.isClosed(); at += PACKET_BYTES, sequence++) {
                final int length = Math.min(PACKET_BYTES, this.stream.length - at);
                final ByteBuffer packet = ByteBuffer.allocate(4 + 12 + length).put((byte) '$').put((byte) 0).putShort((short) (12 + length))
                        .put((byte) 0x80).put((byte) 33).putShort((short) sequence).putInt((int) ((long) at * CLOCK_HZ / this.bytesPerSec)).putInt(1)
                        .put(this.stream, at, length);
                synchronized (out) { out.write(packet.array()); }
                final long wait = began + (at + length) * 1_000_000_000L / this.bytesPerSec - System.nanoTime();
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
            }
        } catch (final IOException e) {
            // THE CLIENT LEFT OR THE SESSION EXPIRED
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
