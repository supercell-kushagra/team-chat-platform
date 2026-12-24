package com.teamchat.platform;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.jayway.jsonpath.JsonPath;
import com.teamchat.platform.TestApi.TestUser;

/**
 * A real WebSocket client (the JDK's), connected to the app on a real port, as a browser tab would
 * be: session cookie and {@code Origin} header. Frames are collected in a queue for assertions, except
 * {@code presence} ones, which have their own queue: they arrive whenever anyone connects. Pings are
 * answered, as the browser client does, until {@link #stopAnsweringPings()}.
 */
public final class LiveClient implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** A frame as received: its type and the raw JSON, for JsonPath reads. */
    public record Frame(String type, String json) {
        public <T> T read(String path) {
            return JsonPath.read(json, path);
        }
    }

    private final WebSocket socket;
    private final BlockingQueue<Frame> frames;
    private final CompletableFuture<Integer> closeCode;
    private final Collector collector;

    private LiveClient(WebSocket socket, Collector collector) {
        this.socket = socket;
        this.frames = collector.frames;
        this.closeCode = collector.closeCode;
        this.collector = collector;
    }

    public static LiveClient connect(int port, TestUser user, UUID workspaceId) {
        return connect(port, user, "workspaceId=" + workspaceId, "http://localhost:" + port);
    }

    /** Connects with any query string and origin. Throws {@link HandshakeRefused} if the server says no. */
    public static LiveClient connect(int port, TestUser user, String query, String origin) {
        try {
            return open(port, user, query, origin);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static LiveClient open(int port, TestUser user, String query, String origin) throws InterruptedException {
        Collector collector = new Collector();
        WebSocket.Builder builder = HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (user != null) {
            builder.header("Cookie", "SESSION=" + user.session().getValue());
        }
        try {
            WebSocket socket = builder
                    .buildAsync(URI.create("ws://localhost:" + port + "/ws?" + query), collector)
                    .join();
            LiveClient client = new LiveClient(socket, collector);
            // As the browser does: the connection counts as live only once the server says "ready".
            Frame ready = client.next();
            if (!"ready".equals(ready.type())) {
                throw new AssertionError("Expected a ready frame first, got " + ready);
            }
            return client;
        } catch (CompletionException e) {
            if (e.getCause() instanceof WebSocketHandshakeException refused) {
                throw new HandshakeRefused(refused.getResponse().statusCode());
            }
            throw e;
        }
    }

    /** The next frame, waiting up to 5 seconds. Fails the test if none arrives. */
    public Frame next() throws InterruptedException {
        Frame frame = frames.poll(5, TimeUnit.SECONDS);
        if (frame == null) {
            throw new AssertionError("No frame arrived within 5 seconds");
        }
        return frame;
    }

    /** Null if no frame arrives within {@code millis}. */
    public Frame poll(long millis) throws InterruptedException {
        return frames.poll(millis, TimeUnit.MILLISECONDS);
    }

    /** The next presence change, as "id online" or "id offline". Null if none arrives in time. */
    public String pollPresence(long millis) throws InterruptedException {
        Frame frame = collector.presence.poll(millis, TimeUnit.MILLISECONDS);
        return frame == null ? null : frame.read("$.data.userId") + ((Boolean) frame.read("$.data.online") ? " online" : " offline");
    }

    public void send(String json) {
        socket.sendText(json, true).join();
    }

    /** From now on, behaves like a machine that went to sleep with its connection open. */
    public void stopAnsweringPings() {
        collector.answersPings = false;
    }

    /** The close code the server sent, waiting up to {@code seconds}. */
    public int awaitClose(int seconds) throws Exception {
        return closeCode.get(seconds, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        if (!socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").exceptionally(e -> null);
        }
        socket.abort();
    }

    public static final class HandshakeRefused extends RuntimeException {
        public final int status;

        HandshakeRefused(int status) {
            super("Handshake refused with HTTP " + status);
            this.status = status;
        }
    }

    private static final class Collector implements WebSocket.Listener {
        private final BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
        private final BlockingQueue<Frame> presence = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();
        private volatile boolean answersPings = true;

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                String json = partial.toString();
                partial.setLength(0);
                Map<String, Object> frame = JsonPath.read(json, "$");
                String type = (String) frame.get("type");
                switch (type) {
                    case "ping" -> {
                        if (answersPings) {
                            socket.sendText("{\"type\":\"heartbeat\"}", true);
                        }
                    }
                    case "presence" -> presence.add(new Frame(type, json));
                    default -> frames.add(new Frame(type, json));
                }
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
            closeCode.complete(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            closeCode.completeExceptionally(error);
        }
    }
}
