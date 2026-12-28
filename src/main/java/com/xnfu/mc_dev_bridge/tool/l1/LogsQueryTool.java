package com.xnfu.mc_dev_bridge.tool.l1;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.logging.CapturedLogEntry;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;

/**
 * L1 observation tool: queries the in-memory Log4j2 ring buffer by level, keyword/regex, logger, or time/seq window.
 */
public final class LogsQueryTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "logs.query";
    }

    @Override
    public String description() {
        return "Query recent Log4j2 entries and stack traces from the ring buffer.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = filterSchema();
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("limit", prop("integer", "Maximum number of entries to return (default 100, max 500)."));
        JsonObject order = prop("string", "Choose the latest (default) or oldest page. For incremental reads use oldest and pass nextAfterSeq as afterSeq.");
        JsonArray modes = new JsonArray();
        modes.add("latest");
        modes.add("oldest");
        order.add("enum", modes);
        order.addProperty("default", "latest");
        props.add("order", order);
        return schema;
    }

    static JsonObject filterSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();

        props.add("minLevel", prop("string", "Minimum log level: TRACE, DEBUG, INFO, WARN, ERROR, FATAL."));
        props.add("keyword", prop("string", "Substring or regex pattern to match message/logger/throwable."));
        props.add("regex", prop("boolean", "Treat keyword as a regular expression."));
        props.add("loggerPrefix", prop("string", "Filter by logger name prefix."));
        props.add("afterSeq", prop("integer", "Only return entries with seq > afterSeq."));
        props.add("sinceEpochMs", prop("integer", "Only return entries with timestamp >= sinceEpochMs."));

        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String order = WorldSerializeSupport.getStringOrNull(args, "order");
        boolean oldestFirst = "oldest".equalsIgnoreCase(order);
        if (order != null && !oldestFirst && !"latest".equalsIgnoreCase(order)) {
            throw new IllegalArgumentException("order must be latest or oldest.");
        }
        int limit = WorldSerializeSupport.getInt(args, "limit", 100);
        LogRingBufferAppender.QueryResult result = query(args, ctx, null, limit, oldestFirst);
        JsonObject out = metadata(result);
        out.addProperty("hasMore", result.hasMore());
        if (oldestFirst) {
            out.addProperty("nextAfterSeq", result.hasMore() ? result.entries().getLast().seq() : result.latestSeq());
        }
        out.addProperty("count", result.entries().size());
        JsonArray arr = new JsonArray();
        for (CapturedLogEntry entry : result.entries()) {
            arr.add(entry.toJson());
        }
        out.add("entries", arr);
        return CompletableFuture.completedFuture(out);
    }

    static LogRingBufferAppender.QueryResult query(JsonObject args, ToolContext ctx, String defaultLevel,
                                                   int limit, boolean oldestFirst) {
        String minLevel = WorldSerializeSupport.getStringOrNull(args, "minLevel");
        if (minLevel == null || minLevel.isBlank()) {
            minLevel = defaultLevel;
        }
        String keyword = WorldSerializeSupport.getStringOrNull(args, "keyword");
        boolean regex = WorldSerializeSupport.getBoolean(args, "regex", false);
        String loggerPrefix = WorldSerializeSupport.getStringOrNull(args, "loggerPrefix");
        long afterSeq = WorldSerializeSupport.getLong(args, "afterSeq", 0L);
        long sinceEpochMs = WorldSerializeSupport.getLong(args, "sinceEpochMs", 0L);
        return ctx.logBuffer().query(
                minLevel, keyword, regex, loggerPrefix, afterSeq, sinceEpochMs, limit, oldestFirst
        );
    }

    static JsonObject metadata(LogRingBufferAppender.QueryResult result) {
        JsonObject out = new JsonObject();
        out.addProperty("latestSeq", result.latestSeq());
        out.addProperty("oldestSeq", result.oldestSeq());
        out.addProperty("totalBuffered", result.totalBuffered());
        out.addProperty("historyLost", result.historyLost());
        return out;
    }

}
