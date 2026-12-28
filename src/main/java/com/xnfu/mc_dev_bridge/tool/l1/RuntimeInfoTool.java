package com.xnfu.mc_dev_bridge.tool.l1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import javax.tools.ToolProvider;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforgespi.language.IModInfo;

/**
 * L1 observation tool: JDK, GC, TPS/MSPT, mod list, and dual-side runtime status.
 */
public final class RuntimeInfoTool implements BridgeTool {
    private final String modVersion;

    public RuntimeInfoTool(String modVersion) {
        this.modVersion = modVersion;
    }

    @Override
    public String canonicalName() {
        return "runtime.info";
    }

    @Override
    public String description() {
        return "Inspect JDK/GC/memory status, TPS/MSPT, loaded mods, and dual-side readiness.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject includeMods = new JsonObject();
        includeMods.addProperty("type", "boolean");
        includeMods.addProperty("default", true);
        includeMods.addProperty("description", "Include full loaded mod list.");
        props.add("includeMods", includeMods);
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        boolean includeMods = WorldSerializeSupport.getBoolean(args, "includeMods", true);

        JsonObject root = new JsonObject();
        root.addProperty("modVersion", modVersion);
        root.addProperty("dist", FMLEnvironment.dist.name());
        root.addProperty("pid", ProcessHandle.current().pid());
        root.addProperty("gameDir", ctx.gameDir().toAbsolutePath().normalize().toString().replace('\\', '/'));

        // JVM / Memory / GC
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        JsonObject jvm = new JsonObject();
        jvm.addProperty("javaVersion", System.getProperty("java.version"));
        jvm.addProperty("javaVendor", System.getProperty("java.vendor"));
        jvm.addProperty("vmName", runtime.getVmName());
        jvm.addProperty("vmVersion", runtime.getVmVersion());
        jvm.addProperty("uptimeMs", runtime.getUptime());
        jvm.addProperty("javaCompilerAvailable", ToolProvider.getSystemJavaCompiler() != null);
        jvm.addProperty("kubejsDetected", com.xnfu.mc_dev_bridge.tool.l3.EvalJsTool.isRhinoAvailable());

        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = memory.getHeapMemoryUsage();
        JsonObject memObj = new JsonObject();
        memObj.addProperty("heapUsedMb", heap.getUsed() / (1024L * 1024L));
        memObj.addProperty("heapCommittedMb", heap.getCommitted() / (1024L * 1024L));
        memObj.addProperty("heapMaxMb", heap.getMax() > 0 ? heap.getMax() / (1024L * 1024L) : -1);
        memObj.addProperty("nonHeapUsedMb", memory.getNonHeapMemoryUsage().getUsed() / (1024L * 1024L));
        jvm.add("memory", memObj);

        JsonArray gcs = new JsonArray();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            JsonObject gcObj = new JsonObject();
            gcObj.addProperty("name", gc.getName());
            gcObj.addProperty("collectionCount", gc.getCollectionCount());
            gcObj.addProperty("collectionTimeMs", gc.getCollectionTime());
            gcs.add(gcObj);
        }
        jvm.add("gc", gcs);
        root.add("jvm", jvm);

        // Bridge flags
        JsonObject flags = new JsonObject();
        flags.addProperty("enableBridge", ctx.settings().enableBridge());
        flags.addProperty("enableWriteTools", ctx.settings().enableWriteTools());
        flags.addProperty("enableEval", ctx.settings().enableEval());
        var policy = ctx.settings().security();
        flags.addProperty("enableCommandTool", policy.enableCommandTool());
        flags.addProperty("maxCommandPermissionLevel", policy.maxCommandPermissionLevel());
        flags.addProperty("enableScreenshots", policy.enableScreenshots());
        flags.addProperty("enableMultiplayerJoin", policy.enableMultiplayerJoin());
        flags.addProperty("enableStaticFieldReads", policy.enableStaticFieldReads());
        flags.addProperty("clientAvailable", ctx.scheduler().isClientAvailable());
        flags.addProperty("serverAvailable", ctx.scheduler().isServerAvailable());
        flags.addProperty("logBufferedCount", ctx.logBuffer().bufferedCount());
        flags.addProperty("logBufferCapacity", ctx.logBuffer().capacity());
        flags.addProperty("warnBufferedCount", ctx.logBuffer().warnErrorBufferedCount());
        flags.addProperty("warnBufferCapacity", ctx.logBuffer().warnBufferCapacity());
        flags.addProperty("latestLogSeq", ctx.logBuffer().currentSeq());
        root.add("bridge", flags);

        // Mods
        List<IModInfo> mods = ModList.get().getMods();
        root.addProperty("modCount", mods.size());
        if (includeMods) {
            JsonArray modArr = new JsonArray();
            for (IModInfo mod : mods) {
                JsonObject m = new JsonObject();
                m.addProperty("modId", mod.getModId());
                m.addProperty("version", mod.getVersion().toString());
                m.addProperty("displayName", mod.getDisplayName());
                modArr.add(m);
            }
            root.add("mods", modArr);
        }

        if (!ctx.scheduler().isServerAvailable()) {
            root.addProperty("serverRunning", false);
            return CompletableFuture.completedFuture(root);
        }

        return ctx.scheduler().supplyServer(server -> {
            JsonObject srv = new JsonObject();
            srv.addProperty("running", true);
            double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            double tps = mspt <= 0.0 ? 20.0 : Math.min(20.0, 1000.0 / mspt);
            srv.addProperty("mspt", Math.round(mspt * 100.0) / 100.0);
            srv.addProperty("tps", Math.round(tps * 100.0) / 100.0);
            srv.addProperty("bridgeTickCount", ctx.scheduler().getTickDelayScheduler().getCurrentTick());
            srv.addProperty("playerCount", server.getPlayerCount());
            srv.addProperty("maxPlayers", server.getMaxPlayers());
            srv.addProperty("dedicated", server.isDedicatedServer());
            JsonArray dims = new JsonArray();
            for (ServerLevel lvl : server.getAllLevels()) {
                dims.add(lvl.dimension().location().toString());
            }
            srv.add("dimensions", dims);
            root.add("server", srv);
            return (JsonElement) root;
        });
    }
}
