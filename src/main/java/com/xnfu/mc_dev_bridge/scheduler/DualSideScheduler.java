package com.xnfu.mc_dev_bridge.scheduler;

import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.minecraft.server.MinecraftServer;

/**
 * Thread-safe scheduler dispatching work onto either the logical server or client main thread.
 */
public final class DualSideScheduler {
    private final AtomicReference<MinecraftServer> serverRef = new AtomicReference<>();
    private final AtomicReference<ClientExecutor> clientExecutorRef = new AtomicReference<>();
    private final TickDelayScheduler tickDelayScheduler;
    private final Set<CompletableFuture<?>> queued = new HashSet<>();

    public DualSideScheduler(TickDelayScheduler tickDelayScheduler) {
        this.tickDelayScheduler = tickDelayScheduler;
    }

    public void onServerAboutToStart(MinecraftServer server) {
        serverRef.set(server);
        tickDelayScheduler.onServerStarted();
    }

    public void onServerStarted(MinecraftServer server) {
        serverRef.set(server);
    }

    public void onServerStopped() {
        CompletableFuture<?>[] abandoned;
        synchronized (queued) {
            serverRef.set(null);
            abandoned = queued.toArray(CompletableFuture<?>[]::new);
            queued.clear();
        }
        tickDelayScheduler.onServerStopped();
        // Minecraft can discard queued actions on shutdown. Release their callers and permits.
        for (var future : abandoned) {
            future.completeExceptionally(BridgeException.serverUnavailable("Server stopped before the request ran."));
        }
    }

    public void registerClientExecutor(ClientExecutor executor) {
        clientExecutorRef.set(executor);
    }

    public MinecraftServer getServer() {
        return serverRef.get();
    }

    public boolean isServerAvailable() {
        return serverRef.get() != null;
    }

    public boolean isClientAvailable() {
        return clientExecutorRef.get() != null;
    }

    public TickDelayScheduler getTickDelayScheduler() {
        return tickDelayScheduler;
    }

    public Long getServerTickCountOrNull() {
        return serverRef.get() != null ? tickDelayScheduler.getCurrentTick() : null;
    }

    public <T> CompletableFuture<T> supplyServer(Function<MinecraftServer, T> task) {
        MinecraftServer server = serverRef.get();
        if (server == null) {
            return CompletableFuture.failedFuture(
                    BridgeException.serverUnavailable("Server is not currently running or no world is loaded.")
            );
        }
        return supplyOnServer(server, () -> task.apply(server));
    }

    public <T> CompletableFuture<T> supplyServerAsync(Function<MinecraftServer, CompletableFuture<T>> task) {
        MinecraftServer server = serverRef.get();
        if (server == null) {
            return CompletableFuture.failedFuture(
                    BridgeException.serverUnavailable("Server is not currently running or no world is loaded.")
            );
        }
        return supplyOnServer(server, () -> task.apply(server)).thenCompose(f -> f);
    }

    public <T> CompletableFuture<T> supplyClient(Callable<T> task) {
        ClientExecutor executor = clientExecutorRef.get();
        if (executor == null) {
            return CompletableFuture.failedFuture(
                    BridgeException.clientUnavailable("Client side is not available on this instance.")
            );
        }
        return executor.submit(task);
    }

    private <T> CompletableFuture<T> supplyOnServer(MinecraftServer server, Callable<T> task) {
        if (server.isSameThread()) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Throwable ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        synchronized (queued) {
            if (serverRef.get() != server) {
                return CompletableFuture.failedFuture(BridgeException.serverUnavailable("Server session changed."));
            }
            queued.add(result);
        }
        try {
            server.execute(() -> {
                synchronized (queued) {
                    if (!queued.remove(result) || result.isDone()) return;
                }
                if (serverRef.get() != server) {
                    result.completeExceptionally(BridgeException.serverUnavailable("Server session changed."));
                    return;
                }
                try {
                    result.complete(task.call());
                } catch (Throwable ex) {
                    result.completeExceptionally(ex);
                }
            });
        } catch (Throwable ex) {
            synchronized (queued) {
                queued.remove(result);
            }
            result.completeExceptionally(ex);
        }
        return result;
    }

    @FunctionalInterface
    public interface ClientExecutor {
        <T> CompletableFuture<T> submit(Callable<T> task);
    }
}
