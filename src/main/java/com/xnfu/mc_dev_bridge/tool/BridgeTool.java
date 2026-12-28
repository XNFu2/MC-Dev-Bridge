package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.concurrent.CompletableFuture;

/**
 * Contract for all MC Dev Bridge tools exposed via MCP and REST.
 */
public interface BridgeTool {
    /**
     * Canonical dot-separated tool name (e.g. {@code world.inspect}).
     */
    String canonicalName();

    /**
     * MCP-safe tool name matching {@code ^[a-zA-Z0-9_-]{1,64}$}.
     */
    default String mcpName() {
        return canonicalName().replace('.', '_');
    }

    String description();

    ToolAccessLevel accessLevel();

    JsonObject inputSchema();

    /** Complete public schema, shared by the REST and MCP tool lists. */
    default JsonObject requestSchema() {
        return ToolSchemas.request(canonicalName(), inputSchema());
    }

    /** Cheap preflight only. Tool-specific parsing and semantic checks remain in execute. */
    default void validateArguments(JsonObject args) {
        ToolSchemas.validate(canonicalName(), args);
    }

    CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx);
}
