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
        ServerSocket socket;
        try {
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        } catch (IOException e) {
            throw new IllegalStateException("The port " + port + " could not be opened", e);
        }
        listener = socket;
        Thread acceptor = new Thread(() -> accept(socket), "broken-downstream");
        acceptor.setDaemon(true);
        acceptor.start();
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
        held.forEach(BrokenDownstream::closeQuietly);
        held.clear();
    }

    private static void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            Thread.currentThread().setName(Thread.currentThread().getName());
        }
    }
}
