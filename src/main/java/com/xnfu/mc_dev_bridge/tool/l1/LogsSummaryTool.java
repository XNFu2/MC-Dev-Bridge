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
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Counts repeated messages in a bounded recent sample without rendering stacks or timestamps. */
public final class LogsSummaryTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "logs.summary";
    }

    @Override
    public String description() {
        return "Group recent logs (default WARN and above) by level, logger and message. "
                + "Check sampleTruncated, groupsTruncated and historyLost before interpreting counts.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = LogsQueryTool.filterSchema();
        JsonObject props = schema.getAsJsonObject("properties");
        props.getAsJsonObject("minLevel").addProperty("default", "WARN");
        props.add("sampleLimit", prop("integer", "Most recent matching entries to count (default and max 500)."));
        props.add("limit", prop("integer", "Most frequent groups to return (default 20, max 100)."));
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        int sampleLimit = Math.clamp(WorldSerializeSupport.getInt(args, "sampleLimit", 500), 1, 500);
        int limit = Math.clamp(WorldSerializeSupport.getInt(args, "limit", 20), 1, 100);
        LogRingBufferAppender.QueryResult result = LogsQueryTool.query(args, ctx, "WARN", sampleLimit, false);

        Map<Key, Group> groups = new HashMap<>();
        for (CapturedLogEntry entry : result.entries()) {
            Key key = new Key(entry.level(), entry.loggerName(), entry.message());
            groups.computeIfAbsent(key, ignored -> new Group(entry)).add(entry.seq());
        }
        JsonArray top = new JsonArray();
        groups.values().stream()
                .sorted(Comparator.comparingInt((Group g) -> g.count).thenComparingLong(g -> g.lastSeq).reversed())
                .limit(limit)
                .forEach(group -> top.add(group.toJson()));

        JsonObject out = LogsQueryTool.metadata(result);
        out.addProperty("sampleCount", result.entries().size());
        out.addProperty("sampleLimit", sampleLimit);
        out.addProperty("sampleTruncated", result.hasMore());
        out.addProperty("groupCount", groups.size());
        out.addProperty("groupsTruncated", groups.size() > limit);
        out.addProperty("truncated", result.historyLost() || result.hasMore() || groups.size() > limit);
        out.add("groups", top);
        return CompletableFuture.completedFuture(out);
    }

    private record Key(String level, String logger, String message) {}

    private static final class Group {
        private final CapturedLogEntry first;
        private int count;
        private long lastSeq;

        Group(CapturedLogEntry first) {
            this.first = first;
        }

        void add(long seq) {
            count++;
            lastSeq = seq;
        }

        JsonObject toJson() {
            JsonObject out = new JsonObject();
            out.addProperty("level", first.level());
            out.addProperty("logger", first.loggerName());
            out.addProperty("message", first.message());
            out.addProperty("count", count);
            out.addProperty("firstSeq", first.seq());
            out.addProperty("lastSeq", lastSeq);
            return out;
        }
    }
}
