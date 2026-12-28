package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.logging.CapturedLogEntry;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolExecutionEnvelope;
import com.xnfu.mc_dev_bridge.tool.l1.LogsQueryTool;
import com.xnfu.mc_dev_bridge.tool.l1.LogsSummaryTool;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

final class LogBufferQueryTest {
    private final LogRingBufferAppender buffer = new LogRingBufferAppender(100);

    private JsonObject run(BridgeTool tool, JsonObject args) {
        ToolContext ctx = new ToolContext(null, null, null, buffer, null, 0, null);
        return tool.execute(args, ctx).join().getAsJsonObject();
    }

    @Test
    void productionAppendPreservesTheEventTimeAndFormatsIsoOnRead() {
        buffer.append(Log4jLogEvent.newBuilder()
                .setLoggerName("sample").setLevel(Level.WARN).setTimeMillis(12345)
                .setMessage(new SimpleMessage("test")).build());
        CapturedLogEntry entry = buffer.query("WARN", null, false, null, 0, 0, 1).entries().getFirst();
        assertEquals(Instant.ofEpochMilli(12345).toString(), entry.isoTime());
        assertEquals(entry.isoTime(), entry.toJson().get("isoTime").getAsString());
    }

    @Test
    void publicationIsOrderedByCommitEvenWhenFormattingFinishesOutOfOrder() throws Exception {
        CountDownLatch formatting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RuntimeException slow = new RuntimeException() {
            @Override
            public String getMessage() {
                formatting.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return "delayed";
            }
        };
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> buffer.recordForTest("ERROR", "mod", "slow", slow));
            try {
                assertTrue(formatting.await(5, TimeUnit.SECONDS));
                assertEquals(0, buffer.currentSeq());
                buffer.recordForTest("WARN", "mod", "fast", null);
                assertEquals(1, buffer.currentSeq());
            } finally {
                release.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
        }
        assertEquals(List.of("fast", "slow"), buffer.query("WARN", null, false, null, 0, 0, 2)
                .entries().stream().map(CapturedLogEntry::message).toList());
        assertEquals(1, buffer.captureWindowWarningsAndErrors(1, 2, 10).errorCount());
    }

    @Test
    void doubleRingPreservesOrderAcrossWrapAndIndependentResize() {
        assertEquals(4000, buffer.warnBufferCapacity());
        buffer.resize(100, 110);
        for (int i = 1; i <= 133; i++) {
            buffer.recordForTest("WARN", "mod", "warning", null);
            buffer.recordForTest("INFO", "mod", "info", null);
        }
        var wrapped = buffer.query("WARN", null, false, null, 0, 0, 300);
        assertEquals(110, wrapped.totalBuffered());
        assertEquals(47, wrapped.oldestSeq());
        assertTrue(wrapped.historyLost());
        assertEquals(265, wrapped.entries().getLast().seq());

        buffer.resize(200, 100);
        buffer.resize(300);
        assertEquals(100, buffer.warnBufferCapacity());
        assertEquals(167, buffer.query(null, null, false, null, 0, 0, 10).oldestSeq());
        var retained = buffer.query("WARN", null, false, null, 65, 0, 2, true);
        assertFalse(retained.historyLost());
        assertEquals(67, retained.oldestSeq());
        assertEquals(69, retained.entries().getLast().seq());
        assertTrue(retained.hasMore());

        var window = buffer.captureWindowWarningsAndErrors(65, 71, 2);
        assertEquals(3, window.warnCount());
        assertEquals(67, window.capturedLogs().getFirst().seq());
        assertTrue(window.truncated());
        assertTrue(buffer.captureWindowWarningsAndErrors(0, 71, 100).truncated());
        assertFalse(buffer.captureWindowWarningsAndErrors(65, 71, 3).truncated());
        assertTrue(buffer.captureWindowWarningsAndErrors(265, 266, 10).capturedLogs().isEmpty());
    }

    @Test
    void evictedErrorsStillFailCurrentChecksAndSampleLimitsDoNotImplyMissingCounts() {
        buffer.resize(100, 100);
        buffer.recordForTest("ERROR", "mod", "before", null);
        long start = buffer.currentSeq();
        buffer.recordForTest("FATAL", "mod", "inside", null);
        long afterError = buffer.currentSeq();
        for (int i = 0; i < 100; i++) buffer.recordForTest("WARN", "mod", "flood", null);

        var lost = buffer.captureWindowWarningsAndErrors(start, 0);
        assertEquals(1, lost.errorCount());
        assertEquals(100, lost.warnCount());
        assertTrue(lost.capturedLogs().isEmpty());
        assertTrue(lost.truncated());
        assertTrue(lost.countsLowerBound());
        var envelope = new ToolExecutionEnvelope(true, "scenario.run", "scenario_run", 0,
                null, null, null, null, null, 200, lost);
        assertTrue(envelope.toJson().getAsJsonObject("diagnostics").get("countsLowerBound").getAsBoolean());

        var later = buffer.captureWindowWarningsAndErrors(afterError, 1);
        assertEquals(0, later.errorCount());
        assertEquals(100, later.warnCount());
        assertTrue(later.truncated());
        assertFalse(later.countsLowerBound());
    }

    @Test
    void resizingPreservesDroppedSeverityWithoutAttributingItToAnUnrelatedWindow() {
        buffer.resize(100, 110);
        buffer.recordForTest("INFO", "mod", "before", null);
        buffer.recordForTest("WARN", "mod", "early", null);
        buffer.recordForTest("INFO", "mod", "gap", null);
        buffer.recordForTest("WARN", "mod", "late", null);
        for (int i = 0; i < 100; i++) buffer.recordForTest("ERROR", "mod", "flood", null);
        buffer.resize(100, 100);
        buffer.resize(100, 200);

        var all = buffer.captureWindowWarningsAndErrors(0, 100);
        assertEquals(2, all.warnCount());
        assertEquals(100, all.errorCount());
        assertEquals(100, all.capturedLogs().size());
        assertTrue(all.countsLowerBound());
        var gap = buffer.captureWindowWarningsAndErrors(2, 3, 1);
        assertEquals(0, gap.warnCount());
        assertEquals(0, gap.errorCount());
        assertEquals(0, buffer.captureWindowWarningsAndErrors(4, 0).warnCount());
        assertFalse(buffer.captureWindowWarningsAndErrors(0, 1, 0).countsLowerBound());
        assertEquals(1, buffer.captureWindowWarningsAndErrors(1, 2, 1).warnCount());
    }

    @Test
    void cursorPagesAcrossSparseFilteredMatchesWithoutSkippingOrRepeatingEntries() {
        for (int i = 1; i <= 8; i++) {
            buffer.recordForTest(i % 2 == 1 ? "WARN" : "INFO", "mod", "id " + i, null);
        }
        LogsQueryTool tool = new LogsQueryTool();
        JsonObject args = new JsonObject();
        args.addProperty("minLevel", "WARN");
        args.addProperty("limit", 2);
        JsonObject tail = run(tool, args);
        assertEquals(5, tail.getAsJsonArray("entries").get(0).getAsJsonObject().get("seq").getAsLong());
        assertTrue(tail.get("hasMore").getAsBoolean());
        assertFalse(tail.has("nextAfterSeq"));

        args.addProperty("order", "oldest");
        args.addProperty("regex", true);
        args.addProperty("keyword", "ID [157]");
        JsonObject page = run(tool, args);
        assertTrue(page.get("hasMore").getAsBoolean());
        assertEquals(5, page.get("nextAfterSeq").getAsLong());
        args.add("afterSeq", page.get("nextAfterSeq"));
        JsonObject last = run(tool, args);
        assertEquals(1, last.get("count").getAsInt());
        assertEquals(7, last.getAsJsonArray("entries").get(0).getAsJsonObject().get("seq").getAsLong());
        assertFalse(last.get("hasMore").getAsBoolean());
        assertEquals(8, last.get("nextAfterSeq").getAsLong());
        args.add("afterSeq", last.get("nextAfterSeq"));
        assertEquals(0, run(tool, args).get("count").getAsInt());
        args.addProperty("order", "unsupported");
        assertThrows(IllegalArgumentException.class, () -> run(tool, args));
    }

    @Test
    void summaryCountsByExactLevelLoggerAndMessageAndSeparatesTruncationCauses() {
        buffer.recordForTest("INFO", "a", "repeat", null);
        buffer.recordForTest("WARN", "a", "repeat", null);
        buffer.recordForTest("ERROR", "a", "repeat", null);
        buffer.recordForTest("WARN", "b", "repeat", null);
        buffer.recordForTest("WARN", "a", "other", null);
        buffer.recordForTest("WARN", "a", "repeat", null);
        LogsSummaryTool tool = new LogsSummaryTool();
        JsonObject args = new JsonObject();
        JsonObject summary = run(tool, args);
        assertEquals(5, summary.get("sampleCount").getAsInt());
        assertEquals(4, summary.get("groupCount").getAsInt());
        assertFalse(summary.get("truncated").getAsBoolean());
        JsonObject top = summary.getAsJsonArray("groups").get(0).getAsJsonObject();
        assertEquals(2, top.get("count").getAsInt());
        assertEquals(2, top.get("firstSeq").getAsLong());
        assertEquals(6, top.get("lastSeq").getAsLong());

        args.addProperty("loggerPrefix", "a");
        args.addProperty("sampleLimit", 3);
        args.addProperty("limit", 1);
        JsonObject sample = run(tool, args);
        assertEquals(3, sample.get("sampleCount").getAsInt());
        assertEquals(3, sample.get("groupCount").getAsInt());
        assertEquals(1, sample.getAsJsonArray("groups").size());
        assertEquals(6, sample.getAsJsonArray("groups").get(0).getAsJsonObject().get("firstSeq").getAsLong());
        assertTrue(sample.get("sampleTruncated").getAsBoolean());
        assertTrue(sample.get("groupsTruncated").getAsBoolean());
        assertTrue(sample.get("truncated").getAsBoolean());
        assertFalse(sample.get("historyLost").getAsBoolean());
    }
}
