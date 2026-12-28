package com.xnfu.mc_dev_bridge.tool.l2;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.logging.LogRedactor;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.l2.ScenarioPlan.Step;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getBoolean;
import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getInt;
import static com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport.getStringOrNull;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;
import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.strings;

/** Sequential scenario runner. Each request owns its own report and snapshots. */
public final class ScenarioRunTool implements BridgeTool {
    @Override
    public String canonicalName() {
        return "scenario.run";
    }

    @Override
    public String description() {
        return "Run steps with snapshots, assertions and tick waits. Check data.status for PASS/FAIL; use report=failures to return only failures.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.WRITE;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = WorldSerializeSupport.emptyObjectSchema();
        schema.add("required", strings("steps"));
        JsonObject props = schema.getAsJsonObject("properties");
        props.add("name", prop("string", "Scenario name."));
        props.add("dimension", prop("string", "Default dimension for steps."));
        JsonObject steps = prop("array", "Ordered steps. Write steps take the corresponding tool's arguments directly.");
        steps.addProperty("minItems", 1);
        steps.addProperty("maxItems", ScenarioPlan.MAX_STEPS);
        steps.add("items", WorldAssertions.schema(true));
        props.add("steps", steps);
        JsonObject report = prop("string", "Counts cover all executed steps.");
        report.add("enum", strings("full", "failures"));
        report.addProperty("default", "full");
        props.add("report", report);
        props.add("failFast", prop("boolean", "Skip subsequent steps on failure, except steps marked always=true (default false)."));
        props.add("failOnWarn", prop("boolean", "Fail on WARN logs during execution (default false)."));
        props.add("failOnError", prop("boolean", "Fail on ERROR logs during execution (default true)."));
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        ScenarioPlan plan = ScenarioPlan.parse(args);
        // A disallowed command at any index must prevent all earlier writes as well.
        for (Step step : plan.steps()) {
            if ("command.run".equals(step.action())) {
                CommandRunTool.permissionLevel(step.args(), ctx.currentSettings());
            }
        }
        Report report = new Report(plan.failuresOnly());
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (Step step : plan.steps()) {
            chain = chain.thenCompose(ignored -> {
                ctx.checkServerWrite();
                if (plan.failFast() && report.failed && !getBoolean(step.args(), "always", false)) {
                    report.skipped++;
                    return CompletableFuture.completedFuture(null);
                }
                long start = System.nanoTime();
                CompletableFuture<? extends JsonElement> work;
                try {
                    work = runStep(step, ctx, report.snapshots);
                } catch (RuntimeException error) {
                    work = CompletableFuture.failedFuture(error);
                }
                return work.handle((result, error) -> {
                    ctx.checkServerSession();
                    report.record(step, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), result, error);
                    return null;
                });
            });
        }
        return chain.thenApply(ignored -> report.finish(args, ctx));
    }

    private static CompletableFuture<? extends JsonElement> runStep(
            Step step, ToolContext ctx, Map<String, JsonObject> snapshots) {
        JsonObject args = step.args();
        return switch (step.action()) {
            case "wait_ticks" -> {
                int ticks = getInt(args, "ticks", 1);
                yield ctx.waitTicks(ticks).thenApply(doneTick -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("waitedTicks", ticks);
                    out.addProperty("completedAtTick", doneTick);
                    return out;
                });
            }
            case "snapshot" -> ctx.scheduler().supplyServer(server -> {
                ctx.checkServerSession();
                var level = WorldSerializeSupport.resolveDimension(server, getStringOrNull(args, "dimension"));
                var pos = WorldSerializeSupport.parseBlockPos(args.get("pos"), "pos");
                JsonObject snapshot = WorldSerializeSupport.inspectBlock(level, pos, true, true);
                String name = args.get("name").getAsString();
                snapshots.put(name, snapshot);
                JsonObject out = new JsonObject();
                out.addProperty("snapshot", name);
                out.add("data", snapshot);
                return out;
            });
            case "assert", "wait_until" -> WorldAssertions.evaluate(args, ScenarioPlan.name(args, "check"),
                    ctx, snapshots, step.action().equals("wait_until"));
            default -> {
                // The plan maps known write-step aliases to a fixed list of canonical tools.
                BridgeTool tool = ctx.registry().find(step.action())
                        .orElseThrow(() -> BridgeException.notFound("Delegated tool not found: " + step.action()));
                ToolExecutor.checkPermission(tool, ctx.currentSettings());
                tool.validateArguments(args);
                yield tool.execute(args, ctx);
            }
        };
    }

    // A normal future completion is not evidence that the requested operation succeeded.
    private static String failureReason(Step step, JsonObject result) {
        return switch (step.action()) {
            case "command.run" -> getBoolean(result, "succeeded", false) ? null : "COMMAND_FAILED";
            case "structure.place" -> getBoolean(result, "placed", false) ? null : "STRUCTURE_NOT_PLACED";
            case "interact.fake_player" -> "FAIL".equals(getStringOrNull(result, "interactionResult")) ? "INTERACTION_FAILED" : null;
            case "world.set_blocks" -> {
                JsonArray errors = result.getAsJsonArray("errors");
                if (errors == null || errors.isEmpty()) yield null;
                JsonArray blocks = step.args().getAsJsonArray("blocks");
                for (JsonElement error : errors) {
                    JsonObject entry = error.getAsJsonObject();
                    int index = getInt(entry, "index", -1);
                    if (blocks != null && index >= 0 && index < blocks.size()) {
                        entry.add("pos", blocks.get(index).getAsJsonObject().get("pos"));
                    }
                }
                yield "BLOCK_PLACEMENT_FAILED";
            }
            case "snapshot" -> WorldAssertions.loaded(result.getAsJsonObject("data")) ? null : "CHUNK_UNLOADED";
            case "assert", "wait_until" -> getBoolean(result, "passed", false) ? null :
                    (getBoolean(result, "timedOut", false) ? "CONDITION_TIMEOUT" : "ASSERTION_FAILED");
            default -> null;
        };
    }

    private static final class Report {
        final Map<String, JsonObject> snapshots = new HashMap<>();
        final JsonArray steps = new JsonArray();
        final JsonArray assertions = new JsonArray();
        final boolean failuresOnly;
        boolean failed;
        int stepCount;
        int assertionCount;
        int skipped;

        Report(boolean failuresOnly) {
            this.failuresOnly = failuresOnly;
        }

        private void addAssertion(JsonObject assertion) {
            assertionCount++;
            boolean passed = assertion.get("passed").getAsBoolean();
            if (!passed) failed = true;
            if (!failuresOnly || !passed) assertions.add(assertion);
        }

        void record(Step step, long durationMs, JsonElement result, Throwable error) {
            stepCount++;
            JsonObject row = new JsonObject();
            row.addProperty("index", step.index());
            row.addProperty("type", step.type());
            row.addProperty("durationMs", durationMs);
            row.addProperty("executionOk", error == null);
            if (error != null) {
                while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
                if (error instanceof BridgeException be) row.addProperty("code", be.getCode());
                row.addProperty("error", LogRedactor.redact(error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName()));
            } else {
                JsonObject value = result.getAsJsonObject();
                String reason = failureReason(step, value);
                if (reason != null) row.addProperty("error", reason);
                if (step.action().equals("assert") || step.action().equals("wait_until")) {
                    value.addProperty("stepIndex", step.index());
                    addAssertion(value);
                    // The compact report stores large mismatch lists only once, under assertions.
                    if (failuresOnly) row.add("assertion", value.get("assertion"));
                    else row.add("result", value);
                } else {
                    row.add("result", value);
                }
            }
            boolean ok = !row.has("error");
            row.addProperty("ok", ok);
            if (!ok) failed = true;
            if (!failuresOnly || !ok) steps.add(row);
        }

        JsonObject finish(JsonObject args, ToolContext ctx) {
            ctx.checkServerSession();
            var diag = ctx.logBuffer().captureWindowWarningsAndErrors(ctx.startLogSeq(), 0);
            if (getBoolean(args, "failOnError", true) && diag.errorCount() > 0) {
                addAssertion(WorldAssertions.result("no_errors", false, "Captured " + diag.errorCount() + " ERROR log(s)."));
            }
            if (getBoolean(args, "failOnWarn", false) && diag.warnCount() > 0) {
                addAssertion(WorldAssertions.result("no_warnings", false, "Captured " + diag.warnCount() + " WARN log(s)."));
            }
            JsonObject report = new JsonObject();
            String name = getStringOrNull(args, "name");
            report.addProperty("name", name == null || name.isBlank() ? "unnamed_scenario" : name);
            report.addProperty("status", failed ? "FAIL" : "PASS");
            report.addProperty("stepCount", stepCount);
            report.addProperty("skippedCount", skipped);
            report.addProperty("assertionCount", assertionCount);
            report.add("steps", steps);
            report.add("assertions", assertions);
            report.addProperty("warnCount", diag.warnCount());
            report.addProperty("errorCount", diag.errorCount());
            report.addProperty("countsLowerBound", diag.countsLowerBound());
            return report;
        }
    }
}
