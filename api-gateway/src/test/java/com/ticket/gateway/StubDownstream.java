package com.ticket.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

final class StubDownstream {

    private static final StubDownstream SHARED = new StubDownstream();

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile Reply reply = new Reply(200, Map.of(), "");

    private StubDownstream() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("The stub server did not start", e);
        }
        server.createContext("/", this::handle);
        server.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
    }

    static StubDownstream shared() {
        return SHARED;
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reply(int status, Map<String, String> headers, String body) {
        this.reply = new Reply(status, Map.copyOf(headers), body);
    }

    void reset() {
        received.clear();
        reply = new Reply(200, Map.of(), "");
    }

    int count() {
        return received.size();
    }

    Received last() {
        return received.get(received.size() - 1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        Map<String, List<String>> headers = new HashMap<>();
        exchange.getRequestHeaders()
            .forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), List.copyOf(values)));
        received.add(new Received(
            exchange.getRequestMethod(),
            exchange.getRequestURI().getRawPath(),
            exchange.getRequestURI().getRawQuery(),
            headers,
            new String(body, StandardCharsets.UTF_8)));
        Reply current = reply;
        byte[] answer = current.body().getBytes(StandardCharsets.UTF_8);
        current.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        if (answer.length == 0) {
            exchange.sendResponseHeaders(current.status(), -1);
        } else {
            exchange.sendResponseHeaders(current.status(), answer.length);
            exchange.getResponseBody().write(answer);
        }
        exchange.close();
    }

    record Received(String method, String path, String query, Map<String, List<String>> headers, String body) {

        String header(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }

    private record Reply(int status, Map<String, String> headers, String body) {
    }
}
