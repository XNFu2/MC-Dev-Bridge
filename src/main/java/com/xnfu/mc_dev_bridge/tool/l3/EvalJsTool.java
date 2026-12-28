package com.xnfu.mc_dev_bridge.tool.l3;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.logging.LogUtils;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

/**
 * Optional soft-compat JavaScript evaluator using KubeJS / Rhino via pure reflection.
 * Supports both modern Rhino 2101.x ({@code new ContextFactory().enter()}) and legacy static {@code Context.enter()}.
 * Zero hard dependency: gracefully returns {@code NOT_AVAILABLE} when Rhino is absent.
 */
public final class EvalJsTool implements BridgeTool {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String RHINO_CONTEXT_CLASS = "dev.latvian.mods.rhino.Context";
    private static final String RHINO_CONTEXT_FACTORY_CLASS = "dev.latvian.mods.rhino.ContextFactory";
    private static final String RHINO_SCRIPTABLE_CLASS = "dev.latvian.mods.rhino.Scriptable";
    private static final String RHINO_SCRIPTABLE_OBJECT_CLASS = "dev.latvian.mods.rhino.ScriptableObject";
    private static final String RHINO_WRAPPER_CLASS = "dev.latvian.mods.rhino.Wrapper";

    public static boolean isRhinoAvailable() {
        try {
            Class.forName(RHINO_CONTEXT_CLASS, false, EvalJsTool.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    @Override
    public String canonicalName() {
        return "eval.js";
    }

    @Override
    public String description() {
        return "Optional soft-compat JavaScript evaluation when KubeJS / Rhino is loaded (injects ctx, server, args).";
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
        props.add("code", prop("string", "JavaScript expression or statements."));
        props.add("side", prop("string", "server (default), client, or any."));
        props.add("args", prop("object", "Optional JSON args exposed to script as 'args'."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        if (!isRhinoAvailable()) {
            return CompletableFuture.failedFuture(new BridgeException(
                    "NOT_AVAILABLE",
                    409,
                    "KubeJS / Rhino runtime is not loaded in this instance."
            ));
        }
        String code = WorldSerializeSupport.getStringOrNull(args, "code");
        if (code == null || code.isBlank()) {
            return CompletableFuture.failedFuture(BridgeException.invalidArgument("Missing required field: code"));
        }
        String side = WorldSerializeSupport.getStringOrNull(args, "side");
        String normSide = (side == null || side.isBlank()) ? "server" : side.trim().toLowerCase(Locale.ROOT);
        JsonObject evalArgs = args.has("args") && args.get("args").isJsonObject()
                ? args.getAsJsonObject("args")
                : new JsonObject();

        CompletableFuture<Object> invocation = switch (normSide) {
            case "server" -> ctx.scheduler().supplyServer(server -> invokeRhino(code, server, null, evalArgs, ctx));
            case "client" -> ctx.scheduler().supplyClient(() ->
                    invokeRhino(code, ctx.scheduler().getServer(), resolveClientInstance(), evalArgs, ctx));
            case "any" -> CompletableFuture.supplyAsync(() ->
                    invokeRhino(code, ctx.scheduler().getServer(), null, evalArgs, ctx));
            default -> CompletableFuture.failedFuture(BridgeException.invalidArgument("Unsupported side: " + normSide));
        };

        return invocation.thenCompose(raw -> {
            if (raw instanceof CompletableFuture<?> asyncFuture) {
                return asyncFuture.thenApply(resolved -> wrapResult(resolved, true));
            }
            return CompletableFuture.completedFuture(wrapResult(raw, false));
        });
    }

    private static Object invokeRhino(
            String code,
            MinecraftServer server,
            Object client,
            JsonObject evalArgs,
            ToolContext ctx
    ) {
        ctx.checkActive();
        if (server != null) ctx.checkServerSession();
        var settings = ctx.currentSettings();
        if (!settings.enableBridge() || !settings.enableEval()) throw BridgeException.toolDisabled("Eval has been disabled.");
        try {
            ClassLoader loader = EvalJsTool.class.getClassLoader();
            Class<?> contextClass = Class.forName(RHINO_CONTEXT_CLASS, true, loader);
            Class<?> scriptableClass = Class.forName(RHINO_SCRIPTABLE_CLASS, true, loader);

            // Rhino 2101.x uses `new ContextFactory().enter()` with no static Context.exit().
            Object rhinoCtx;
            Method legacyExit = null;
            try {
                Class<?> factoryClass = Class.forName(RHINO_CONTEXT_FACTORY_CLASS, true, loader);
                Object factory = factoryClass.getConstructor().newInstance();
                Method factoryEnter = factoryClass.getMethod("enter");
                rhinoCtx = factoryEnter.invoke(factory);
            } catch (ClassNotFoundException | NoSuchMethodException modernMissing) {
                Method staticEnter = contextClass.getMethod("enter");
                rhinoCtx = staticEnter.invoke(null);
                try {
                    legacyExit = contextClass.getMethod("exit");
                } catch (NoSuchMethodException ignored) {
                    legacyExit = null;
                }
            }

            try {
                Method initStandardObjects = contextClass.getMethod("initStandardObjects");
                Object scope = initStandardObjects.invoke(rhinoCtx);

                EvalContext evalCtx = new EvalContext(server, client, ctx.scheduler(), evalArgs, LOGGER, ctx);
                bindIntoScope(contextClass, scriptableClass, rhinoCtx, scope, "ctx", evalCtx, loader);
                bindIntoScope(contextClass, scriptableClass, rhinoCtx, scope, "server", server, loader);
                bindIntoScope(contextClass, scriptableClass, rhinoCtx, scope, "args", jsonToJava(evalArgs), loader);

                Method evaluateString = contextClass.getMethod(
                        "evaluateString", scriptableClass, String.class, String.class, int.class, Object.class
                );
                Object rawResult = evaluateString.invoke(rhinoCtx, scope, code, "mc_dev_bridge_eval.js", 1, null);
                return unwrapRhinoResult(rawResult, loader);
            } finally {
                if (legacyExit != null) {
                    legacyExit.invoke(null);
                }
            }
        } catch (BridgeException be) {
            throw be;
        } catch (Throwable ex) {
            Throwable cause = ex instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null
                    ? ite.getCause()
                    : ex;
            throw new BridgeException("EVAL_JS_ERROR", 500,
                    cause.getClass().getName() + (cause.getMessage() != null ? ": " + cause.getMessage() : ""), cause);
        }
    }

    private static void bindIntoScope(
            Class<?> contextClass,
            Class<?> scriptableClass,
            Object rhinoCtx,
            Object scope,
            String name,
            Object value,
            ClassLoader loader
    ) {
        if (value == null) {
            return;
        }
        try {
            Method addToScope = contextClass.getMethod("addToScope", scriptableClass, String.class, Object.class);
            addToScope.invoke(rhinoCtx, scope, name, value);
            return;
        } catch (NoSuchMethodException ignored) {
            // Fall through to ScriptableObject.putProperty
        } catch (Throwable ex) {
            LOGGER.debug("Rhino addToScope failed for '{}': {}", name, ex.getMessage());
        }

        try {
            Class<?> scriptableObjClass = Class.forName(RHINO_SCRIPTABLE_OBJECT_CLASS, true, loader);
            Method putProp = scriptableObjClass.getMethod("putProperty", scriptableClass, String.class, Object.class, contextClass);
            putProp.invoke(null, scope, name, value, rhinoCtx);
        } catch (Throwable ex) {
            LOGGER.debug("Rhino ScriptableObject.putProperty failed for '{}': {}", name, ex.getMessage());
        }
    }

    private static Object unwrapRhinoResult(Object value, ClassLoader loader) {
        if (value == null) {
            return null;
        }
        String className = value.getClass().getName();
        if (className.endsWith(".Undefined") || className.endsWith("$Undefined")) {
            return null;
        }
        try {
            Class<?> wrapperClass = Class.forName(RHINO_WRAPPER_CLASS, false, loader);
            if (wrapperClass.isInstance(value)) {
                return wrapperClass.getMethod("unwrap").invoke(value);
            }
        } catch (Throwable ignored) {
            // Return raw object if unwrap fails.
        }
        return value;
    }

    private static JsonElement wrapResult(Object value, boolean wasAsync) {
        JsonObject out = new JsonObject();
        out.addProperty("runtime", "rhino");
        out.addProperty("async", wasAsync);
        out.addProperty("resultType", value == null ? "null" : value.getClass().getName());
        out.add("result", EvalJavaTool.serializeValue(value, 0));
        return out;
    }

    public static Object jsonToJava(JsonElement el) {
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) return p.getAsNumber().doubleValue();
            return p.getAsString();
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            List<Object> list = new ArrayList<>(arr.size());
            for (JsonElement item : arr) {
                list.add(jsonToJava(item));
            }
            return list;
        }
        if (el.isJsonObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
                map.put(entry.getKey(), jsonToJava(entry.getValue()));
            }
            return map;
        }
        return null;
    }

    private static Object resolveClientInstance() {
        try {
            Class<?> mcClass = Class.forName("net.minecraft.client.Minecraft", false, EvalJsTool.class.getClassLoader());
            return mcClass.getMethod("getInstance").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

}
