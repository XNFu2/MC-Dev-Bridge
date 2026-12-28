package com.xnfu.mc_dev_bridge.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolExecutionEnvelope;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Native MCP Streamable HTTP handler (JSON-RPC 2.0, protocol version 2025-03-26) mounted at {@code /mcp}.
 */
public final class McpHttpHandler extends GuardedHttpHandler {
    public static final String PROTOCOL_VERSION = "2025-03-26";
    public static final String SESSION_HEADER = "Mcp-Session-Id";

    private final ToolRegistry registry;
    private final ToolExecutor executor;
    private final Supplier<BridgeConfig.BridgeSettings> settingsSupplier;
    private final String serverVersion;
    private final McpSessions sessions = new McpSessions(System::nanoTime);

    public McpHttpHandler(
            AuthService authService,
            ToolRegistry registry,
            ToolExecutor executor,
            Supplier<BridgeConfig.BridgeSettings> settingsSupplier,
            String serverVersion
    ) {
        super(authService, true);
        this.registry = registry;
        this.executor = executor;
        this.settingsSupplier = settingsSupplier;
        this.serverVersion = serverVersion;
    }

    @Override
    void dispatch(HttpExchange exchange, String path, JsonObject req, BooleanSupplier authorization) throws IOException {
        boolean close = "DELETE".equals(exchange.getRequestMethod());
        if (close || exchange.getRequestHeaders().containsKey(SESSION_HEADER)) {
            String sessionId = single(exchange.getRequestHeaders(), SESSION_HEADER);
            if (sessionId == null || sessionId.isBlank()) {
                reject(exchange, 400, "INVALID_SESSION", "Expected a single Mcp-Session-Id.");
                return;
            }
            if (!sessions.accept(sessionId, close)) {
                reject(exchange, 404, "SESSION_NOT_FOUND", "Session unavailable. Initialize a new session.");
                return;
            }
        }
        if (close) {
            JsonCodec.sendEmpty(exchange, 204);
            return;
        }

        JsonElement id = req.get("id");
        if (!string(req.get("jsonrpc")) || !"2.0".equals(req.get("jsonrpc").getAsString())
                || !string(req.get("method")) || req.get("method").getAsString().isBlank()
                || (id != null && !(string(id) || (id.isJsonPrimitive() && id.getAsJsonPrimitive().isNumber())))
                || (req.has("params") && !req.get("params").isJsonObject())) {
            JsonCodec.sendJson(exchange, 400, jsonRpcError(JsonNull.INSTANCE, -32600, "Expected a JSON-RPC 2.0 request."));
            return;
        }
        String rpcMethod = req.get("method").getAsString();
        JsonObject params = req.has("params") ? req.getAsJsonObject("params") : new JsonObject();

        // Notifications have no id and return 202 Accepted with empty body.
        if (id == null && rpcMethod.startsWith("notifications/")) {
            JsonCodec.sendEmpty(exchange, 202);
            return;
        }
        if (id == null) {
            JsonCodec.sendJson(exchange, 400, jsonRpcError(JsonNull.INSTANCE, -32600, "A request id is required."));
            return;
        }

        switch (rpcMethod) {
            case "initialize" -> handleInitialize(exchange, id, authorization);
            case "ping" -> JsonCodec.sendJson(exchange, 200, jsonRpcResult(id, new JsonObject()));
            case "tools/list" -> handleToolsList(exchange, id);
            case "tools/call" -> handleToolsCall(exchange, id, params, authorization);
            case "notifications/initialized" -> JsonCodec.sendEmpty(exchange, 202);
            default -> JsonCodec.sendJson(exchange, 200, jsonRpcError(id, -32601, "Method not found."));
        }
    }

    private void handleInitialize(HttpExchange exchange, JsonElement id, BooleanSupplier authorization) throws IOException {
        exchange.getResponseHeaders().set(SESSION_HEADER, sessions.create(authorization));

        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", PROTOCOL_VERSION);

        JsonObject capabilities = new JsonObject();
        JsonObject toolsCap = new JsonObject();
        toolsCap.addProperty("listChanged", false);
        capabilities.add("tools", toolsCap);
        result.add("capabilities", capabilities);

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "mc_dev_bridge");
        serverInfo.addProperty("version", serverVersion);
        result.add("serverInfo", serverInfo);

        JsonCodec.sendJson(exchange, 200, jsonRpcResult(id, result));
    }

    private void handleToolsList(HttpExchange exchange, JsonElement id) throws IOException {
        BridgeConfig.BridgeSettings settings = settingsSupplier.get();
        JsonArray toolsArray = new JsonArray();
        for (BridgeTool tool : registry.listAll()) {
            JsonObject entry = new JsonObject();
            // Expose underscore MCP-safe names so strict MCP clients accept every tool.
            entry.addProperty("name", tool.mcpName());
            String desc = tool.description();
            if (!ToolExecutor.isToolEnabled(tool, settings)) {
                desc = "[DISABLED by config] " + desc;
            }
            entry.addProperty("description", desc);
            entry.add("inputSchema", tool.requestSchema());
            toolsArray.add(entry);
        }
        JsonObject result = new JsonObject();
        result.add("tools", toolsArray);
        JsonCodec.sendJson(exchange, 200, jsonRpcResult(id, result));
    }

    private void handleToolsCall(HttpExchange exchange, JsonElement id, JsonObject params,
                                 BooleanSupplier authorization) throws IOException {
        String toolName = string(params.get("name"))
                ? params.get("name").getAsString()
                : null;
        if (toolName == null || !toolName.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,63}")
                || (params.has("arguments") && !params.get("arguments").isJsonObject())) {
            JsonCodec.sendJson(exchange, 200, jsonRpcError(id, -32602, "Expected a tool name and optional argument object."));
            return;
        }
        JsonObject arguments = params.has("arguments")
                ? params.getAsJsonObject("arguments")
                : new JsonObject();

        ToolExecutionEnvelope envelope = executor.executeBlocking(toolName, arguments, null, authorization);
        JsonObject envelopeJson = envelope.toJson();

        String inlineImageBase64 = null;
        String inlineImageMime = "image/png";
        JsonObject textEnvelopeJson = envelopeJson;
        if (envelope.ok() && envelope.data() != null && envelope.data().isJsonObject()) {
            JsonObject dataObj = envelope.data().getAsJsonObject();
            String foundKey = dataObj.has("imageBase64") ? "imageBase64"
                    : (dataObj.has("_mcpImageBase64") ? "_mcpImageBase64" : null);
            if (foundKey != null && dataObj.get(foundKey).isJsonPrimitive()) {
                inlineImageBase64 = dataObj.get(foundKey).getAsString();
                if (dataObj.has("mimeType") && dataObj.get("mimeType").isJsonPrimitive()) {
                    inlineImageMime = dataObj.get("mimeType").getAsString();
                }
                // Keep structuredContent compact in MCP text block (avoid duplicating large base64 strings).
                textEnvelopeJson = envelopeJson.deepCopy();
                textEnvelopeJson.getAsJsonObject("data").remove(foundKey);
            }
        }

        JsonArray content = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", JsonCodec.GSON.toJson(textEnvelopeJson));
        content.add(textPart);

        if (inlineImageBase64 != null && !inlineImageBase64.isEmpty()) {
            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "image");
            imagePart.addProperty("mimeType", inlineImageMime);
            imagePart.addProperty("data", inlineImageBase64);
            content.add(imagePart);
        }

        JsonObject result = new JsonObject();
        result.addProperty("isError", !envelope.ok());
        result.add("content", content);
        result.add("structuredContent", textEnvelopeJson);

        JsonCodec.sendJson(exchange, 200, jsonRpcResult(id, result));
    }

    private static boolean string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static JsonObject jsonRpcResult(JsonElement id, JsonElement result) {
        JsonObject root = new JsonObject();
        root.addProperty("jsonrpc", "2.0");
        root.add("id", id != null ? id : JsonNull.INSTANCE);
        root.add("result", result);
        return root;
    }

    static JsonObject jsonRpcError(JsonElement id, int code, String message) {
        JsonObject root = new JsonObject();
        root.addProperty("jsonrpc", "2.0");
        root.add("id", id != null ? id : JsonNull.INSTANCE);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message != null ? message : "Error");
        root.add("error", err);
        return root;
    }
}
