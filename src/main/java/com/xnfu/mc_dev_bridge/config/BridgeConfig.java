package com.xnfu.mc_dev_bridge.config;

import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import java.nio.file.Path;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Common configuration specification for MC Dev Bridge.
 */
public final class BridgeConfig {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue ENABLE_BRIDGE;
    public static final ModConfigSpec.BooleanValue ENABLE_WRITE_TOOLS;
    public static final ModConfigSpec.BooleanValue ENABLE_EVAL;
    public static final ModConfigSpec.BooleanValue ENABLE_COMMAND_TOOL;
    public static final ModConfigSpec.IntValue MAX_COMMAND_PERMISSION_LEVEL;
    public static final ModConfigSpec.BooleanValue ENABLE_MULTIPLAYER_JOIN;
    public static final ModConfigSpec.BooleanValue ENABLE_STATIC_FIELD_READS;
    public static final ModConfigSpec.BooleanValue ENABLE_SCREENSHOTS;
    public static final ModConfigSpec.IntValue PORT;
    public static final ModConfigSpec.BooleanValue AUTO_FALLBACK_PORT;
    public static final ModConfigSpec.IntValue DEFAULT_TIMEOUT_MS;
    public static final ModConfigSpec.IntValue LOG_BUFFER_CAPACITY;
    public static final ModConfigSpec.IntValue WARN_BUFFER_CAPACITY;
    public static final ModConfigSpec.IntValue MAX_CONCURRENT_REQUESTS;
    public static final ModConfigSpec.ConfigValue<String> STRUCTURE_DIR;
    public static final ModConfigSpec.ConfigValue<String> SCREENSHOT_DIR;
    public static final ModConfigSpec.BooleanValue WRITE_GLOBAL_INSTANCE_INDEX;

    private static volatile boolean loaded = false;
    private static volatile BridgeSettings forcedReloadSnapshot = null;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

        builder.push("bridge");
        ENABLE_BRIDGE = builder
                .comment("Enable the local loopback HTTP/MCP dev bridge server.")
                .define("enableBridge", true);
        ENABLE_WRITE_TOOLS = builder
                .comment("Allow world changes and client control. Commands require enableCommandTool too.")
                .define("enableWriteTools", false);
        ENABLE_EVAL = builder
                .comment("Allow arbitrary code with game process privileges, independent of write tools. Trusted development instances only.")
                .define("enableEval", false);
        PORT = builder
                .comment("Preferred local loopback (127.0.0.1) port.")
                .defineInRange("port", 25580, 1024, 65535);
        AUTO_FALLBACK_PORT = builder
                .comment("Automatically fall back to a nearby or ephemeral port if the preferred port is occupied.")
                .define("autoFallbackPort", true);
        DEFAULT_TIMEOUT_MS = builder
                .comment("Default timeout in milliseconds for tool execution.")
                .defineInRange("defaultTimeoutMs", 30000, 1000, 300000);
        MAX_CONCURRENT_REQUESTS = builder
                .comment("Maximum number of concurrent tool executions.")
                .defineInRange("maxConcurrentRequests", 16, 1, 128);
        builder.pop();

        builder.push("security");
        ENABLE_COMMAND_TOOL = builder
                .comment("Allow command.run, including scenario command steps. Requires enableWriteTools.")
                .define("enableCommandTool", false);
        MAX_COMMAND_PERMISSION_LEVEL = builder
                .comment("Maximum Minecraft command permission level. Higher requests are rejected.")
                .defineInRange("maxCommandPermissionLevel", 2, 0, 4);
        ENABLE_MULTIPLAYER_JOIN = builder
                .comment("Allow client.join_world to connect to a multiplayer address. Requires enableWriteTools.")
                .define("enableMultiplayerJoin", false);
        ENABLE_STATIC_FIELD_READS = builder
                .comment("Allow reflect.inspect to read public static constants. May initialize classes.")
                .define("enableStaticFieldReads", false);
        ENABLE_SCREENSHOTS = builder
                .comment("Allow client.screenshot and client.capture_views to capture and save game images.")
                .define("enableScreenshots", false);
        builder.pop();

        builder.push("logging");
        LOG_BUFFER_CAPACITY = builder
                .comment("Maximum number of log entries kept in the main Log4j2 ring buffer.")
                .defineInRange("logBufferCapacity", 8000, 100, 50000);
        WARN_BUFFER_CAPACITY = builder
                .comment("Independent ring buffer for WARN, ERROR and FATAL events.")
                .defineInRange("warnBufferCapacity", 4000, 100, 50000);
        builder.pop();

        builder.push("paths");
        STRUCTURE_DIR = builder
                .comment("Directory relative to gameDir for external .nbt structure files.")
                .define("structureDir", "mc_dev_bridge/structures");
        SCREENSHOT_DIR = builder
                .comment("Directory relative to gameDir for client screenshots.")
                .define("screenshotDir", "mc_dev_bridge/screenshots");
        WRITE_GLOBAL_INSTANCE_INDEX = builder
                .comment("Write local discovery metadata without the token to ~/.mc_dev_bridge/instances/<pid>.json.")
                .define("writeGlobalInstanceIndex", true);
        builder.pop();

        SPEC = builder.build();
    }

    private BridgeConfig() {
    }

    public static void markLoaded() {
        loaded = true;
        forcedReloadSnapshot = null;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    /**
     * Synchronously parses the TOML config file from disk so {@code /devbridge reload} takes effect immediately
     * without waiting for NeoForge's background file watcher.
     */
    public static BridgeSettings forceReloadFromFile(Path tomlPath) {
        if (tomlPath == null || !java.nio.file.Files.isRegularFile(tomlPath)) {
            throw new IllegalStateException("Bridge config unavailable.");
        }
        try (com.electronwill.nightconfig.core.file.CommentedFileConfig fileConfig =
                     com.electronwill.nightconfig.core.file.CommentedFileConfig.builder(tomlPath).sync().build()) {
            fileConfig.load();
            BridgeSettings base = loaded && SPEC.isLoaded()
                    ? readFromSpec()
                    : BridgeSettings.defaults();
            BridgeSettings next = new BridgeSettings(
                    readBool(fileConfig, "bridge.enableBridge", false),
                    readBool(fileConfig, "bridge.enableWriteTools", false),
                    readBool(fileConfig, "bridge.enableEval", false),
                    readInt(fileConfig, "bridge.port", base.port(), 1024, 65535),
                    readBool(fileConfig, "bridge.autoFallbackPort", base.autoFallbackPort()),
                    readInt(fileConfig, "bridge.defaultTimeoutMs", base.defaultTimeoutMs(), 1000, 300000),
                    readInt(fileConfig, "logging.logBufferCapacity", base.logBufferCapacity(), 100, 50000),
                    readInt(fileConfig, "logging.warnBufferCapacity", base.warnBufferCapacity(), 100, 50000),
                    readInt(fileConfig, "bridge.maxConcurrentRequests", base.maxConcurrentRequests(), 1, 128),
                    readString(fileConfig, "paths.structureDir", base.structureDir()),
                    readString(fileConfig, "paths.screenshotDir", base.screenshotDir()),
                    readBool(fileConfig, "paths.writeGlobalInstanceIndex", false),
                    true,
                    new SecuritySettings(
                            readBool(fileConfig, "security.enableCommandTool", false),
                            readCommandCap(fileConfig.get("security.maxCommandPermissionLevel")),
                            readBool(fileConfig, "security.enableMultiplayerJoin", false),
                            readBool(fileConfig, "security.enableStaticFieldReads", false),
                            readBool(fileConfig, "security.enableScreenshots", false))
            );
            forcedReloadSnapshot = next;
            return next;
        }
    }

    private static int readCommandCap(Object value) {
        if (value == null) return 2;
        if ((value instanceof Integer || value instanceof Long) && value instanceof Number n
                && n.longValue() >= 0 && n.longValue() <= 4) return n.intValue();
        throw new IllegalArgumentException("Invalid command permission limit.");
    }

    private static boolean readBool(com.electronwill.nightconfig.core.Config cfg, String path, boolean fallback) {
        Object val = cfg.get(path);
        return val instanceof Boolean b ? b : fallback;
    }

    private static int readInt(com.electronwill.nightconfig.core.Config cfg, String path, int fallback, int min, int max) {
        Object val = cfg.get(path);
        if (val instanceof Number n) {
            return Math.max(min, Math.min(max, n.intValue()));
        }
        return fallback;
    }

    private static String readString(com.electronwill.nightconfig.core.Config cfg, String path, String fallback) {
        Object val = cfg.get(path);
        return val instanceof String s && !s.isBlank() ? s : fallback;
    }

    /**
     * Returns an immutable snapshot of settings; falls back to safe defaults if config is not loaded yet.
     */
    public static BridgeSettings snapshot() {
        BridgeSettings forced = forcedReloadSnapshot;
        if (forced != null) {
            return forced;
        }
        if (!loaded || !SPEC.isLoaded()) {
            return BridgeSettings.defaults();
        }
        return readFromSpec();
    }

    private static BridgeSettings readFromSpec() {
        return new BridgeSettings(
                ENABLE_BRIDGE.get(),
                ENABLE_WRITE_TOOLS.get(),
                ENABLE_EVAL.get(),
                PORT.get(),
                AUTO_FALLBACK_PORT.get(),
                DEFAULT_TIMEOUT_MS.get(),
                LOG_BUFFER_CAPACITY.get(),
                WARN_BUFFER_CAPACITY.get(),
                MAX_CONCURRENT_REQUESTS.get(),
                STRUCTURE_DIR.get(),
                SCREENSHOT_DIR.get(),
                WRITE_GLOBAL_INSTANCE_INDEX.get(),
                true,
                new SecuritySettings(ENABLE_COMMAND_TOOL.get(), MAX_COMMAND_PERMISSION_LEVEL.get(),
                        ENABLE_MULTIPLAYER_JOIN.get(), ENABLE_STATIC_FIELD_READS.get(), ENABLE_SCREENSHOTS.get())
        );
    }

    /**
     * Resolves a relative subdirectory strictly inside {@code gameDir}, rejecting path traversal.
     */
    public static Path resolveSafeGameSubdir(Path gameDir, String relativePath) {
        return SafeGamePaths.resolveSafeGameSubdir(gameDir, relativePath);
    }

    /**
     * Resolves a safe file path inside {@code baseDir}, rejecting path traversal.
     */
    public static Path resolveSafeChildFile(Path baseDir, String relativeFile) {
        return SafeGamePaths.resolveSafeChildFile(baseDir, relativeFile);
    }

    public record SecuritySettings(boolean enableCommandTool, int maxCommandPermissionLevel,
                                   boolean enableMultiplayerJoin, boolean enableStaticFieldReads,
                                   boolean enableScreenshots) {
        public SecuritySettings {
            if (maxCommandPermissionLevel < 0 || maxCommandPermissionLevel > 4) {
                throw new IllegalArgumentException("Invalid command permission limit.");
            }
        }

        public static SecuritySettings defaults() {
            return new SecuritySettings(false, 2, false, false, false);
        }
    }

    public record BridgeSettings(
            boolean enableBridge,
            boolean enableWriteTools,
            boolean enableEval,
            int port,
            boolean autoFallbackPort,
            int defaultTimeoutMs,
            int logBufferCapacity,
            int warnBufferCapacity,
            int maxConcurrentRequests,
            String structureDir,
            String screenshotDir,
            boolean writeGlobalInstanceIndex,
            boolean loaded,
            SecuritySettings security
    ) {
        public BridgeSettings(boolean enableBridge, boolean enableWriteTools, boolean enableEval, int port,
                              boolean autoFallbackPort, int defaultTimeoutMs, int logBufferCapacity,
                              int warnBufferCapacity, int maxConcurrentRequests, String structureDir, String screenshotDir,
                              boolean writeGlobalInstanceIndex, boolean loaded) {
            this(enableBridge, enableWriteTools, enableEval, port, autoFallbackPort, defaultTimeoutMs,
                    logBufferCapacity, warnBufferCapacity, maxConcurrentRequests, structureDir, screenshotDir,
                    writeGlobalInstanceIndex, loaded, SecuritySettings.defaults());
        }

        public boolean sameAccessAs(BridgeSettings other) {
            return enableBridge == other.enableBridge && enableWriteTools == other.enableWriteTools
                    && enableEval == other.enableEval && security.equals(other.security)
                    && structureDir.equals(other.structureDir) && screenshotDir.equals(other.screenshotDir);
        }

        // Source compatibility for embedded callers that only specify the main log capacity.
        public BridgeSettings(boolean enableBridge, boolean enableWriteTools, boolean enableEval, int port,
                              boolean autoFallbackPort, int defaultTimeoutMs, int logBufferCapacity,
                              int maxConcurrentRequests, String structureDir, String screenshotDir,
                              boolean writeGlobalInstanceIndex, boolean loaded) {
            this(enableBridge, enableWriteTools, enableEval, port, autoFallbackPort, defaultTimeoutMs,
                    logBufferCapacity, 4000, maxConcurrentRequests, structureDir, screenshotDir,
                    writeGlobalInstanceIndex, loaded);
        }

        public static BridgeSettings defaults() {
            return new BridgeSettings(
                    true,
                    false,
                    false,
                    25580,
                    true,
                    30000,
                    8000,
                    4000,
                    16,
                    "mc_dev_bridge/structures",
                    "mc_dev_bridge/screenshots",
                    true,
                    false
            );
        }
    }
}
