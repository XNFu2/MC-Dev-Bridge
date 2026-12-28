package com.xnfu.mc_dev_bridge.security;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import org.slf4j.Logger;

/**
 * Atomically writes and cleans up instance-local and optional global discovery JSON files.
 */
public final class DiscoveryWriter {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final PrivateDiscoveryFile instanceFile;
    private final PrivateDiscoveryFile globalFile;
    private final long pid;

    public DiscoveryWriter(Path gameDir) {
        this(gameDir, Path.of(System.getProperty("user.home", ".")));
    }

    DiscoveryWriter(Path gameDir, Path userHome) {
        this.pid = ProcessHandle.current().pid();
        this.instanceFile = new PrivateDiscoveryFile(gameDir, "mc_dev_bridge/discovery.json");
        this.globalFile = new PrivateDiscoveryFile(userHome, ".mc_dev_bridge/instances/" + pid + ".json");
    }

    public Path getInstanceFile() {
        return instanceFile.path();
    }

    public Path getGlobalFile() {
        return globalFile.path();
    }

    public synchronized void write(
            String modVersion,
            String mcVersion,
            String neoForgeVersion,
            String dist,
            Path gameDir,
            int port,
            String token,
            boolean writeTools,
            boolean evalEnabled,
            boolean writeGlobalIndex
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", 1);
        root.addProperty("pid", pid);
        root.addProperty("modVersion", modVersion);
        root.addProperty("mcVersion", mcVersion);
        root.addProperty("neoForgeVersion", neoForgeVersion);
        root.addProperty("dist", dist);
        root.addProperty("gameDir", gameDir.toAbsolutePath().normalize().toString().replace('\\', '/'));
        root.addProperty("host", "127.0.0.1");
        root.addProperty("port", port);
        root.addProperty("mcpUrl", "http://127.0.0.1:" + port + "/mcp");
        root.addProperty("restBaseUrl", "http://127.0.0.1:" + port + "/api");
        root.addProperty("startedAt", OffsetDateTime.now().toString());

        JsonObject capabilities = new JsonObject();
        capabilities.addProperty("writeTools", writeTools);
        capabilities.addProperty("eval", evalEnabled);
        capabilities.addProperty("javaCompilerAvailable", javax.tools.ToolProvider.getSystemJavaCompiler() != null);
        capabilities.addProperty("kubejsDetected", com.xnfu.mc_dev_bridge.tool.l3.EvalJsTool.isRhinoAvailable());
        root.add("capabilities", capabilities);

        // Only the instance document receives credentials. The index contains routing metadata.
        JsonObject instance = root.deepCopy();
        instance.addProperty("token", token);
        try {
            instanceFile.publish(GSON.toJson(instance));
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("Cannot publish private discovery file " + getInstanceFile(), ex);
        }

        if (writeGlobalIndex) {
            root.addProperty("discoveryPath", getInstanceFile().toString().replace('\\', '/'));
            try {
                globalFile.publish(GSON.toJson(root));
            } catch (IOException | RuntimeException ex) {
                LOGGER.warn("Failed to publish optional discovery index {}: {}", getGlobalFile(), ex.getMessage());
                globalFile.cleanup();
            }
        } else {
            globalFile.cleanup();
        }
    }

    public synchronized void cleanup() {
        instanceFile.cleanup();
        globalFile.cleanup();
    }
}
