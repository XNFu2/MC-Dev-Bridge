package com.xnfu.mc_dev_bridge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.xnfu.mc_dev_bridge.config.BridgeConfig.BridgeSettings;
import com.xnfu.mc_dev_bridge.config.BridgeConfig.SecuritySettings;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScreenshotPolicyTest {
    private static BridgeSettings screenshots(String directory) {
        var d = BridgeSettings.defaults();
        return new BridgeSettings(true, false, false, d.port(), d.autoFallbackPort(), d.defaultTimeoutMs(),
                d.logBufferCapacity(), d.warnBufferCapacity(), d.maxConcurrentRequests(), d.structureDir(),
                directory, false, true, new SecuritySettings(false, 2, false, false, true));
    }

    @Test
    void queuedCaptureRechecksPermissionAndDestinationBeforeUsingRenderer(@TempDir Path game) {
        var initial = screenshots(BridgeSettings.defaults().screenshotDir());
        for (var current : new BridgeSettings[]{BridgeSettings.defaults(), screenshots("other")}) {
            var ctx = new ToolContext(initial, game, null, null, null, 0L, null, () -> current,
                    0L, new AtomicBoolean(), 0L);
            Path target = ClientScreenshotTool.resolve(ctx, "qa/example");
            assertEquals(game.resolve(initial.screenshotDir()).resolve("qa/example.png"), target);
            var error = assertThrows(BridgeException.class, () -> ClientScreenshotTool.capture(ctx, target, false));
            assertEquals("TOOL_DISABLED", error.getCode());
        }
    }
}
