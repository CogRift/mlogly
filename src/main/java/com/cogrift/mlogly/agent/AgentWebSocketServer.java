package com.cogrift.mlogly.agent;

import com.sun.net.httpserver.Headers;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal RFC 6455 server for local Agent event subscriptions.
 *
 * It deliberately binds an independent ephemeral loopback port because JDK HttpServer
 * does not expose a supported connection-upgrade API. The bearer token is carried in
 * Sec-WebSocket-Protocol (never in the URL or query string).
 */
public final class AgentWebSocketServer implements AutoCloseable {
    private static final String PATH = "/api/v1/events";
    private static final String VERSION_PROTOCOL = "mlogly-agent.v1";
    private static final String TOKEN_PROTOCOL_PREFIX = "mlogly-agent-auth.";
    private static final String WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_CLIENTS = 16;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_MESSAGE_BYTES = 64 * 1024;
    private static final int MAX_SUBSCRIPTIONS_PER_CLIENT = 16;

    private final ServerSocket listener;
    private final String token;
    private final AgentTraceBuffer trace;
    private final AgentSessionStore sessions;
    private final ExecutorService clientExecutor;
    private final ScheduledExecutorService publisher;
    private final Thread acceptThread;
    private final Map<Socket, Client> clients = new ConcurrentHashMap<>();
    private final AtomicInteger connectionCount = new AtomicInteger();
    private volatile boolean closed;

    public AgentWebSocketServer(String token, AgentTraceBuffer trace, AgentSessionStore sessions) throws IOException {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Bearer token must not be empty");
        this.token = token;
        this.trace = trace;
        this.sessions = sessions;

        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), MAX_CLIENTS);

        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory clientFactory = runnable -> {
            Thread thread = new Thread(runnable, "mlogly-agent-ws-client-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        clientExecutor = Executors.newFixedThreadPool(MAX_CLIENTS, clientFactory);
        publisher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mlogly-agent-ws-publisher");
            thread.setDaemon(true);
            return thread;
        });
        acceptThread = new Thread(this::acceptLoop, "mlogly-agent-ws-accept");
        acceptThread.setDaemon(true);
    }

    public void start() {
        acceptThread.start();
        publisher.scheduleAtFixedRate(this::publish, 100, 100, TimeUnit.MILLISECONDS);
    }

    public int port() {
        return listener.getLocalPort();
    }

    public String url() {
        return "ws://127.0.0.1:" + port() + PATH;
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = listener.accept();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(60_000);

                if (connectionCount.incrementAndGet() > MAX_CLIENTS) {
                    connectionCount.decrementAndGet();
                    reject(socket, 503, "Service Unavailable");
                    continue;
                }

                clientExecutor.execute(() -> serve(socket));
            } catch (SocketException stopped) {
                if (!closed) close();
                return;
            } catch (IOException failure) {
                if (!closed) close();
                return;
            }
        }
    }

    private void serve(Socket socket) {
        Client client = null;
        try {
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            Map<String, String> headers = readHandshake(input);
            if (headers == null) {
                reject(socket, 400, "Bad Request");
                return;
            }

            String requestLine = headers.get(":request");
            if (requestLine == null || !requestLine.matches("GET " + PATH + " HTTP/1\\.[01]")) {
                reject(socket, 404, "Not Found");
                return;
            }

            String host = headers.get("host");
            if (host == null || !(host.startsWith("127.0.0.1:") || host.startsWith("localhost:") || host.startsWith("[::1]:"))) {
                reject(socket, 403, "Forbidden");
                return;
            }

            String origin = headers.get("origin");
            if (origin != null && !isLocalOrigin(origin)) {
                reject(socket, 403, "Forbidden");
                return;
            }

            if (!"websocket".equalsIgnoreCase(headers.get("upgrade")) ||
                !containsToken(headers.get("connection"), "upgrade") ||
                !"13".equals(headers.get("sec-websocket-version"))) {
                reject(socket, 400, "Bad Request");
                return;
            }

            String key = headers.get("sec-websocket-key");
            if (!validWebSocketKey(key)) {
                reject(socket, 400, "Bad Request");
                return;
            }

            List<String> protocols = splitTokens(headers.get("sec-websocket-protocol"));
            if (!protocols.contains(VERSION_PROTOCOL) || !validTokenProtocol(protocols)) {
                reject(socket, 401, "Unauthorized");
                return;
            }

            String accept = websocketAccept(key);
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n"
                + "Sec-WebSocket-Protocol: " + VERSION_PROTOCOL + "\r\n"
                + "\r\n";
            output.write(response.getBytes(StandardCharsets.US_ASCII));
            output.flush();

            client = new Client(socket, input, output);
            clients.put(socket, client);
            client.startWriter();
            client.readLoop();
        } catch (Throwable ignored) {
            // Client disconnects and malformed frames are isolated to the individual socket.
        } finally {
            if (client != null) client.close();
            else closeSocket(socket);
            clients.remove(socket);
            connectionCount.decrementAndGet();
        }
    }

    private boolean validTokenProtocol(List<String> protocols) {
        for (String protocol : protocols) {
            if (!protocol.startsWith(TOKEN_PROTOCOL_PREFIX)) continue;
            byte[] candidate = protocol.substring(TOKEN_PROTOCOL_PREFIX.length()).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(token.getBytes(StandardCharsets.US_ASCII), candidate);
        }
        return false;
    }

    private static boolean validWebSocketKey(String key) {
        if (key == null) return false;
        try {
            return Base64.getDecoder().decode(key).length == 16;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String websocketAccept(String key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1")
            .digest((key + WEBSOCKET_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(digest);
    }

    private static Map<String, String> readHandshake(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int tail = 0;
        while (bytes.size() < MAX_HEADER_BYTES) {
            int value = input.read();
            if (value < 0) return null;
            bytes.write(value);
            tail = (tail << 8) | (value & 0xff);

            if (tail == 0x0d0a0d0a) {
                String raw = bytes.toString(StandardCharsets.US_ASCII);
                String[] lines = raw.split("\\r\\n");
                if (lines.length < 2) return null;
                Map<String, String> headers = new HashMap<>();
                headers.put(":request", lines[0]);
                for (int i = 1; i < lines.length; i++) {
                    int colon = lines[i].indexOf(':');
                    if (colon <= 0) continue;
                    String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String headerValue = lines[i].substring(colon + 1).trim();
                    headers.merge(name, headerValue, (left, right) -> left + "," + right);
                }
                return headers;
            }
        }
        return null;
    }

    private static List<String> splitTokens(String value) {
        if (value == null || value.isBlank()) return List.of();
        List<String> result = new ArrayList<>();
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) result.add(trimmed);
        }
        return result;
    }

    private static boolean containsToken(String value, String expected) {
        return splitTokens(value).stream().anyMatch(item -> item.equalsIgnoreCase(expected));
    }

    private static boolean isLocalOrigin(String origin) {
        try {
            java.net.URI uri = java.net.URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host))
                && uri.getUserInfo() == null
                && (uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static void reject(Socket socket, int code, String reason) {
        try {
            OutputStream output = socket.getOutputStream();
            String response = "HTTP/1.1 " + code + " " + reason + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
            output.write(response.getBytes(StandardCharsets.US_ASCII));
            output.flush();
        } catch (IOException ignored) {
        } finally {
            closeSocket(socket);
        }
    }

    private void publish() {
        if (closed || clients.isEmpty()) return;
        for (Client client : clients.values()) {
            client.publish();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            listener.close();
        } catch (IOException ignored) {
        }
        publisher.shutdownNow();
        for (Client client : clients.values()) client.close();
        clientExecutor.shutdownNow();
        acceptThread.interrupt();
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private final class Client implements Closeable {
        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
        private final AgentOutboundQueue<Frame> outbound = new AgentOutboundQueue<>(128);
        private final AgentRateLimiter messageRateLimiter = new AgentRateLimiter(120, 2d);
        private volatile boolean open = true;
        private volatile boolean closeAfterDrain;
        private Thread writerThread;

        private Client(Socket socket, InputStream input, OutputStream output) {
            this.socket = socket;
            this.input = input;
            this.output = output;
        }

        private void startWriter() {
            writerThread = new Thread(this::writeLoop, "mlogly-agent-ws-writer");
            writerThread.setDaemon(true);
            writerThread.start();
        }

        private void writeLoop() {
            try {
                while (open && !closed) {
                    Frame frame = outbound.poll(1, TimeUnit.SECONDS);
                    if (frame != null) sendFrame(frame.opcode, frame.payload);
                    if (closeAfterDrain && outbound.isEmpty()) {
                        close();
                        return;
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                close();
            }
        }

        private void readLoop() throws IOException {
            while (open && !closed) {
                Frame frame = readFrame(input);
                if (frame == null) break;
                switch (frame.opcode) {
                    case 0x1 -> handleMessage(new String(frame.payload, StandardCharsets.UTF_8));
                    case 0x8 -> {
                        sendFrame(0x8, frame.payload);
                        return;
                    }
                    case 0x9 -> sendFrame(0xA, frame.payload);
                    case 0xA -> { }
                    default -> {
                        sendClose(1003, "Unsupported frame");
                        return;
                    }
                }
            }
        }

        private void handleMessage(String message) {
            String requestId = "";
            try {
                Map<String, Object> request = AgentJson.parseObject(message);
                requestId = request.get("requestId") instanceof String id ? id : "";
                AgentRateLimiter.Decision rate = messageRateLimiter.acquire("client");
                if (!rate.allowed()) {
                    sendError(requestId, "RATE_LIMITED", "WebSocket message rate limit exceeded", true,
                        AgentJson.object("retryAfterMs", rate.retryAfterMs()));
                    return;
                }
                if (!AgentApiV1.API_VERSION.equals(request.get("apiVersion"))) {
                    sendError(requestId, "UNSUPPORTED_API_VERSION", "Supported API version is 1.0");
                    return;
                }

                String operation = request.get("op") instanceof String op ? op : "";
                Map<String, Object> payload = map(request.get("payload"));
                Map<String, Object> meta = map(request.get("meta"));

                switch (operation) {
                    case "debug.subscribeTrace" -> subscribe(requestId, payload, meta, "debug.trace");
                    case "debug.subscribeState" -> subscribe(requestId, payload, meta, "debug.state");
                    case "debug.unsubscribeTrace", "debug.unsubscribeState" -> unsubscribe(requestId, payload);
                    default -> sendError(requestId, "UNSUPPORTED_OP", "Unknown WebSocket operation");
                }
            } catch (Throwable invalid) {
                sendError(requestId, "INVALID_REQUEST", invalid.getMessage() == null ? "Invalid subscription request" : invalid.getMessage());
            }
        }

        private void subscribe(String requestId, Map<String, Object> payload, Map<String, Object> meta, String eventName) {
            String sessionId = payload.get("sessionId") instanceof String id ? id :
                meta.get("sessionId") instanceof String id ? id : "";
            if (sessionId.isBlank()) {
                sendError(requestId, "SESSION_REQUIRED", "A live debug session is required");
                return;
            }
            try {
                sessions.require(sessionId);
            } catch (IllegalArgumentException invalid) {
                sendError(requestId, "SESSION_NOT_FOUND", "The debug session is unknown or expired");
                return;
            }
            if (subscriptions.size() >= MAX_SUBSCRIPTIONS_PER_CLIENT) {
                sendError(requestId, "SUBSCRIPTION_LIMIT", "Too many active subscriptions");
                return;
            }

            long after = payload.get("afterSequence") instanceof Number number ? number.longValue() : 0L;
            Integer processorId = payload.get("processorId") instanceof Number number ? number.intValue() : null;
            String subscriptionId = UUID.randomUUID().toString();
            Subscription subscription = new Subscription(subscriptionId, sessionId, eventName, after, processorId);
            subscriptions.put(subscriptionId, subscription);
            sendOk(requestId, AgentJson.object(
                "subscriptionId", subscriptionId,
                "event", eventName,
                "afterSequence", after,
                "coverage", "sampled"
            ));
        }

        private void unsubscribe(String requestId, Map<String, Object> payload) {
            String subscriptionId = payload.get("subscriptionId") instanceof String id ? id : "";
            boolean removed = subscriptions.remove(subscriptionId) != null;
            sendOk(requestId, AgentJson.object("subscriptionId", subscriptionId, "removed", removed));
        }

        private void publish() {
            if (!open || subscriptions.isEmpty()) return;
            for (Subscription subscription : subscriptions.values()) {
                try {
                    sessions.require(subscription.sessionId);
                } catch (IllegalArgumentException expired) {
                    sendEvent("debug.sessionExpired", subscription.id,
                        subscription.cursor, AgentJson.object("sessionId", subscription.sessionId));
                    subscriptions.remove(subscription.id);
                    continue;
                }

                Map<String, Object> batch = trace.after(subscription.cursor, 200);
                if (Boolean.TRUE.equals(batch.get("gap"))) {
                    long earliest = ((Number) batch.get("earliestAvailableSequence")).longValue();
                    sendEvent("debug.trace.gap", subscription.id, earliest - 1,
                        AgentJson.object(
                            "afterSequence", subscription.cursor,
                            "earliestAvailableSequence", earliest,
                            "latestSequence", batch.get("latestSequence")
                        ));
                }

                Object rawEvents = batch.get("events");
                if (!(rawEvents instanceof List<?> events)) continue;
                for (Object rawEvent : events) {
                    if (!(rawEvent instanceof Map<?, ?> event)) continue;
                    long sequence = ((Number) event.get("sequence")).longValue();
                    subscription.cursor = Math.max(subscription.cursor, sequence);
                    if (subscription.processorId != null &&
                        !(event.get("processorId") instanceof Number id && id.intValue() == subscription.processorId)) {
                        continue;
                    }
                    String eventName = subscription.eventName;
                    sendEvent(eventName, subscription.id, sequence, cast(event));
                }
            }
        }

        private void sendOk(String requestId, Map<String, Object> payload) {
            sendText(AgentJson.stringify(AgentJson.object(
                "apiVersion", AgentApiV1.API_VERSION,
                "requestId", requestId,
                "status", "ok",
                "payload", payload,
                "error", null,
                "meta", AgentJson.object("providerId", AgentHttpServer.PROVIDER_ID,
                    "modVersion", AgentHttpServer.PROVIDER_VERSION)
            )));
        }

        private void sendError(String requestId, String code, String message) {
            sendError(requestId, code, message, false, Map.of());
        }

        private void sendError(String requestId, String code, String message, boolean retryable,
                               Map<String, Object> details) {
            Map<String, Object> error = AgentJson.object(
                "code", code,
                "message", message,
                "retryable", retryable
            );
            if (!details.isEmpty()) error.put("details", details);
            sendText(AgentJson.stringify(AgentJson.object(
                "apiVersion", AgentApiV1.API_VERSION,
                "requestId", requestId,
                "status", "error",
                "payload", null,
                "error", error,
                "meta", AgentJson.object("providerId", AgentHttpServer.PROVIDER_ID,
                    "modVersion", AgentHttpServer.PROVIDER_VERSION)
            )));
        }

        private void sendEvent(String event, String subscriptionId, long sequence, Map<String, Object> payload) {
            sendText(AgentJson.stringify(AgentJson.object(
                "apiVersion", AgentApiV1.API_VERSION,
                "event", event,
                "payload", payload,
                "sequence", sequence,
                "subscriptionId", subscriptionId
            )));
        }

        private void sendText(String message) {
            enqueueFrame(0x1, message.getBytes(StandardCharsets.UTF_8));
        }

        private void enqueueFrame(int opcode, byte[] payload) {
            if (!open) return;
            if (outbound.offer(new Frame(opcode, payload))) return;

            // Do not block the publisher on a slow client. Discard its stale queue,
            // report an explicit retryable backpressure error, then close the connection.
            Map<String, Object> backpressure = AgentBackpressureError.envelope();
            outbound.replaceWithTerminal(
                new Frame(0x1, AgentJson.stringify(backpressure).getBytes(StandardCharsets.UTF_8)));
            closeAfterDrain = true;
            publisher.schedule(this::close, 2, TimeUnit.SECONDS);
        }


    private synchronized void sendFrame(int opcode, byte[] payload) {
            if (!open) return;
            try {
                output.write(0x80 | (opcode & 0x0f));
                if (payload.length < 126) {
                    output.write(payload.length);
                } else if (payload.length <= 0xffff) {
                    output.write(126);
                    output.write((payload.length >>> 8) & 0xff);
                    output.write(payload.length & 0xff);
                } else {
                    output.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) output.write((int) ((long) payload.length >>> shift) & 0xff);
                }
                output.write(payload);
                output.flush();
            } catch (IOException failure) {
                close();
            }
        }

        private void sendClose(int code, String reason) {
            byte[] text = reason.getBytes(StandardCharsets.UTF_8);
            ByteBuffer buffer = ByteBuffer.allocate(2 + Math.min(text.length, 120));
            buffer.putShort((short) code);
            buffer.put(text, 0, Math.min(text.length, 120));
            sendFrame(0x8, buffer.array());
        }

        @Override
        public void close() {
            if (!open) return;
            open = false;
            subscriptions.clear();
            outbound.clear();
            clients.remove(socket);
            closeSocket(socket);
            if (writerThread != null && writerThread != Thread.currentThread()) writerThread.interrupt();
        }
    }

    private static Frame readFrame(InputStream input) throws IOException {
        int first = input.read();
        if (first < 0) return null;
        int second = input.read();
        if (second < 0) throw new IOException("Truncated WebSocket frame");

        boolean fin = (first & 0x80) != 0;
        boolean masked = (second & 0x80) != 0;
        int opcode = first & 0x0f;
        int marker = second & 0x7f;
        if (!fin || !masked || (first & 0x70) != 0) throw new IOException("Invalid WebSocket frame");

        long length = marker;
        if (marker == 126) {
            length = readUnsigned(input, 2);
        } else if (marker == 127) {
            length = readUnsigned(input, 8);
        }
        if (length > MAX_MESSAGE_BYTES || length < 0) throw new IOException("WebSocket message is too large");

        byte[] mask = input.readNBytes(4);
        if (mask.length != 4) throw new IOException("Truncated WebSocket mask");
        byte[] payload = input.readNBytes((int) length);
        if (payload.length != (int) length) throw new IOException("Truncated WebSocket payload");
        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        return new Frame(opcode, payload);
    }

    private static long readUnsigned(InputStream input, int bytes) throws IOException {
        long result = 0;
        for (int i = 0; i < bytes; i++) {
            int value = input.read();
            if (value < 0) throw new IOException("Truncated WebSocket length");
            result = (result << 8) | value;
        }
        if (result < 0) throw new IOException("Invalid WebSocket length");
        return result;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) return Map.of();
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() instanceof String key) result.put(key, entry.getValue());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> value) {
        return (Map<String, Object>) value;
    }

    private record Frame(int opcode, byte[] payload) {
    }

    private static final class Subscription {
        private final String id;
        private final String sessionId;
        private final String eventName;
        private final Integer processorId;
        private volatile long cursor;

        private Subscription(String id, String sessionId, String eventName, long cursor, Integer processorId) {
            this.id = id;
            this.sessionId = sessionId;
            this.eventName = eventName;
            this.cursor = cursor;
            this.processorId = processorId;
        }
    }
}
