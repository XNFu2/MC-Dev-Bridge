package com.xnfu.mc_dev_bridge.tool.l3;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;

/**
 * Runtime context object passed into dynamically compiled {@code eval.java} code.
 */
public final class EvalContext {
    private final MinecraftServer server;
    private final Object client;
    private final DualSideScheduler scheduler;
    private final JsonObject args;
    private final Logger logger;
    private final ToolContext request;

    public EvalContext(
            MinecraftServer server,
            Object client,
            DualSideScheduler scheduler,
            JsonObject args,
            Logger logger
    ) {
        this(server, client, scheduler, args, logger, null);
    }

    EvalContext(MinecraftServer server, Object client, DualSideScheduler scheduler,
                JsonObject args, Logger logger, ToolContext request) {
        this.server = server;
        this.request = request;
        this.client = client;
        this.scheduler = scheduler;
        this.args = args != null ? args : new JsonObject();
        this.logger = logger;
    }

    public MinecraftServer server() {
        return server;
    }

    public ServerLevel overworld() {
        if (server == null) {
            throw new IllegalStateException("Server is not available.");
        }
        return server.overworld();
    }

    public ServerLevel level(String dimensionId) {
        if (server == null) {
            throw new IllegalStateException("Server is not available.");
        }
        return WorldSerializeSupport.resolveDimension(server, dimensionId);
    }

    public Object client() {
        return client;
    }

    public DualSideScheduler scheduler() {
        return scheduler;
    }

    public CompletableFuture<Long> waitTicks(int ticks) {
        if (scheduler == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Scheduler is not available."));
        }
        return request == null ? scheduler.getTickDelayScheduler().waitTicks(ticks) : request.waitTicks(ticks);
    }

    public JsonObject args() {
        return args;
    }

    public Logger logger() {
        return logger;
    }
}
