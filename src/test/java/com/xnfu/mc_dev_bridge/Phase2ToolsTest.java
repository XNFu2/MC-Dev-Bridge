package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import com.xnfu.mc_dev_bridge.tool.l3.EvalContext;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJavaTool;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJsTool;
import com.xnfu.mc_dev_bridge.tool.l3.InMemoryJavaCompiler;
import com.xnfu.mc_dev_bridge.tool.l3.ReflectInspectTool;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

final class Phase2ToolsTest {
    public static volatile boolean SENTINEL_INITIALIZED = false;

    private static BridgeConfig.BridgeSettings withEval() {
        BridgeConfig.BridgeSettings d = BridgeConfig.BridgeSettings.defaults();
        return new BridgeConfig.BridgeSettings(
                true, true, true, d.port(), true, d.defaultTimeoutMs(), d.logBufferCapacity(),
                d.maxConcurrentRequests(), d.structureDir(), d.screenshotDir(), false, true
        );
    }

    public static final class ClinitSentinel {
        public static final String CONST_VALUE = "hello-reflect";

        static {
            SENTINEL_INITIALIZED = true;
        }

        public String greet(String name) {
            return "hi " + name;
        }
    }

    @Test
    void reflectInspectDoesNotTriggerStaticInitialization() {
        SENTINEL_INITIALIZED = false;
        ReflectInspectTool tool = new ReflectInspectTool();
        JsonObject result = tool.inspectClass(ClinitSentinel.class.getName(), false, true, false, null);

        assertFalse(SENTINEL_INITIALIZED, "reflect.inspect must not trigger <clinit>!");
        assertEquals("class", result.get("kind").getAsString());
        assertTrue(result.get("methods").toString().contains("greet"));
        assertTrue(result.get("fields").toString().contains("CONST_VALUE"));

        JsonObject filtered = tool.inspectClass(ClinitSentinel.class.getName(), false, true, false, "greet");
        assertEquals(0, filtered.get("fieldCount").getAsInt());
        assertEquals(1, filtered.get("methodCount").getAsInt());
    }

    @Test
    void inMemoryCompilerRunsSyncAndAsyncSnippets(@TempDir Path tempDir) throws Throwable {
        assertTrue(InMemoryJavaCompiler.isAvailable(), "JDK JavaCompiler should be available in dev test env");
        EvalContext evalCtx = new EvalContext(null, null, null, new JsonObject(), LoggerFactory.getLogger("test"));

        // Single expression snippet
        InMemoryJavaCompiler.CompiledEval expr = InMemoryJavaCompiler.compileSnippet("20 + 22", List.of(), Phase2ToolsTest.class.getClassLoader());
        assertEquals(42, expr.invoke(evalCtx));

        // Multi-line snippet with return
        InMemoryJavaCompiler.CompiledEval block = InMemoryJavaCompiler.compileSnippet(
                "String s = \"bridge\";\nreturn s.toUpperCase() + \"!\";",
                List.of(),
                Phase2ToolsTest.class.getClassLoader()
        );
        assertEquals("BRIDGE!", block.invoke(evalCtx));

        // Async CompletableFuture return via EvalJavaTool
        EvalJavaTool tool = new EvalJavaTool();
        ToolContext tc = new ToolContext(
                withEval(),
                tempDir,
                new DualSideScheduler(new TickDelayScheduler()),
                new LogRingBufferAppender(100),
                new ToolRegistry(),
                0L,
                null
        );
        JsonObject args = new JsonObject();
        args.addProperty("side", "any");
        args.addProperty("code", "return CompletableFuture.supplyAsync(() -> \"async-ok\");");
        JsonObject res = tool.execute(args, tc).get().getAsJsonObject();
        assertTrue(res.get("compiled").getAsBoolean());
        assertTrue(res.get("async").getAsBoolean());
        assertEquals("async-ok", res.get("result").getAsString());
        assertFalse(res.get("cacheHit").getAsBoolean());
        JsonObject hit = tool.execute(args, tc).get().getAsJsonObject();
        assertTrue(hit.get("cacheHit").getAsBoolean());
        assertEquals(0L, hit.get("compileMs").getAsLong());
        assertEquals("async-ok", hit.get("result").getAsString());
    }

    @Test
    void reusesBytecodeButNeverArgsOrStaticFieldsAndRejectsStaleWork(@TempDir Path tempDir) throws Exception {
        EvalJavaTool tool = new EvalJavaTool();
        var scheduler = new DualSideScheduler(new TickDelayScheduler());
        var ctx = new ToolContext(withEval(), tempDir, scheduler,
                new LogRingBufferAppender(100), new ToolRegistry(), 0L, null);
        JsonObject request = new JsonObject();
        request.addProperty("side", "any");
        request.addProperty("mode", "class");
        request.addProperty("className", "bridge.test.Counter");
        request.addProperty("code", """
                package bridge.test;
                import com.xnfu.mc_dev_bridge.tool.l3.EvalContext;
                public final class Counter {
                    private static int calls = 0;
                    public static int eval(EvalContext ctx) {
                        return ++calls + ctx.args().get("i").getAsInt();
                    }
                }
                """);
        var input = new JsonObject();
        request.add("args", input);
        for (int i = 0; i < 13; ++i) {
            input.addProperty("i", i);
            var result = tool.execute(request, ctx).get().getAsJsonObject();
            assertEquals(i > 0, result.get("cacheHit").getAsBoolean());
            assertEquals(i + 1, result.get("result").getAsInt());
        }
        var disabled = new ToolContext(BridgeConfig.BridgeSettings.defaults(), tempDir,
                scheduler, ctx.logBuffer(), ctx.registry(), 0L, null);
        var denied = assertThrows(ExecutionException.class, () -> tool.execute(request, disabled).get());
        assertEquals("TOOL_DISABLED", ((BridgeException) denied.getCause()).getCode());

        var pending = new AtomicReference<Runnable>();
        scheduler.registerClientExecutor(new DualSideScheduler.ClientExecutor() {
            @Override
            public <T> CompletableFuture<T> submit(Callable<T> task) {
                var future = new CompletableFuture<T>();
                pending.set(() -> {
                    try {
                        future.complete(task.call());
                    } catch (Throwable ex) {
                        future.completeExceptionally(ex);
                    }
                });
                return future;
            }
        });
        request.addProperty("side", "client");
        var queued = tool.execute(request, ctx);
        tool.clearCache();
        pending.get().run();
        var stale = assertThrows(ExecutionException.class, queued::get);
        assertEquals("EVAL_INVALIDATED", ((BridgeException) stale.getCause()).getCode());
        request.addProperty("side", "any");
        assertFalse(tool.execute(request, ctx).get().getAsJsonObject().get("cacheHit").getAsBoolean());
    }

    @Test
    void inMemoryCompilerReportsStructuredCompileErrors() {
        InMemoryJavaCompiler.CompileFailedException ex = assertThrows(
                InMemoryJavaCompiler.CompileFailedException.class,
                () -> InMemoryJavaCompiler.compileSnippet("int x = \"not-an-int\"; return x;", List.of(), Phase2ToolsTest.class.getClassLoader())
        );
        JsonObject diag = ex.getDiagnosticsJson();
        assertTrue(diag.getAsJsonArray("errors").size() >= 1);
        assertTrue(diag.getAsJsonArray("errors").get(0).getAsJsonObject().get("line").getAsLong() > 0);
    }

    @Test
    void toolExecutorExposesStructuredCompileErrorDetails(@TempDir Path tempDir) {
        com.xnfu.mc_dev_bridge.tool.ToolRegistry registry = new com.xnfu.mc_dev_bridge.tool.ToolRegistry();
        registry.register(new EvalJavaTool());
        BridgeConfig.BridgeSettings evalOn = withEval();
        com.xnfu.mc_dev_bridge.tool.ToolExecutor exec = new com.xnfu.mc_dev_bridge.tool.ToolExecutor(
                registry, new DualSideScheduler(new TickDelayScheduler()), new LogRingBufferAppender(100), tempDir, () -> evalOn
        );
        JsonObject args = new JsonObject();
        args.addProperty("side", "any");
        args.addProperty("code", "int broken = \"bad\"; return broken;");
        var env = exec.executeBlocking("eval.java", args, 5000);
        assertFalse(env.ok());
        assertEquals(400, env.httpStatus());
        assertEquals("COMPILE_ERROR", env.errorCode());
        JsonObject errObj = env.toJson().getAsJsonObject("error");
        assertTrue(errObj.has("details"));
        assertTrue(errObj.getAsJsonObject("details").getAsJsonArray("errors").size() >= 1);
        assertTrue(errObj.getAsJsonObject("details").has("numberedSource"));
    }

    @Test
    void evalJsJsonToJavaConvertsNestedStructures() {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", "hammer");
        obj.addProperty("count", 3);
        obj.addProperty("ok", true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> mapped = (java.util.Map<String, Object>) EvalJsTool.jsonToJava(obj);
        assertEquals("hammer", mapped.get("name"));
        assertEquals(3.0, mapped.get("count"));
        assertEquals(true, mapped.get("ok"));
    }

    @Test
    void evalJsReturnsNotAvailableWithoutRhino(@TempDir Path tempDir) {
        assertFalse(EvalJsTool.isRhinoAvailable());
        EvalJsTool tool = new EvalJsTool();
        ToolContext tc = new ToolContext(
                BridgeConfig.BridgeSettings.defaults(),
                tempDir,
                new DualSideScheduler(new TickDelayScheduler()),
                new LogRingBufferAppender(100),
                new ToolRegistry(),
                0L,
                null
        );
        JsonObject args = new JsonObject();
        args.addProperty("code", "1 + 1");
        CompletableFuture<?> future = tool.execute(args, tc);
        ExecutionException ex = assertThrows(ExecutionException.class, future::get);
        assertTrue(ex.getCause() instanceof BridgeException);
        assertEquals("NOT_AVAILABLE", ((BridgeException) ex.getCause()).getCode());
    }
}
