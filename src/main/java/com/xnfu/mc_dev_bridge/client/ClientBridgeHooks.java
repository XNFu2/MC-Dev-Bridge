package com.xnfu.mc_dev_bridge.client;

import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only bootstrap class isolated under {@code com.xnfu.mc_dev_bridge.client}.
 */
public final class ClientBridgeHooks {
    private ClientBridgeHooks() {
    }

    public static void init(DualSideScheduler scheduler, ToolRegistry registry) {
        scheduler.registerClientExecutor(new DualSideScheduler.ClientExecutor() {
            @Override
            public <T> CompletableFuture<T> submit(Callable<T> task) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.isSameThread()) {
                    try {
                        return CompletableFuture.completedFuture(task.call());
                    } catch (Throwable ex) {
                        return CompletableFuture.failedFuture(ex);
                    }
                }
                CompletableFuture<T> future = new CompletableFuture<>();
                mc.execute(() -> {
                    if (future.isCancelled()) {
                        return;
                    }
                    try {
                        future.complete(task.call());
                    } catch (Throwable ex) {
                        future.completeExceptionally(ex);
                    }
                });
                return future;
            }
        });

        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Post event) -> ClientPolling.frameRendered());
        registry.register(new ClientStateTool());
        registry.register(new ClientWaitTool());
        registry.register(new ClientCaptureViewsTool());
        registry.register(new ClientScreenshotTool());
        registry.register(new ClientWorldsTool());
        registry.register(new ClientJoinWorldTool());
        registry.register(new ClientLeaveWorldTool());
    }
}
