package io.papermc.paper.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shares a single public TCP port between the Minecraft server and the
 * VLESS-over-WebSocket endpoint.
 *
 * <p>The first bytes of each accepted connection decide where it goes:
 * <ul>
 *   <li>an HTTP method ("GET ", "POST ", ...) - the WebSocket listener</li>
 *   <li>anything else - the Minecraft server</li>
 * </ul>
 *
 * <p>The Minecraft protocol never starts with an HTTP method: its first byte is
 * a VarInt length prefix, so a client handshake is always binary. The split is
 * therefore unambiguous.
 *
 * <p>Both upstreams are reached over loopback, so this is the only listener
 * bound to the public port.
 */
final class PortMux {

    private static final String[] HTTP_METHODS = {
            "GET ", "POST ", "HEAD ", "PUT ", "DELETE ", "PATCH ", "OPTIONS ", "CONNECT "
    };

    private static final int SNIFF_MAX = 8;
    private static final int SNIFF_TIMEOUT_MS = 5000;
    private static final int CONNECT_TIMEOUT_MS = 5000;

    private final int publicPort;
    private final int gamePort;
    private final int wsPort;
    private final boolean loopbackOnly;

    private final AtomicBoolean running = new AtomicBoolean(true);

    PortMux(final int publicPort, final int gamePort, final int wsPort, final boolean loopbackOnly) {
        this.publicPort = publicPort;
        this.gamePort = gamePort;
        this.wsPort = wsPort;
        this.loopbackOnly = loopbackOnly;
    }

    /** @return true if the listener bound successfully. */
    boolean start() {
        try {
            final ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            final InetAddress addr = loopbackOnly ? InetAddress.getLoopbackAddress() : null;
            ss.bind(addr == null ? new InetSocketAddress(publicPort)
                                 : new InetSocketAddress(addr, publicPort), 128);

            final Thread acceptor = new Thread(() -> acceptLoop(ss), "Paper-mux");
            acceptor.setDaemon(true);
            acceptor.start();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void acceptLoop(final ServerSocket server) {
        while (running.get()) {
            try {
                final Socket client = server.accept();
                final Thread t = new Thread(() -> handle(client), "Paper-mux");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running.get()) {
                    continue;
                }
                return;
            }
        }
    }

    void stop() {
        running.set(false);
    }

    private void handle(final Socket client) {
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(SNIFF_TIMEOUT_MS);

            final InputStream in = client.getInputStream();
            final byte[] sniff = new byte[SNIFF_MAX];
            int n = 0;
            boolean http = false;

            while (n < SNIFF_MAX) {
                final int read = in.read(sniff, n, SNIFF_MAX - n);
                if (read < 0) {
                    break;
                }
                n += read;
                final int verdict = classify(sniff, n);
                if (verdict == 1) {
                    http = true;
                    break;
                }
                if (verdict == 2) {
                    break;
                }
            }

            client.setSoTimeout(0);

            final int target = http ? wsPort : gamePort;
            final Socket upstream = new Socket();
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress("127.0.0.1", target), CONNECT_TIMEOUT_MS);

            if (n > 0) {
                final OutputStream out = upstream.getOutputStream();
                out.write(sniff, 0, n);
                out.flush();
            }

            pump(client, upstream);
        } catch (IOException e) {
            closeQuietly(client);
        }
    }

    /**
     * @return 0 = undecided (need more bytes), 1 = HTTP, 2 = not HTTP
     */
    private static int classify(final byte[] buf, final int len) {
        boolean stillPossible = false;
        for (final String method : HTTP_METHODS) {
            final int common = Math.min(len, method.length());
            boolean match = true;
            for (int i = 0; i < common; i++) {
                if (buf[i] != method.charAt(i)) {
                    match = false;
                    break;
                }
            }
            if (!match) {
                continue;
            }
            if (len >= method.length()) {
                return 1;
            }
            stillPossible = true;
        }
        return stillPossible ? 0 : 2;
    }

    private void pump(final Socket client, final Socket upstream) {
        final Thread up = new Thread(() -> copy(client, upstream), "Paper-mux");
        up.setDaemon(true);
        up.start();
        try {
            copy(upstream, client);
        } finally {
            up.interrupt();
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private static void copy(final Socket from, final Socket to) {
        final byte[] buf = new byte[16384];
        try {
            final InputStream in = from.getInputStream();
            final OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                out.flush();
            }
        } catch (IOException e) {
            // peer went away
        } finally {
            try {
                to.shutdownOutput();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private static void closeQuietly(final Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }
}
