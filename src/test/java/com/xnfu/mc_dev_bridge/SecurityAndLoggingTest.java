package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.security.DiscoveryWriter;
import com.xnfu.mc_dev_bridge.security.HostGuard;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import com.xnfu.mc_dev_bridge.tool.l2.CommandRunTool;
import com.xnfu.mc_dev_bridge.tool.l2.ScenarioRunTool;
import com.xnfu.mc_dev_bridge.tool.l3.EvalJavaTool;
import com.xnfu.mc_dev_bridge.tool.l3.ReflectInspectTool;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SecurityAndLoggingTest {
    @Test
    void defaultsPermitMetadataOnlyAndRequireIndependentOptIns(@TempDir Path dir) {
        var settings = BridgeConfig.BridgeSettings.defaults();
        assertFalse(settings.enableWriteTools());
        assertFalse(settings.enableEval());
        assertEquals(BridgeConfig.SecuritySettings.defaults(), settings.security());
        assertFalse(ToolExecutor.isToolEnabled(new ScenarioRunTool(), settings));
        assertFalse(ToolExecutor.isToolEnabled(new EvalJavaTool(), settings));
        var registry = new ToolRegistry();
        registry.register(new ReflectInspectTool());
        var executor = new ToolExecutor(registry, null, null, dir, () -> settings);
        var input = JsonParser.parseString("{'className':'java.lang.Integer','memberFilter':'MAX_VALUE'}").getAsJsonObject();
        assertTrue(executor.executeBlocking("reflect.inspect", input, null).ok());
        input.addProperty("includeStaticValues", true);
        assertEquals(403, executor.executeBlocking("reflect_inspect", input, null).httpStatus());
        var write = new BridgeConfig.BridgeSettings(true, true, false, 25580, true, 30000,
                8000, 1, "structures", "screenshots", false, true);
        assertFalse(write.sameAccessAs(settings));
        assertTrue(ToolExecutor.isToolEnabled(new ScenarioRunTool(), write));
        assertFalse(ToolExecutor.isToolEnabled(new CommandRunTool(), write));
        assertFalse(ToolExecutor.isToolEnabled(new EvalJavaTool(), write));
    }

    @Test
    void authServiceVerifiesAndRotatesTokens() {
        AuthService auth = new AuthService();
        String first = auth.getToken();
        assertTrue(first.length() >= 40);
        assertTrue(auth.verifyAuthorizationHeader("Bearer " + first));
        assertTrue(auth.verifyAuthorizationHeader("bearer " + first));
        assertFalse(auth.verifyAuthorizationHeader(first));
        assertFalse(auth.verifyAuthorizationHeader("Bearer wrong"));
        assertFalse(auth.verifyAuthorizationHeader(null));

        String rotated = auth.rotateToken();
        assertNotEquals(first, rotated);
        assertFalse(auth.verifyAuthorizationHeader("Bearer " + first));
        assertTrue(auth.verifyAuthorizationHeader("Bearer " + rotated));
    }

    @Test
    void hostGuardAllowsOnlyLoopback() {
        assertTrue(HostGuard.isAllowedHost("127.0.0.1"));
        assertTrue(HostGuard.isAllowedHost("127.0.0.1:25580"));
        assertTrue(HostGuard.isAllowedHost("localhost"));
        assertTrue(HostGuard.isAllowedHost("LOCALHOST:8080"));
        assertTrue(HostGuard.isAllowedHost("[::1]:25580"));

        assertFalse(HostGuard.isAllowedHost(null));
        assertFalse(HostGuard.isAllowedHost(""));
        assertFalse(HostGuard.isAllowedHost("evil.example"));
        assertFalse(HostGuard.isAllowedHost("127.0.0.1.evil.example"));
        assertFalse(HostGuard.isAllowedHost("0.0.0.0:25580"));
        assertFalse(HostGuard.isAllowedHost("127.0.0.1:99999"));
        assertFalse(HostGuard.isAllowedHost("127.0.0.1:"));
    }

    @Test
    void pathHelpersPreventTraversal(@TempDir Path tempDir) {
        Path sub = BridgeConfig.resolveSafeGameSubdir(tempDir, "mc_dev_bridge/structures");
        assertTrue(sub.startsWith(tempDir.toAbsolutePath().normalize()));
        Path child = BridgeConfig.resolveSafeChildFile(sub, "test.nbt");
        assertTrue(child.startsWith(sub));

        assertThrows(IllegalArgumentException.class,
                () -> BridgeConfig.resolveSafeGameSubdir(tempDir, "../outside"));
        assertThrows(IllegalArgumentException.class,
                () -> BridgeConfig.resolveSafeChildFile(sub, "../../evil.nbt"));
    }

    @Test
    void discoveryWriterWritesAndCleansUp(@TempDir Path tempDir) throws Exception {
        DiscoveryWriter writer = new DiscoveryWriter(tempDir);
        writer.write("0.1.0", "1.21.1", "21.1.268", "CLIENT", tempDir, 25580, "tok", true, false, false);
        assertTrue(Files.isRegularFile(writer.getInstanceFile()));
        String json = Files.readString(writer.getInstanceFile());
        assertTrue(json.contains("\"mcpUrl\": \"http://127.0.0.1:25580/mcp\""));
        assertTrue(json.contains("\"token\": \"tok\""));
        writer.cleanup();
        assertFalse(Files.exists(writer.getInstanceFile()));
    }

    @Test
    void logRingBufferCapturesWindowWarningsAndErrors() {
        LogRingBufferAppender buffer = new LogRingBufferAppender(100);
        long startSeq = buffer.currentSeq();
        buffer.recordForTest("INFO", "net.minecraft.Test", "normal info", null);
        buffer.recordForTest("WARN", "mod.example", "something suspicious", null);
        buffer.recordForTest("ERROR", "mod.example", "boom", new IllegalStateException("bad state"));
        long endSeq = buffer.currentSeq();

        LogRingBufferAppender.WindowDiagnostics diag = buffer.captureWindowWarningsAndErrors(startSeq, endSeq, 10);
        assertEquals(1, diag.warnCount());
        assertEquals(1, diag.errorCount());
        assertEquals(2, diag.capturedLogs().size());
        assertEquals("java.lang.IllegalStateException", diag.capturedLogs().get(1).throwableClass());

        LogRingBufferAppender.QueryResult q = buffer.query("WARN", "suspicious", false, null, 0, 0, 10);
        assertEquals(1, q.entries().size());
        assertEquals("WARN", q.entries().get(0).level());
    }

    @Test
    void dedicatedWarnErrorBufferSurvivesInfoFlood() {
        LogRingBufferAppender buffer = new LogRingBufferAppender(100);
        long startSeq = buffer.currentSeq();
        buffer.recordForTest("WARN", "early.boot", "critical startup warning", null);
        buffer.recordForTest("ERROR", "early.boot", "critical startup error", new RuntimeException("boom"));
        // Flood main buffer well past its capacity of 100
        for (int i = 0; i < 500; i++) {
            buffer.recordForTest("INFO", "noisy.mod", "spam log " + i, null);
        }
        long endSeq = buffer.currentSeq();

        LogRingBufferAppender.WindowDiagnostics diag = buffer.captureWindowWarningsAndErrors(startSeq, endSeq, 10);
        assertEquals(1, diag.warnCount());
        assertEquals(1, diag.errorCount());
        assertEquals(2, diag.capturedLogs().size());

        LogRingBufferAppender.QueryResult q = buffer.query("WARN", "startup", false, null, 0, 0, 10);
        assertEquals(2, q.entries().size());
    }
}
