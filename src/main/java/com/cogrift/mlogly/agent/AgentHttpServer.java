package com.cogrift.mlogly.agent;

import com.cogrift.mlogly.GameIdentity;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

public final class AgentHttpServer implements AutoCloseable {
    public static final String API_PREFIX = "/api/bootstrap/v0.1";
    public static final String AGENT_API_PATH = AgentApiV1.API_PATH;
    public static final String PROVIDER_ID = "com.cogrift.mlogly.agent";
    public static final String PROVIDER_VERSION = "0.3.0";
    private static final int MAX_REQUEST_BYTES = 1_048_576;

    private final HttpServer server;
    private final ExecutorService executor;
    private final byte[] expectedToken;
    private final GameIdentity game;
    private final AgentSessionStore sessions;
    private final AgentWebSocketServer webSocketServer;
    private final AgentApiV1 agentApi;
    private final AgentRateLimiter rateLimiter = new AgentRateLimiter(60, 1d);

    public AgentHttpServer(int port, String token, GameIdentity game) throws IOException {
        this(port, token, game, new AgentTraceBuffer());
    }

    public AgentHttpServer(int port, String token, GameIdentity game, AgentTraceBuffer trace) throws IOException {
        this(port, token, game, trace, null);
    }

    public AgentHttpServer(int port, String token, GameIdentity game, AgentTraceBuffer trace,
                           Path operationJournalFile) throws IOException {
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Port must be between 0 and 65535");
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Bearer token must not be empty");

        this.expectedToken = token.getBytes(StandardCharsets.US_ASCII);
        this.game = Objects.requireNonNull(game, "game");
        AgentTraceBuffer sharedTrace = Objects.requireNonNull(trace, "trace");
        this.sessions = new AgentSessionStore();
        this.webSocketServer = new AgentWebSocketServer(token, sharedTrace, sessions);
        this.agentApi = new AgentApiV1(game, sharedTrace, sessions, webSocketServer.url(), operationJournalFile);

        // Explicit IPv4 loopback binding: the provider is never exposed on LAN interfaces.
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        this.server = HttpServer.create(new InetSocketAddress(loopback, port), 16);

        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threads = runnable -> {
            Thread thread = new Thread(runnable, "mlogly-agent-http-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = Executors.newFixedThreadPool(4, threads);
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
        webSocketServer.start();
    }

    public int port() { return server.getAddress().getPort(); }
    public String baseUrl() { return "http://127.0.0.1:" + port() + API_PREFIX; }
    public String agentApiUrl() { return "http://127.0.0.1:" + port() + AGENT_API_PATH; }
    public String webSocketUrl() { return webSocketServer.url(); }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            setCommonHeaders(exchange.getResponseHeaders());
            String path = exchange.getRequestURI().getRawPath();

            if (AGENT_API_PATH.equals(path)) {
                handleAgentApi(exchange);
                return;
            }

            if (!authorized(exchange)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                send(exchange, 401, error("UNAUTHORIZED", "A valid Bearer token is required"));
                return;
            }

            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                send(exchange, 405, error("METHOD_NOT_ALLOWED", "Only GET is supported by bootstrap/0.1"));
                return;
            }

            if (!allowRequest(exchange)) return;

            if ((API_PREFIX + "/health").equals(path)) {
                send(exchange, 200, healthJson());
            } else if ((API_PREFIX + "/capabilities").equals(path)) {
                send(exchange, 200, capabilitiesJson());
            } else {
                send(exchange, 404, error("NOT_FOUND", "Unknown provider endpoint"));
            }
        } catch (Throwable failure) {
            try {
                send(exchange, 500, error("INTERNAL_ERROR", "The provider could not process the request"));
            } catch (Throwable ignored) {
                // The peer may have disconnected while the response was being written.
            }
        } finally {
            exchange.close();
        }
    }

    private void handleAgentApi(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !applyLocalOrigin(exchange.getResponseHeaders(), origin)) {
            send(exchange, 403, error("ORIGIN_DENIED", "Only loopback browser origins are allowed"));
            return;
        }

        String method = exchange.getRequestMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            if (origin == null) {
                send(exchange, 403, error("ORIGIN_REQUIRED", "CORS preflight requires a loopback Origin"));
                return;
            }
            Headers headers = exchange.getResponseHeaders();
            headers.set("Allow", "POST, OPTIONS");
            headers.set("Access-Control-Allow-Methods", "POST, OPTIONS");
            headers.set("Access-Control-Allow-Headers", "Authorization, Content-Type");
            headers.set("Access-Control-Max-Age", "300");
            send(exchange, 204, "");
            return;
        }

        if (!"POST".equalsIgnoreCase(method)) {
            exchange.getResponseHeaders().set("Allow", "POST, OPTIONS");
            send(exchange, 405, error("METHOD_NOT_ALLOWED", "Agent API v1 accepts POST only"));
            return;
        }

        if (!authorized(exchange)) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            send(exchange, 401, error("UNAUTHORIZED", "A valid Bearer token is required"));
            return;
        }

        if (!allowRequest(exchange)) return;

        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            send(exchange, 415, error("UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json"));
            return;
        }

        long declaredLength = parseContentLength(exchange.getRequestHeaders().getFirst("Content-Length"));
        if (declaredLength > MAX_REQUEST_BYTES) {
            send(exchange, 413, error("REQUEST_TOO_LARGE", "Request body exceeds 1 MiB"));
            return;
        }

        byte[] body;
        try (InputStream input = exchange.getRequestBody()) {
            body = input.readNBytes(MAX_REQUEST_BYTES + 1);
        }
        if (body.length > MAX_REQUEST_BYTES) {
            send(exchange, 413, error("REQUEST_TOO_LARGE", "Request body exceeds 1 MiB"));
            return;
        }

        AgentApiV1.Response response = agentApi.handle(new String(body, StandardCharsets.UTF_8));
        send(exchange, response.httpStatus(), response.json());
    }

    private boolean allowRequest(HttpExchange exchange) throws IOException {
        String peer = exchange.getRemoteAddress().getAddress().getHostAddress();
        AgentRateLimiter.Decision decision = rateLimiter.acquire(peer);
        if (decision.allowed()) return true;

        long retryAfterMs = decision.retryAfterMs();
        exchange.getResponseHeaders().set("Retry-After", Long.toString(Math.max(1L, (retryAfterMs + 999L) / 1000L)));
        Map<String, Object> response = AgentJson.object(
            "error", AgentJson.object(
                "code", "RATE_LIMITED",
                "message", "The local Agent API request rate limit was exceeded",
                "retryable", true,
                "details", AgentJson.object("retryAfterMs", retryAfterMs)
            )
        );
        send(exchange, 429, AgentJson.stringify(response));
        return false;
    }

    private static long parseContentLength(String value) {
        if (value == null) return -1;
        try {
            long length = Long.parseLong(value);
            return Math.max(-1, length);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static boolean applyLocalOrigin(Headers headers, String origin) {
        try {
            URI uri = URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            boolean localHost = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host);
            boolean valid = ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && localHost
                && uri.getUserInfo() == null
                && (uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
            if (!valid) return false;
            headers.set("Access-Control-Allow-Origin", origin);
            headers.set("Vary", "Origin");
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) return false;
        byte[] supplied = header.substring("Bearer ".length()).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expectedToken, supplied);
    }

    private String healthJson() {
        return "{"
            + "\"status\":\"ok\","
            + "\"providerId\":" + quote(PROVIDER_ID) + ","
            + "\"providerVersion\":" + quote(PROVIDER_VERSION) + ","
            + "\"gameVersion\":" + quote(game.displayVersion())
            + "}";
    }

    private String capabilitiesJson() {
        return "{"
            + "\"apiVersion\":\"bootstrap/0.1\","
            + "\"provider\":{"
                + "\"id\":" + quote(PROVIDER_ID) + ","
                + "\"version\":" + quote(PROVIDER_VERSION)
            + "},"
            + "\"game\":{"
                + "\"name\":\"Mindustry\","
                + "\"version\":" + quote(game.displayVersion()) + ","
                + "\"versionNumber\":" + game.versionNumber() + ","
                + "\"build\":" + game.build() + ","
                + "\"revision\":" + game.revision() + ","
                + "\"buildType\":" + quote(game.buildType()) + ","
                + "\"buildModifier\":" + quote(game.buildModifier()) + ","
                + "\"commitHash\":" + quote(game.commitHash())
            + "},"
            + "\"capabilities\":[\"core.ping\",\"core.getCapabilities\"],"
            + "\"transports\":[\"http-json\",\"websocket\"],"
            + "\"events\":{\"websocketEndpoint\":" + quote(webSocketServer.url()) + ",\"coverage\":\"sampled\"},"
            + "\"rateLimit\":{\"capacity\":60,\"refillPerSecond\":1,\"retryHeader\":\"Retry-After\"},"
            + "\"security\":{"
                + "\"authentication\":\"bearer\","
                + "\"bindAddress\":\"127.0.0.1\","
                + "\"externalBinding\":false"
            + "}"
            + "}";
    }

    private static String error(String code, String message) {
        return "{\"error\":{\"code\":" + quote(code) + ",\"message\":" + quote(message) + "}}";
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", (int)c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }

    private static void setCommonHeaders(Headers headers) {
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, status == 204 || bytes.length == 0 ? -1 : bytes.length);
        if (status == 204 || bytes.length == 0) return;
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    @Override
    public void close() {
        webSocketServer.close();
        server.stop(0);
        executor.shutdownNow();
    }
}
