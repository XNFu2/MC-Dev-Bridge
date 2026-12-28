package com.xnfu.mc_dev_bridge.tool.l3;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;

/**
 * L3 dynamic Java compilation and execution tool (gated by {@code enableEval=true}).
 * Supports both synchronous returns and asynchronous {@link CompletableFuture} results across ticks.
 */
public final class EvalJavaTool implements BridgeTool {
    private static final Logger LOGGER = LogUtils.getLogger();
    private volatile EvalCompilationCache cache = new EvalCompilationCache(EvalJavaTool.class.getClassLoader());

    /** Swap generations so that even an in-flight compilation cannot repopulate the new cache. */
    public void clearCache() {
        cache = new EvalCompilationCache(EvalJavaTool.class.getClassLoader());
    }

    @Override
    public String canonicalName() {
        return "eval.java";
    }

    @Override
    public String description() {
        return "Compile and execute Java code in-memory on the server/client thread (supports CompletableFuture async returns).";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.EVAL;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("code", prop("string", "Java snippet (or full class when mode=class)."));
        props.add("mode", prop("string", "snippet (default) or class."));
        props.add("className", prop("string", "Fully qualified class name when mode=class."));
        props.add("imports", prop("array", "Additional import statements for snippet mode."));
        props.add("side", prop("string", "Execution thread: server (default), client, or any."));
        props.add("args", prop("object", "Input exposed via ctx.args(). Keep code and imports stable to reuse compiled bytecode."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String code = WorldSerializeSupport.getStringOrNull(args, "code");
        if (code == null || code.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: code"));
        }
        String mode = WorldSerializeSupport.getStringOrNull(args, "mode");
        String normMode = (mode == null || mode.isBlank()) ? "snippet" : mode.trim().toLowerCase(Locale.ROOT);
        String side = WorldSerializeSupport.getStringOrNull(args, "side");
        String normSide = (side == null || side.isBlank()) ? "server" : side.trim().toLowerCase(Locale.ROOT);
        JsonObject evalArgs = args.has("args") && args.get("args").isJsonObject()
                ? args.getAsJsonObject("args")
                : new JsonObject();

        List<String> extraImports = new ArrayList<>();
        if (args.has("imports") && args.get("imports").isJsonArray()) {
            for (JsonElement el : args.getAsJsonArray("imports")) {
                if (el.isJsonPrimitive()) {
                    extraImports.add(el.getAsString());
                }
            }
        }

        if (!"server".equals(normSide) && !"client".equals(normSide) && !"any".equals(normSide)) {
            return CompletableFuture.failedFuture(
                    BridgeException.invalidArgument("Unsupported side: " + normSide + " (expected server|client|any)"));
        }
        String className = null;
        if ("class".equals(normMode)) {
            className = WorldSerializeSupport.getStringOrNull(args, "className");
            if (className == null || className.isBlank()) {
                return CompletableFuture.failedFuture(BridgeException.invalidArgument("mode=class requires 'className'."));
            }
            className = className.trim();
        } else if (!"snippet".equals(normMode)) {
            return CompletableFuture.failedFuture(
                    BridgeException.invalidArgument("Unsupported mode: " + normMode + " (expected snippet or class)"));
        }
        EvalCompilationCache generation = cache;
        try {
            checkEnabled(ctx, generation);
        } catch (BridgeException be) {
            return CompletableFuture.failedFuture(be);
        }
        var source = new EvalCompilationCache.Source(code, className, extraImports);
        return generation.get(source).thenCompose(result -> dispatch(ctx, generation, result, normSide, evalArgs));
    }

    private void checkEnabled(ToolContext ctx, EvalCompilationCache generation) {
        ctx.checkActive();
        var settings = ctx.currentSettings();
        if (!settings.enableBridge() || !settings.enableEval()) {
            throw BridgeException.toolDisabled("Java evaluation is disabled.");
        }
        if (cache != generation) {
            throw new BridgeException("EVAL_INVALIDATED", 409, "Bridge reloaded before invocation. Java code was not run.");
        }
    }

    private CompletableFuture<JsonElement> dispatch(ToolContext ctx, EvalCompilationCache generation,
                                                   EvalCompilationCache.Result result, String side, JsonObject args) {
        checkEnabled(ctx, generation);
        var scheduler = ctx.scheduler();
        CompletableFuture<Object> invocation = switch (side) {
            case "server" -> scheduler.supplyServer(server -> invoke(ctx, generation, result,
                    new EvalContext(server, null, scheduler, args, LOGGER, ctx)));
            case "client" -> scheduler.supplyClient(() -> {
                checkEnabled(ctx, generation);
                Object client = resolveClientInstance(EvalJavaTool.class.getClassLoader());
                return invoke(ctx, generation, result, new EvalContext(scheduler.getServer(), client, scheduler, args, LOGGER, ctx));
            });
            case "any" -> CompletableFuture.supplyAsync(() -> invoke(ctx, generation, result,
                    new EvalContext(scheduler.getServer(), null, scheduler, args, LOGGER, ctx)));
            default -> throw BridgeException.invalidArgument("Unsupported side: " + side);
        };

        return invocation.thenCompose(rawResult -> {
            if (rawResult instanceof CompletableFuture<?> asyncFuture) {
                return asyncFuture.thenApply(resolved -> wrapResult(resolved, result, side, true));
            }
            return CompletableFuture.completedFuture(wrapResult(rawResult, result, side, false));
        });
    }

    private Object invoke(ToolContext ctx, EvalCompilationCache generation,
                          EvalCompilationCache.Result result, EvalContext eval) {
        checkEnabled(ctx, generation);
        try {
            if (eval.server() != null) ctx.checkServerSession();
            return result.compiled().invoke(eval);
        } catch (Throwable ex) {
            throw wrapThrowable(ex);
        }
    }

    private static RuntimeException wrapThrowable(Throwable ex) {
        if (ex instanceof RuntimeException re) {
            return re;
        }
        return new BridgeException("EVAL_EXCEPTION", 500,
                ex.getClass().getName() + (ex.getMessage() != null ? ": " + ex.getMessage() : ""), ex);
    }

    private static Object resolveClientInstance(ClassLoader loader) {
        try {
            Class<?> mcClass = Class.forName("net.minecraft.client.Minecraft", false, loader);
            return mcClass.getMethod("getInstance").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static JsonElement wrapResult(Object value, EvalCompilationCache.Result result, String side, boolean wasAsync) {
        JsonObject out = new JsonObject();
        out.addProperty("compiled", true);
        out.addProperty("cacheHit", result.cacheHit());
        out.addProperty("compileShared", result.shared());
        out.addProperty("compilePhaseMs", result.phaseMs());
        out.addProperty("compileMs", result.cacheHit() || result.shared() ? 0L : result.compiled().compileMs());
        out.addProperty("side", side);
        out.addProperty("async", wasAsync);
        out.addProperty("resultType", value == null ? "null" : value.getClass().getName());
        out.add("result", serializeValue(value, 0));
        return out;
    }

    static JsonElement serializeValue(Object value, int depth) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonElement je) {
            return je;
        }
        if (value instanceof String s) {
            return new com.google.gson.JsonPrimitive(s);
        }
        if (value instanceof Number n) {
            return new com.google.gson.JsonPrimitive(n);
        }
        if (value instanceof Boolean b) {
            return new com.google.gson.JsonPrimitive(b);
        }
        if (value instanceof Character c) {
            return new com.google.gson.JsonPrimitive(c.toString());
        }
        if (depth >= 4) {
            return new com.google.gson.JsonPrimitive(String.valueOf(value));
        }
        if (value instanceof Map<?, ?> map) {
            JsonObject obj = new JsonObject();
            int count = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (count++ >= 200) break;
                obj.add(String.valueOf(e.getKey()), serializeValue(e.getValue(), depth + 1));
            }
            return obj;
        }
        if (value instanceof Collection<?> col) {
            JsonArray arr = new JsonArray();
            int count = 0;
            for (Object item : col) {
                if (count++ >= 200) break;
                arr.add(serializeValue(item, depth + 1));
            }
            return arr;
        }
        if (value.getClass().isArray()) {
            JsonArray arr = new JsonArray();
            int len = Math.min(Array.getLength(value), 200);
            for (int i = 0; i < len; i++) {
                arr.add(serializeValue(Array.get(value, i), depth + 1));
            }
            return arr;
        }
        return new com.google.gson.JsonPrimitive(String.valueOf(value));
    }

}
