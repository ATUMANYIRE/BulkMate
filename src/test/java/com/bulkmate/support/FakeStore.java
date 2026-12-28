package com.bulkmate.support;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

/** A tiny in-process web store on 127.0.0.1 so extraction and fetch behaviour can be tested without the internet. */
public class FakeStore implements AutoCloseable {
    private final HttpServer server;
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    public FakeStore() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    public int hits(String path) {
        return hits.getOrDefault(path, new AtomicInteger()).get();
    }

    public FakeStore html(String path, String body) {
        return route(path, 200, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    public FakeStore json(String path, String body) {
        return route(path, 200, "application/json", body.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    public FakeStore text(String path, String body) {
        return route(path, 200, "text/plain", body.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    public FakeStore status(String path, int status) {
        return route(path, status, "text/plain", new byte[0], Map.of());
    }

    public FakeStore redirect(String path, String location) {
        return route(path, 302, "text/plain", new byte[0], Map.of("Location", location));
    }

    public FakeStore gzipBomb(String path, int decodedBytes) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                byte[] chunk = new byte[8192];
                java.util.Arrays.fill(chunk, (byte) 'a');
                for (int i = 0; i < decodedBytes; i += chunk.length) gz.write(chunk);
            }
            return route(path, 200, "text/html", bos.toByteArray(), Map.of("Content-Encoding", "gzip"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Sends headers then stalls, to exercise read timeouts. */
    public FakeStore stall(String path, long millis) {
        server.createContext(path, ex -> {
            hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            ex.getResponseHeaders().add("Content-Type", "text/html");
            ex.sendResponseHeaders(200, 100_000);
            try {
                ex.getResponseBody().flush();
                Thread.sleep(millis);
                ex.getResponseBody().close();
            } catch (Exception ignored) {
            }
        });
        return this;
    }

    public FakeStore route(String path, int status, String contentType, byte[] body, Map<String, String> headers) {
        server.createContext(path, ex -> {
            hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
            if (contentType != null) ex.getResponseHeaders().add("Content-Type", contentType);
            headers.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(body); }
            ex.close();
        });
        return this;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
