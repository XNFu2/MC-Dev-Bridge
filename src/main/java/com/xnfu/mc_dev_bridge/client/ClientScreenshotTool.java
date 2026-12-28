package com.xnfu.mc_dev_bridge.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.security.SafeGamePaths;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/**
 * L1 client observation tool: captures the current framebuffer safely on the render thread.
 */
public final class ClientScreenshotTool implements BridgeTool {
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");
    private static final Set<Path> PENDING = new HashSet<>();
    private static final ThreadPoolExecutor ENCODER = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(3), Thread.ofPlatform().name("mc-dev-bridge-png").daemon().factory());

    @Override
    public String canonicalName() {
        return "client.screenshot";
    }

    @Override
    public String description() {
        return "Capture the current client viewport as a PNG screenshot inside the configured screenshotDir.";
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

        JsonObject fileName = new JsonObject();
        fileName.addProperty("type", "string");
        fileName.addProperty("description", "Optional relative PNG file name inside screenshotDir.");
        props.add("fileName", fileName);

        JsonObject inline = new JsonObject();
        inline.addProperty("type", "boolean");
        inline.addProperty("default", false);
        inline.addProperty("description", "Attach inline base64 PNG image in MCP content.");
        props.add("inlineBase64", inline);

        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String requestedName = WorldSerializeSupport.getStringOrNull(args, "fileName");
        boolean inlineBase64 = WorldSerializeSupport.getBoolean(args, "inlineBase64", false);
        Path target = resolve(ctx, requestedName);
        return ctx.scheduler().supplyClient(() -> capture(ctx, target, inlineBase64)).thenCompose(f -> f);
    }

    static Path resolve(ToolContext ctx, String requestedName) {
        String safeFile = (requestedName == null || requestedName.isBlank())
                ? "shot_" + LocalDateTime.now().format(TS_FMT) + "_" + UUID.randomUUID() + ".png"
                : (requestedName.endsWith(".png") ? requestedName : requestedName + ".png");
        Path baseDir = BridgeConfig.resolveSafeGameSubdir(ctx.gameDir(), ctx.settings().screenshotDir());
        return BridgeConfig.resolveSafeChildFile(baseDir, safeFile);
    }

    private static void checkCaptureAllowed(ToolContext ctx) {
        var now = ctx.currentSettings();
        if (!now.enableBridge() || !now.security().enableScreenshots()
                || !now.screenshotDir().equals(ctx.settings().screenshotDir())) {
            throw BridgeException.toolDisabled("Screenshot capture disabled or screenshot directory changed.");
        }
    }

    // Called on the render thread. Reserve a slot before allocating a full-resolution image.
    static CompletableFuture<JsonElement> capture(ToolContext ctx, Path target, boolean inline) {
        checkCaptureAllowed(ctx);
        synchronized (PENDING) {
            if (PENDING.size() >= 3 || !PENDING.add(target)) {
                throw BridgeException.tooManyRequests("Screenshot queue full or file already being written.");
            }
        }
        var result = new CompletableFuture<JsonElement>();
        try {
            NativeImage image = Screenshot.takeScreenshot(Minecraft.getInstance().getMainRenderTarget());
            try {
                // Ownership passes to the worker even if the HTTP caller times out.
                ENCODER.execute(() -> {
                    JsonElement out;
                    try (image) {
                        checkCaptureAllowed(ctx);
                        out = save(ctx, image, target, inline);
                    } catch (Throwable failure) {
                        release(target);
                        result.completeExceptionally(failure);
                        return;
                    }
                    release(target);
                    result.complete(out);
                });
            } catch (Throwable failure) {
                image.close();
                throw failure;
            }
        } catch (Throwable failure) {
            release(target);
            throw failure;
        }
        return result;
    }

    private static void release(Path target) {
        synchronized (PENDING) {
            PENDING.remove(target);
        }
    }

    private static JsonElement save(ToolContext ctx, NativeImage image, Path target, boolean inline) {
        try {
            // NativeImage.writeToFile would reopen the temporary path using its own options.
            byte[] png = image.asByteArray();
            JsonObject out = new JsonObject();
            out.addProperty("path", target.toString().replace('\\', '/'));
            out.addProperty("width", image.getWidth());
            out.addProperty("height", image.getHeight());
            out.addProperty("sizeBytes", png.length);
            if (inline) {
                out.addProperty("mimeType", "image/png");
                out.addProperty("imageBase64", Base64.getEncoder().encodeToString(png));
            }
            checkCaptureAllowed(ctx);
            SafeGamePaths.writeAtomically(ctx.gameDir(), target, output -> output.write(png),
                    () -> checkCaptureAllowed(ctx));
            return out;
        } catch (IOException ex) {
            throw BridgeException.internalError("Failed to save screenshot.", ex);
        }
    }
}
