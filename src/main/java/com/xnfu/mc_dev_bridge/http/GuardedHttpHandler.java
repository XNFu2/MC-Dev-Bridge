package com.xnfu.mc_dev_bridge.http;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.security.HostGuard;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Common entry point for the two HTTP protocols, including their error responses. */
abstract class GuardedHttpHandler implements HttpHandler {
    private static final Pattern TOOL_PATH = Pattern.compile("/api/tools/[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,63}");
    private static final Pattern JSON_TYPE = Pattern.compile(
            "application/json(?:[ \\t]*;[ \\t]*charset[ \\t]*=[ \\t]*(?:utf-8|\"utf-8\"))?",
            Pattern.CASE_INSENSITIVE);
    private final AuthService auth;
    private final boolean mcp;

    GuardedHttpHandler(AuthService auth, boolean mcp) {
        this.auth = auth;
        this.mcp = mcp;
    }

    @Override
    public final void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            try {
                process(exchange);
            } catch (RuntimeException ex) {
                if (exchange.getResponseCode() == -1) {
                    JsonCodec.sendJson(exchange, 500, error("INTERNAL_ERROR", -32603, "Internal server error."));
                }
            }
        }
    }

    private void process(HttpExchange exchange) throws IOException {
        Headers headers = exchange.getRequestHeaders();
        String host = single(headers, "Host");
        if (!HostGuard.isAllowedHost(host, exchange.getLocalAddress().getPort())) {
            reject(exchange, 403, "FORBIDDEN_HOST", "Expected a loopback Host matching the listener port.");
            return;
        }
        if (!trustedSource(headers, host)) {
            reject(exchange, 403, "FORBIDDEN_ORIGIN", "Only same-origin requests are allowed.");
            return;
        }

        URI uri = exchange.getRequestURI();
        String path = uri.getRawPath();
        String method = exchange.getRequestMethod();
        if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null
                || !uri.toString().startsWith("/") || uri.toString().startsWith("//")) {
            reject(exchange, 400, "INVALID_REQUEST", "Expected an origin-form request target.");
            return;
        }
        boolean health = !mcp && "GET".equals(method) && "/api/health".equals(path);
        String bearer = single(headers, "Authorization");
        if (headers.containsKey("Authorization") && bearer == null) {
            unauthorized(exchange);
            return;
        }
        BooleanSupplier authorization = health ? () -> true : auth.authorize(bearer);
        if (authorization == null) {
            unauthorized(exchange);
            return;
        }
        String allowed = allowedMethods(path);
        if (allowed == null) {
            reject(exchange, 404, "NOT_FOUND", "Unknown route.");
            return;
        }
        if (!(mcp ? "POST".equals(method) || "DELETE".equals(method) : allowed.equals(method))) {
            exchange.getResponseHeaders().set("Allow", allowed);
            JsonCodec.sendEmpty(exchange, 405);
            return;
        }

        JsonObject body = null;
        if ("POST".equals(method)) {
            if (!acceptsJson(headers, mcp)) {
                reject(exchange, 415, "UNSUPPORTED_MEDIA_TYPE", "Expected application/json encoded as UTF-8.");
                return;
            }
            try {
                String raw = JsonCodec.readBodyUtf8(exchange);
                if (mcp && raw.isBlank()) {
                    throw new IllegalArgumentException();
                }
                body = JsonCodec.parseObject(raw);
            } catch (JsonCodec.BodyTooLargeException ex) {
                reject(exchange, 413, "PAYLOAD_TOO_LARGE", "Request body exceeds 16 MiB.");
                return;
            } catch (CharacterCodingException | IllegalArgumentException ex) {
                JsonCodec.sendJson(exchange, 400, error("INVALID_ARGUMENT", -32700,
                        "Expected a valid UTF-8 JSON object within the nesting and value limits."));
                return;
            }
        }
        // A token can be rotated while a client is sending the body.
        if (!authorization.getAsBoolean()) {
            unauthorized(exchange);
            return;
        }
        dispatch(exchange, path, body, authorization);
    }

    abstract void dispatch(HttpExchange exchange, String path, JsonObject body, BooleanSupplier authorization)
            throws IOException;

    private String allowedMethods(String path) {
        if (mcp) {
            return "/mcp".equals(path) ? "POST, DELETE" : null;
        }
        return switch (path) {
            case "/api/health", "/api/tools", "/api/runtime/info", "/api/logs" -> "GET";
            default -> TOOL_PATH.matcher(path).matches() ? "POST" : null;
        };
    }

    static String single(Headers headers, String key) {
        List<String> values = headers.get(key);
        return values != null && values.size() == 1 ? values.getFirst() : null;
    }

    static boolean trustedSource(Headers headers, String host) {
        if (headers.containsKey("Origin") && !("http://" + host).equalsIgnoreCase(single(headers, "Origin"))) {
            return false;
        }
        String site = single(headers, "Sec-Fetch-Site");
        return !headers.containsKey("Sec-Fetch-Site") || "same-origin".equals(site) || "none".equals(site);
    }

    static boolean acceptsJson(Headers headers, boolean mcp) {
        if (headers.containsKey("Content-Encoding") && !"identity".equalsIgnoreCase(single(headers, "Content-Encoding"))) {
            return false;
        }
        if (!headers.containsKey("Content-Type")) {
            // Older native REST clients omitted the media type. They still have to send valid JSON.
            return !mcp && !headers.containsKey("Origin") && !headers.containsKey("Sec-Fetch-Site");
        }
        String type = single(headers, "Content-Type");
        return type != null && JSON_TYPE.matcher(type).matches();
    }

    private JsonObject error(String code, int rpcCode, String message) {
        return mcp ? McpHttpHandler.jsonRpcError(JsonNull.INSTANCE, rpcCode, message)
                : JsonCodec.simpleError(code, message);
    }

    private static void unauthorized(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
        reject(exchange, 401, "UNAUTHORIZED", "Missing or invalid Bearer token.");
    }

    static void reject(HttpExchange exchange, int status, String code, String message) throws IOException {
        JsonCodec.sendJson(exchange, status, JsonCodec.simpleError(code, message));
    }
}
