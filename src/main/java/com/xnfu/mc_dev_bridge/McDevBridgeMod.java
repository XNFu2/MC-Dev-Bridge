package com.xnfu.mc_dev_bridge;

import com.mojang.logging.LogUtils;
import com.xnfu.mc_dev_bridge.client.ClientBridgeHooks;
import com.xnfu.mc_dev_bridge.command.DevBridgeCommand;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.http.BridgeHttpServer;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.security.DiscoveryWriter;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import com.xnfu.mc_dev_bridge.tool.l1.LogsQueryTool;
import com.xnfu.mc_dev_bridge.tool.l1.LogsSummaryTool;
import com.xnfu.mc_dev_bridge.tool.l1.RecipeInspectTool;
import com.xnfu.mc_dev_bridge.tool.l1.RegistryBatchTool;
import com.xnfu.mc_dev_bridge.tool.l1.RegistryQueryTool;
import com.xnfu.mc_dev_bridge.tool.l1.RuntimeInfoTool;
import com.xnfu.mc_dev_bridge.tool.l1.WorldInspectTool;
import com.xnfu.mc_dev_bridge.tool.l1.WorldAssertTool;
import com.xnfu.mc_dev_bridge.tool.l2.CapMutateTool;
import com.xnfu.mc_dev_bridge.tool.l2.CommandRunTool;
import com.xnfu.mc_dev_bridge.tool.l2.InteractFakePlayerTool;
import com.xnfu.mc_dev_bridge.tool.l2.ScenarioRunTool;
import com.xnfu.mc_dev_bridge.tool.l2.StructureGrabTool;
import com.xnfu.mc_dev_bridge.tool.l2.StructurePlaceTool;
import com.xnfu.mc_dev_bridge.tool.l2.WorldSetBlocksTool;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJavaTool;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJsTool;
import com.xnfu.mc_dev_bridge.tool.l3.ReflectInspectTool;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.internal.versions.neoforge.NeoForgeVersion;
import org.slf4j.Logger;

@Mod(McDevBridgeMod.MODID)
public class McDevBridgeMod {
    public static final String MODID = "mc_dev_bridge";
    public static final String MC_VERSION = "1.21.1";
    public static final Logger LOGGER = LogUtils.getLogger();

    private final String modVersion;
    private final Path gameDir;
    private final AuthService authService;
    private final DiscoveryWriter discoveryWriter;
    private final LogRingBufferAppender logBuffer;
    private final TickDelayScheduler tickDelayScheduler;
    private final DualSideScheduler scheduler;
    private final ToolRegistry toolRegistry;
    private final ToolExecutor toolExecutor;
    private final BridgeHttpServer httpServer;
    private final EvalJavaTool javaTool = new EvalJavaTool();
    private final ReflectInspectTool reflection = new ReflectInspectTool();
    private volatile BridgeConfig.BridgeSettings lastApplied;
    private final AtomicReference<ModConfig> commonModConfigRef = new AtomicReference<>();

    public McDevBridgeMod(IEventBus modEventBus, ModContainer modContainer) {
        if (FMLEnvironment.dist == Dist.CLIENT) {
            com.xnfu.mc_dev_bridge.datasync.DataClient.register(modEventBus);
        }
        this.modVersion = modContainer.getModInfo().getVersion().toString();
        this.gameDir = FMLPaths.GAMEDIR.get().toAbsolutePath().normalize();
        this.authService = new AuthService();
        this.discoveryWriter = new DiscoveryWriter(gameDir);
        this.logBuffer = LogRingBufferAppender.install(BridgeConfig.BridgeSettings.defaults().logBufferCapacity());
        this.tickDelayScheduler = new TickDelayScheduler();
        this.scheduler = new DualSideScheduler(tickDelayScheduler);
        this.toolRegistry = new ToolRegistry();
        registerCoreTools();

        this.toolExecutor = new ToolExecutor(
                toolRegistry,
                scheduler,
                logBuffer,
                gameDir,
                () -> lastApplied
        );
        this.httpServer = new BridgeHttpServer(
                authService,
                toolRegistry,
                toolExecutor,
                () -> lastApplied,
                modVersion
        );

        modContainer.registerConfig(ModConfig.Type.COMMON, BridgeConfig.SPEC);
        modEventBus.addListener(this::onConfigLoading);
        modEventBus.addListener(this::onConfigReloading);

        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerAboutToStart);
        NeoForge.EVENT_BUS.addListener(this::onServerStarted);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);

        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientBootstrap.init(scheduler, toolRegistry);
        }

        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdownGracefully, "mc-dev-bridge-shutdown"));
    }

    private void registerCoreTools() {
        // L1 observation tools
        toolRegistry.register(new RuntimeInfoTool(modVersion));
        toolRegistry.register(new WorldInspectTool());
        toolRegistry.register(new RegistryQueryTool());
        toolRegistry.register(new LogsQueryTool());
        toolRegistry.register(new LogsSummaryTool());
        toolRegistry.register(new WorldAssertTool());
        toolRegistry.register(new RegistryBatchTool());
        toolRegistry.register(new RecipeInspectTool());

        // L2 write / testing tools
        toolRegistry.register(new WorldSetBlocksTool());
        toolRegistry.register(new StructureGrabTool());
        toolRegistry.register(new StructurePlaceTool());
        toolRegistry.register(new CapMutateTool());
        toolRegistry.register(new InteractFakePlayerTool());
        toolRegistry.register(new CommandRunTool());
        toolRegistry.register(new ScenarioRunTool());

        // L3 reflection & live evaluation tools
        toolRegistry.register(reflection);
        toolRegistry.register(javaTool);
        toolRegistry.register(new EvalJsTool());
    }

    private void onConfigLoading(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == BridgeConfig.SPEC) {
            commonModConfigRef.set(event.getConfig());
            BridgeConfig.markLoaded();
            applyConfigAndSyncServer();
        }
    }

    private void onConfigReloading(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == BridgeConfig.SPEC) {
            commonModConfigRef.set(event.getConfig());
            BridgeConfig.markLoaded();
            applyConfigAndSyncServer();
        }
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        DevBridgeCommand.register(event.getDispatcher(), this);
    }

    private void onServerAboutToStart(ServerAboutToStartEvent event) {
        scheduler.onServerAboutToStart(event.getServer());
        if (lastApplied == null && BridgeConfig.isLoaded()) {
            applyConfigAndSyncServer();
        }
    }

    private void onServerStarted(ServerStartedEvent event) {
        scheduler.onServerStarted(event.getServer());
    }

    private void onServerStopped(ServerStoppedEvent event) {
        scheduler.onServerStopped();
        clearToolCaches();
        if (FMLEnvironment.dist == Dist.DEDICATED_SERVER) {
            shutdownGracefully();
        }
    }

    private void onServerTickPost(ServerTickEvent.Post event) {
        tickDelayScheduler.onServerTickPost();
    }

    /**
     * Forces a synchronous reload of the TOML config file from disk before re-syncing the HTTP server and discovery JSON.
     */
    public synchronized boolean reloadFromDiskAndSync() {
        ModConfig cfg = commonModConfigRef.get();
        Path configPath = null;
        if (cfg != null) {
            try {
                configPath = cfg.getFullPath();
            } catch (Throwable ignored) {
                configPath = null;
            }
        }
        if (configPath == null) {
            configPath = FMLPaths.CONFIGDIR.get().resolve(MODID + "-common.toml");
        }
        try {
            BridgeConfig.forceReloadFromFile(configPath);
        } catch (RuntimeException ex) {
            stopServing();
            clearToolCaches();
            LOGGER.warn("Could not reload Bridge settings. Listener stopped. Check the local TOML file.");
            return false;
        }
        applyConfigAndSyncServer(true);
        return !lastApplied.enableBridge() || httpServer.isRunning();
    }

    private void clearToolCaches() {
        javaTool.clearCache();
        reflection.clearCache();
    }

    public synchronized void applyConfigAndSyncServer() {
        applyConfigAndSyncServer(false);
    }

    private void applyConfigAndSyncServer(boolean forceCacheReset) {
        BridgeConfig.BridgeSettings s = BridgeConfig.snapshot();
        // A single manual reload may also produce a delayed, identical file watcher event.
        if (forceCacheReset || (lastApplied != null && !lastApplied.equals(s))) {
            clearToolCaches();
        }
        // Invalidate outstanding grants before publishing a different permission set to workers.
        if (lastApplied != null && !lastApplied.sameAccessAs(s)) {
            authService.rotateToken();
        }
        boolean rebind = lastApplied != null && (lastApplied.port() != s.port()
                || lastApplied.maxConcurrentRequests() != s.maxConcurrentRequests()
                || (!s.autoFallbackPort() && httpServer.getActualPort() != s.port()));
        lastApplied = s;
        logBuffer.resize(s.logBufferCapacity(), s.warnBufferCapacity());

        if (!s.enableBridge()) {
            stopServing();
            LOGGER.info("MC Dev Bridge HTTP server stopped (enableBridge=false).");
            return;
        }

        if (httpServer.isRunning() && rebind) {
            stopServing();
        }

        if (!httpServer.isRunning()) {
            try {
                httpServer.start(s.port(), s.autoFallbackPort());
            } catch (IOException ex) {
                LOGGER.error("Failed to start MC Dev Bridge HTTP server on 127.0.0.1:{}", s.port(), ex);
                discoveryWriter.cleanup();
                return;
            }
        }

        publishOrStop(s);
    }

    public synchronized boolean rotateTokenAndUpdateDiscovery() {
        if (!httpServer.isRunning()) return false;
        authService.rotateToken();
        clearToolCaches();
        return publishOrStop(lastApplied);
    }

    private boolean publishOrStop(BridgeConfig.BridgeSettings settings) {
        try {
            writeDiscovery(settings);
            return true;
        } catch (IllegalStateException ex) {
            stopServing();
            LOGGER.error("MC Dev Bridge stopped because private instance discovery could not be published.", ex);
            return false;
        }
    }

    private void writeDiscovery(BridgeConfig.BridgeSettings s) {
        discoveryWriter.write(
                modVersion,
                MC_VERSION,
                NeoForgeVersion.getVersion(),
                FMLEnvironment.dist.name(),
                gameDir,
                httpServer.getActualPort(),
                authService.getToken(),
                s.enableWriteTools(),
                s.enableEval(),
                s.writeGlobalInstanceIndex()
        );
    }

    private void stopServing() {
        authService.rotateToken();
        httpServer.stop();
        discoveryWriter.cleanup();
    }

    private synchronized void shutdownGracefully() {
        clearToolCaches();
        stopServing();
        LogRingBufferAppender.uninstall();
    }

    public DiscoveryWriter getDiscoveryWriter() {
        return discoveryWriter;
    }

    public LogRingBufferAppender getLogBuffer() {
        return logBuffer;
    }

    public DualSideScheduler getScheduler() {
        return scheduler;
    }

    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    public BridgeHttpServer getHttpServer() {
        return httpServer;
    }

    private static final class ClientBootstrap {
        private static void init(DualSideScheduler scheduler, ToolRegistry registry) {
            ClientBridgeHooks.init(scheduler, registry);
        }
    }
}
