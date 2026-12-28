package com.xnfu.mc_dev_bridge.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolExecutionEnvelope;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * REST JSON API handler mounted at {@code /api/}.
 */
public final class RestApiHandler extends GuardedHttpHandler {
    private final ToolRegistry registry;
    private final ToolExecutor executor;
    private final Supplier<BridgeConfig.BridgeSettings> settingsSupplier;

    public RestApiHandler(
            AuthService authService,
            ToolRegistry registry,
            ToolExecutor executor,
            Supplier<BridgeConfig.BridgeSettings> settingsSupplier
    ) {
        super(authService, false);
        this.registry = registry;
        this.executor = executor;
        this.settingsSupplier = settingsSupplier;
    }

    @Override
    void dispatch(HttpExchange exchange, String path, JsonObject body, BooleanSupplier authorization) throws IOException {
        if ("/api/health".equals(path)) {
            JsonObject health = new JsonObject();
            health.addProperty("ok", true);
            health.addProperty("service", "mc_dev_bridge");
            JsonCodec.sendJson(exchange, 200, health);
            return;
        }
        if ("/api/tools".equals(path)) {
            handleListTools(exchange);
            return;
        }
        if (path.startsWith("/api/tools/")) {
            String toolName = path.substring("/api/tools/".length());
            ToolExecutionEnvelope envelope = executor.executeBlocking(toolName, body, null, authorization);
            JsonCodec.sendJson(exchange, envelope.httpStatus(), envelope.toJson());
            return;
        }

        String query = exchange.getRequestURI().getRawQuery();
        if ("/api/runtime/info".equals(path)) {
            Map<String, String> q = parseQuery(query);
            JsonObject args = new JsonObject();
            if (q.containsKey("includeMods")) {
                args.addProperty("includeMods", Boolean.parseBoolean(q.get("includeMods")));
            }
            ToolExecutionEnvelope env = executor.executeBlocking("runtime.info", args, null, authorization);
            JsonCodec.sendJson(exchange, env.httpStatus(), env.toJson());
            return;
        }

        if ("/api/logs".equals(path)) {
            Map<String, String> q = parseQuery(query);
            JsonObject args = new JsonObject();
            if (q.containsKey("minLevel")) args.addProperty("minLevel", q.get("minLevel"));
            if (q.containsKey("order")) args.addProperty("order", q.get("order"));
            if (q.containsKey("keyword")) args.addProperty("keyword", q.get("keyword"));
            if (q.containsKey("loggerPrefix")) args.addProperty("loggerPrefix", q.get("loggerPrefix"));
            if (q.containsKey("regex")) args.addProperty("regex", Boolean.parseBoolean(q.get("regex")));
            if (q.containsKey("afterSeq")) {
                try { args.addProperty("afterSeq", Long.parseLong(q.get("afterSeq"))); } catch (NumberFormatException ignored) {}
            }
            if (q.containsKey("sinceEpochMs")) {
                try { args.addProperty("sinceEpochMs", Long.parseLong(q.get("sinceEpochMs"))); } catch (NumberFormatException ignored) {}
            }
            if (q.containsKey("limit")) {
                try { args.addProperty("limit", Integer.parseInt(q.get("limit"))); } catch (NumberFormatException ignored) {}
            }
            ToolExecutionEnvelope env = executor.executeBlocking("logs.query", args, null, authorization);
            JsonCodec.sendJson(exchange, env.httpStatus(), env.toJson());
            return;
        }
    }

    private void handleListTools(HttpExchange exchange) throws IOException {
        BridgeConfig.BridgeSettings settings = settingsSupplier.get();
        JsonArray list = new JsonArray();
        for (BridgeTool tool : registry.listAll()) {
            JsonObject item = new JsonObject();
            item.addProperty("canonicalName", tool.canonicalName());
            item.addProperty("mcpName", tool.mcpName());
            item.addProperty("accessLevel", tool.accessLevel().name());
            item.addProperty("enabled", ToolExecutor.isToolEnabled(tool, settings));
            item.addProperty("description", tool.description());
            item.add("inputSchema", tool.requestSchema());
            list.add(item);
        }
        JsonObject root = new JsonObject();
        root.addProperty("ok", true);
        root.add("tools", list);
        JsonCodec.sendJson(exchange, 200, root);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }
}
