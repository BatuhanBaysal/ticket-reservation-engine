package com.ticket.gateway;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

final class BrokenDownstream implements AutoCloseable {

    enum Mode {
        REFUSE,
        DROP,
        SILENT
    }

    private final int port;
    private final List<Socket> held = new CopyOnWriteArrayList<>();
    private static final int BIND_ATTEMPTS = 50;
    private static final long BIND_PAUSE_MILLIS = 100;
    private static final long JOIN_MILLIS = 2000;

    private Thread acceptor;
    private volatile Mode mode = Mode.REFUSE;
    private ServerSocket listener;

    BrokenDownstream() {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            this.port = probe.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("No free port", e);
        }
    }

    String uri() {
        return "http://127.0.0.1:" + port;
    }

    int port() {
        return port;
    }

    synchronized void use(Mode next) {
        if (next == mode && (next == Mode.REFUSE) == (listener == null)) {
            return;
        }
        stop();
        mode = next;
        if (next != Mode.REFUSE) {
            listen();
        }
    }

    @Override
    public synchronized void close() {
        stop();
    }

    private void listen() {
        ServerSocket socket = bind();
        listener = socket;
        acceptor = new Thread(() -> accept(socket), "broken-downstream");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    private ServerSocket bind() {
        IOException last = null;
        for (int attempt = 0; attempt < BIND_ATTEMPTS; attempt++) {
            ServerSocket socket = null;
            try {
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress("127.0.0.1", port));
                return socket;
            } catch (IOException e) {
                last = e;
                closeQuietly(socket);
                if (!pause()) {
                    break;
                }
            }
        }
        throw new IllegalStateException("The port " + port + " could not be opened", last);
    }

    private static boolean pause() {
        try {
            Thread.sleep(BIND_PAUSE_MILLIS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void accept(ServerSocket socket) {
        while (!socket.isClosed()) {
            try {
                Socket connection = socket.accept();
                if (mode == Mode.DROP) {
                    connection.close();
                } else {
                    held.add(connection);
                }
            } catch (IOException e) {
                return;
            }
        }
    }

    private void stop() {
        if (listener != null) {
            closeQuietly(listener);
            listener = null;
        }
        if (acceptor != null) {
            try {
                acceptor.join(JOIN_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            acceptor = null;
        }
        held.forEach(BrokenDownstream::closeQuietly);
        held.clear();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            Thread.currentThread().setName(Thread.currentThread().getName());
        }
    }
}
