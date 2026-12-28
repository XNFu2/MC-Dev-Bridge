package com.xnfu.mc_dev_bridge.http;

import com.mojang.logging.LogUtils;
import com.sun.net.httpserver.HttpServer;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;

/**
 * Single-port loopback HTTP server hosting both {@code /mcp} (MCP Streamable HTTP) and {@code /api/*} (REST JSON).
 */
public final class BridgeHttpServer {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final AuthService authService;
    private final ToolRegistry registry;
    private final ToolExecutor executor;
    private final Supplier<BridgeConfig.BridgeSettings> settingsSupplier;
    private final String serverVersion;

    private volatile HttpServer server;
    private volatile ExecutorService workerPool;
    private volatile int actualPort = -1;

    public BridgeHttpServer(
            AuthService authService,
            ToolRegistry registry,
            ToolExecutor executor,
            Supplier<BridgeConfig.BridgeSettings> settingsSupplier,
            String serverVersion
    ) {
        this.authService = authService;
        this.registry = registry;
        this.executor = executor;
        this.settingsSupplier = settingsSupplier;
        this.serverVersion = serverVersion;
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    public synchronized int getActualPort() {
        return actualPort;
    }

    public synchronized void start(int preferredPort, boolean autoFallback) throws IOException {
        if (server != null) {
            return;
        }
        // Leave room for health checks and immediate tool-busy responses at the configured limit.
        int workers = Math.clamp(settingsSupplier.get().maxConcurrentRequests(), 1, 128) + 4;
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        HttpServer bound = bindLoopback(loopback, preferredPort, autoFallback);

        AtomicInteger counter = new AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(workers, workers, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32), runnable -> {
            Thread t = new Thread(runnable, "mc-dev-bridge-http-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);

        bound.setExecutor(pool);
        bound.createContext("/mcp", new McpHttpHandler(authService, registry, executor, settingsSupplier, serverVersion));
        // Route unknown paths through the same headers and error handling as valid endpoints.
        bound.createContext("/", new RestApiHandler(authService, registry, executor, settingsSupplier));
        bound.start();

        this.server = bound;
        this.workerPool = pool;
        this.actualPort = bound.getAddress().getPort();
        LOGGER.info("MC Dev Bridge listening strictly on http://127.0.0.1:{} (MCP: /mcp, REST: /api/*)", actualPort);
    }

    public synchronized void stop() {
        HttpServer current = this.server;
        ExecutorService pool = this.workerPool;
        this.server = null;
        this.workerPool = null;
        this.actualPort = -1;

        if (current != null) {
            try {
                current.stop(0);
            } catch (Throwable ex) {
                LOGGER.debug("Error stopping HTTP server", ex);
            }
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private static HttpServer bindLoopback(InetAddress loopback, int preferredPort, boolean autoFallback) throws IOException {
        if (preferredPort == 0) {
            return HttpServer.create(new InetSocketAddress(loopback, 0), 32);
        }
        IOException lastError;
        try {
            return HttpServer.create(new InetSocketAddress(loopback, preferredPort), 32);
        } catch (IOException ex) {
            lastError = ex;
            if (!autoFallback) {
                throw ex;
            }
        }

        for (int offset = 1; offset <= 16; offset++) {
            int candidate = preferredPort + offset;
            if (candidate > 65535) {
                break;
            }
            try {
                return HttpServer.create(new InetSocketAddress(loopback, candidate), 32);
            } catch (IOException ex) {
                lastError = ex;
            }
        }

        try {
            return HttpServer.create(new InetSocketAddress(loopback, 0), 32);
        } catch (IOException ex) {
            ex.addSuppressed(lastError);
            throw ex;
        }
    }
}
