package com.xnfu.mc_dev_bridge.logging;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.List;

/**
 * Immutable snapshot of a single captured Log4j2 log event.
 */
public record CapturedLogEntry(
        long seq,
        long timestampEpochMs,
        String isoTime,
        String threadName,
        String level,
        int levelInt,
        String loggerName,
        String message,
        String throwableClass,
        String throwableMessage,
        List<String> stackTrace
) {
    // Keep the original constructor and accessor, but format only the entries actually read.
    public String isoTime() {
        return isoTime != null ? isoTime : Instant.ofEpochMilli(timestampEpochMs).toString();
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("seq", seq);
        obj.addProperty("timestampEpochMs", timestampEpochMs);
        obj.addProperty("isoTime", isoTime());
        obj.addProperty("thread", threadName);
        obj.addProperty("level", level);
        obj.addProperty("logger", loggerName);
        obj.addProperty("message", message);
        if (throwableClass != null) {
            obj.addProperty("throwableClass", throwableClass);
        }
        if (throwableMessage != null) {
            obj.addProperty("throwableMessage", throwableMessage);
        }
        if (stackTrace != null && !stackTrace.isEmpty()) {
            JsonArray arr = new JsonArray();
            for (String line : stackTrace) {
                arr.add(line);
            }
            obj.add("stackTrace", arr);
        }
        return obj;
    }
}
