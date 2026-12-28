package com.xnfu.mc_dev_bridge.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.logging.CapturedLogEntry;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;

/**
 * Unified response envelope shared by MCP structuredContent and REST API responses.
 */
public record ToolExecutionEnvelope(
        boolean ok,
        String tool,
        String mcpName,
        long executionMs,
        Long tickStart,
        Long tickEnd,
        JsonElement data,
        String errorCode,
        String errorMessage,
        JsonElement errorDetails,
        int httpStatus,
        LogRingBufferAppender.WindowDiagnostics diagnostics
) {
    public ToolExecutionEnvelope(
            boolean ok,
            String tool,
            String mcpName,
            long executionMs,
            Long tickStart,
            Long tickEnd,
            JsonElement data,
            String errorCode,
            String errorMessage,
            int httpStatus,
            LogRingBufferAppender.WindowDiagnostics diagnostics
    ) {
        this(ok, tool, mcpName, executionMs, tickStart, tickEnd, data, errorCode, errorMessage, null, httpStatus, diagnostics);
    }

    public JsonObject toJson() {
        JsonObject root = new JsonObject();
        root.addProperty("ok", ok);
        root.addProperty("tool", tool);
        root.addProperty("mcpName", mcpName);
        root.addProperty("executionMs", executionMs);
        if (tickStart != null) {
            root.addProperty("tickStart", tickStart);
        } else {
            root.add("tickStart", JsonNull.INSTANCE);
        }
        if (tickEnd != null) {
            root.addProperty("tickEnd", tickEnd);
        } else {
            root.add("tickEnd", JsonNull.INSTANCE);
        }
        root.add("data", data != null ? data : JsonNull.INSTANCE);

        if (ok) {
            root.add("error", JsonNull.INSTANCE);
        } else {
            JsonObject err = new JsonObject();
            err.addProperty("code", errorCode != null ? errorCode : "INTERNAL_ERROR");
            err.addProperty("message", errorMessage != null ? errorMessage : "Unknown error");
            if (errorDetails != null && !errorDetails.isJsonNull()) {
                err.add("details", errorDetails);
            }
            root.add("error", err);
        }

        JsonObject diag = new JsonObject();
        LogRingBufferAppender.WindowDiagnostics d = diagnostics != null
                ? diagnostics
                : LogRingBufferAppender.WindowDiagnostics.empty();
        diag.addProperty("warnCount", d.warnCount());
        diag.addProperty("errorCount", d.errorCount());
        diag.addProperty("countsLowerBound", d.countsLowerBound());
        diag.addProperty("truncated", d.truncated());
        JsonArray logs = new JsonArray();
        for (CapturedLogEntry entry : d.capturedLogs()) {
            logs.add(entry.toJson());
        }
        diag.add("capturedLogs", logs);
        root.add("diagnostics", diag);
        return root;
    }
}
