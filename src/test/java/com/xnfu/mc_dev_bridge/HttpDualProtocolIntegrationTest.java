package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xnfu.mc_dev_bridge.config.BridgeConfig;
import com.xnfu.mc_dev_bridge.http.BridgeHttpServer;
import com.xnfu.mc_dev_bridge.http.McpHttpHandler;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import com.xnfu.mc_dev_bridge.scheduler.DualSideScheduler;
import com.xnfu.mc_dev_bridge.scheduler.TickDelayScheduler;
import com.xnfu.mc_dev_bridge.security.AuthService;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.ToolExecutor;
import com.xnfu.mc_dev_bridge.tool.ToolRegistry;
import com.xnfu.mc_dev_bridge.tool.l2.ScenarioRunTool;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HttpDualProtocolIntegrationTest {
    private AuthService auth;
    private LogRingBufferAppender logBuffer;
    private BridgeHttpServer server;
    private AtomicReference<BridgeConfig.BridgeSettings> settingsRef;
    private HttpClient client;
    private int port;
    private final TickDelayScheduler ticks = new TickDelayScheduler();
    private final ToolRegistry registry = new ToolRegistry();

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        auth = new AuthService("test-secret-token");
        logBuffer = new LogRingBufferAppender(200);
        settingsRef = new AtomicReference<>(BridgeConfig.BridgeSettings.defaults());

        registry.register(new SimpleTool("echo.test", ToolAccessLevel.READ, (args, ctx) -> {
            ctx.logBuffer().recordForTest("WARN", "echo.test", "simulated warning", null);
            JsonObject out = new JsonObject();
            out.add("echo", args.deepCopy());
            return CompletableFuture.completedFuture(out);
        }));
        registry.register(new SimpleTool("write.test", ToolAccessLevel.WRITE, (args, ctx) ->
                CompletableFuture.completedFuture(new JsonObject())));
        registry.register(new SimpleTool("eval.test", ToolAccessLevel.EVAL, (args, ctx) ->
                CompletableFuture.completedFuture(new JsonObject())));
        registry.register(new SimpleTool("shot.test", ToolAccessLevel.READ, (args, ctx) -> {
            JsonObject out = new JsonObject();
            out.addProperty("mimeType", "image/png");
            out.addProperty("imageBase64", "AAECAw==");
            out.addProperty("width", 1);
            return CompletableFuture.completedFuture(out);
        }));
        registry.register(new SimpleTool("slow.test", ToolAccessLevel.READ, (args, ctx) ->
                CompletableFuture.supplyAsync(() -> {
                    try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                    JsonObject out = new JsonObject();
                    out.addProperty("done", true);
                    return out;
                })));

        DualSideScheduler scheduler = new DualSideScheduler(ticks);
        ToolExecutor executor = new ToolExecutor(registry, scheduler, logBuffer, tempDir, settingsRef::get);
        server = new BridgeHttpServer(auth, registry, executor, settingsRef::get, "0.1.0");
        server.start(0, true);
        port = server.getActualPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void restEndpointsEnforceAuthAndSupportDualNames() throws Exception {
        // Health probe needs no token
        HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("\"ok\":true"));

        // Missing token -> 401
        HttpResponse<String> unauth = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauth.statusCode());

        // Tools list -> 200
        HttpResponse<String> list = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, list.statusCode());
        assertTrue(list.body().contains("echo_test"));

        // Call via dot name and underscore name
        for (String name : new String[]{"echo.test", "echo_test"}) {
            HttpResponse<String> res = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/" + name))
                            .header("Authorization", "Bearer " + auth.getToken())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"msg\":\"hi\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, res.statusCode());
            JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
            assertTrue(json.get("ok").getAsBoolean());
            assertEquals("echo.test", json.get("tool").getAsString());
            assertEquals("echo_test", json.get("mcpName").getAsString());
            assertEquals(1, json.getAsJsonObject("diagnostics").get("warnCount").getAsInt());
        }

        // EVAL disabled by default -> 403 TOOL_DISABLED
        HttpResponse<String> evalRes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/eval.test"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, evalRes.statusCode());
        assertTrue(evalRes.body().contains("TOOL_DISABLED"));

        // Disable write tools -> 403 TOOL_DISABLED
        BridgeConfig.BridgeSettings d = BridgeConfig.BridgeSettings.defaults();
        settingsRef.set(new BridgeConfig.BridgeSettings(
                true, false, false, d.port(), true, d.defaultTimeoutMs(), d.logBufferCapacity(),
                d.maxConcurrentRequests(), d.structureDir(), d.screenshotDir(), false, true
        ));
        HttpResponse<String> writeRes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/write_test"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, writeRes.statusCode());
        assertTrue(writeRes.body().contains("TOOL_DISABLED"));
    }

    @Test
    void hostGuardRejectsEvilHostHeader() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/health HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = reader.readLine();
            assertNotNull(statusLine);
            assertTrue(statusLine.contains("403"), "Expected 403, got: " + statusLine);
        }
    }

    @Test
    void mcpStreamableHttpLifecycle() throws Exception {
        // GET /mcp -> 405
        HttpResponse<String> getRes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(405, getRes.statusCode());

        // initialize
        HttpResponse<String> initRes = postMcp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}");
        assertEquals(200, initRes.statusCode());
        String sessionId = initRes.headers().firstValue(McpHttpHandler.SESSION_HEADER).orElse("");
        assertFalse(sessionId.isBlank());
        assertTrue(initRes.body().contains("\"protocolVersion\":\"2025-03-26\""));

        // notifications/initialized -> 202
        HttpResponse<String> notifRes = postMcp("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertEquals(202, notifRes.statusCode());

        // ping
        HttpResponse<String> pingRes = postMcp("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}");
        assertEquals(200, pingRes.statusCode());

        // tools/list returns underscore names
        HttpResponse<String> toolsRes = postMcp("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{}}");
        assertEquals(200, toolsRes.statusCode());
        assertTrue(toolsRes.body().contains("\"name\":\"echo_test\""));

        // tools/call accepts both underscore and dot names
        for (String name : new String[]{"echo_test", "echo.test"}) {
            HttpResponse<String> callRes = postMcp(
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name + "\",\"arguments\":{\"k\":\"v\"}}}"
            );
            assertEquals(200, callRes.statusCode());
            JsonObject result = JsonParser.parseString(callRes.body()).getAsJsonObject().getAsJsonObject("result");
            assertFalse(result.get("isError").getAsBoolean());
            assertEquals("echo.test", result.getAsJsonObject("structuredContent").get("tool").getAsString());
        }

        // REST keeps imageBase64, MCP lifts it to content[type=image] and strips duplicate base64 from text/structuredContent
        HttpResponse<String> restShot = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/shot.test"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, restShot.statusCode());
        assertTrue(restShot.body().contains("\"imageBase64\":\"AAECAw==\""));

        HttpResponse<String> mcpShot = postMcp(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"shot_test\",\"arguments\":{}}}"
        );
        JsonObject shotResult = JsonParser.parseString(mcpShot.body()).getAsJsonObject().getAsJsonObject("result");
        assertEquals(2, shotResult.getAsJsonArray("content").size());
        assertEquals("image", shotResult.getAsJsonArray("content").get(1).getAsJsonObject().get("type").getAsString());
        assertFalse(shotResult.getAsJsonObject("structuredContent").getAsJsonObject("data").has("imageBase64"));

        // DELETE /mcp -> 204
        HttpResponse<String> delRes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .header(McpHttpHandler.SESSION_HEADER, sessionId)
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, delRes.statusCode());
    }

    @Test
    void restAndMcpPreserveFailedBusinessResultsEvenWhenDispatchSucceeds() throws Exception {
        settingsRef.set(commandTestSettings());
        ticks.onServerStarted();
        registry.register(new ScenarioRunTool());
        registry.register(new SimpleTool("command.run", ToolAccessLevel.WRITE, (args, ctx) ->
                CompletableFuture.completedFuture(JsonParser.parseString("{\"succeeded\":false}"))));
        registry.register(new SimpleTool("world.set_blocks", ToolAccessLevel.WRITE, (args, ctx) ->
                CompletableFuture.completedFuture(JsonParser.parseString(
                        "{\"placed\":0,\"errors\":[{\"index\":0,\"message\":\"unloaded\"}]}"))));
        String input = """
                {"report":"failures","steps":[
                  {"type":"command","command":"bridge_nonexistent_qa"},
                  {"type":"set_blocks","blocks":[{"pos":[100000,70,100000],"state":"minecraft:stone"}]},
                  {"type":"assert","check":"no_errors"}]}
                """;
        HttpResponse<String> rest = postScenario(input);
        assertEquals(200, rest.statusCode());
        var mcp = postMcp("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"scenario_run","arguments":%s}}
                """.formatted(input));
        var result = JsonParser.parseString(mcp.body()).getAsJsonObject().getAsJsonObject("result");
        assertFalse(result.get("isError").getAsBoolean());
        for (var response : java.util.List.of(JsonParser.parseString(rest.body()).getAsJsonObject(),
                                               result.getAsJsonObject("structuredContent"))) {
            assertTrue(response.get("ok").getAsBoolean());
            JsonObject data = response.getAsJsonObject("data");
            assertEquals("FAIL", data.get("status").getAsString());
            assertEquals(3, data.get("stepCount").getAsInt());
            var failures = data.getAsJsonArray("steps");
            assertEquals(2, failures.size());
            assertEquals("COMMAND_FAILED", failures.get(0).getAsJsonObject().get("error").getAsString());
            assertEquals("BLOCK_PLACEMENT_FAILED", failures.get(1).getAsJsonObject().get("error").getAsString());
        }
    }

    @Test
    void pausedTickDeadlineReleasesPermitAndCannotRunCleanupLater() throws Exception {
        ticks.onServerStarted();
        registry.register(new ScenarioRunTool());
        var mutated = new java.util.concurrent.atomic.AtomicBoolean();
        registry.register(new SimpleTool("command.run", ToolAccessLevel.WRITE, (args, ctx) -> {
            mutated.set(true);
            return CompletableFuture.completedFuture(new JsonObject());
        }));
        settingsRef.set(commandTestSettings());
        var expired = postScenario("""
                {"timeoutMs":150,"steps":[{"type":"wait_ticks","ticks":1},
                 {"type":"command","command":"cleanup","always":true}]}
                """);
        assertEquals(408, expired.statusCode());
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        HttpResponse<String> next;
        do {
            Thread.sleep(10);
            next = postScenario("{\"steps\":[{\"type\":\"assert\",\"check\":\"no_errors\"}]}");
        } while (next.statusCode() == 429 && System.nanoTime() < end);
        assertEquals(200, next.statusCode());
        ticks.onServerTickPost();
        assertFalse(mutated.get());
    }

    @Test
    void mcpCallsRequireAnIdAndRejectMalformedArgumentsBeforeExecution() throws Exception {
        var invoked = new java.util.concurrent.atomic.AtomicBoolean();
        registry.register(new SimpleTool("test.mutation", ToolAccessLevel.WRITE, (args, ctx) -> {
            invoked.set(true);
            return CompletableFuture.completedFuture(new JsonObject());
        }));
        settingsRef.set(commandTestSettings());
        var missing = postMcp("""
                {"jsonrpc":"2.0","method":"tools/call","params":{"name":"test_mutation"}}
                """);
        assertEquals(400, missing.statusCode());
        var invalid = postMcp("""
                {"jsonrpc":"2.0","id":123,"method":"tools/call","params":{"name":"test_mutation","arguments":[]}}
                """);
        assertTrue(invalid.body().contains("-32602"));
        assertFalse(invoked.get());
    }

    private static BridgeConfig.BridgeSettings commandTestSettings() {
        return new BridgeConfig.BridgeSettings(true, true, false, 25580, true, 30000,
                8000, 4000, 1, "structures", "screenshots", false, true,
                new BridgeConfig.SecuritySettings(true, 2, false, false, false));
    }

    private HttpResponse<String> postScenario(String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/scenario.run"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void waitTimeoutMsExtendsEffectiveTimeout() throws Exception {
        BridgeConfig.BridgeSettings d = BridgeConfig.BridgeSettings.defaults();
        // Force a tiny default timeout (50ms) so slow.test (150ms) fails without waitTimeoutMs and succeeds with it.
        settingsRef.set(new BridgeConfig.BridgeSettings(
                true, true, false, d.port(), true, 50, d.logBufferCapacity(),
                d.maxConcurrentRequests(), d.structureDir(), d.screenshotDir(), false, true
        ));

        HttpResponse<String> timedOut = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/slow.test"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(408, timedOut.statusCode());

        HttpResponse<String> extended = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tools/slow.test"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"waitTimeoutMs\":2000}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, extended.statusCode());
        assertTrue(extended.body().contains("\"done\":true"));
    }

    private HttpResponse<String> postMcp(String body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                        .header("Authorization", "Bearer " + auth.getToken())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static final class SimpleTool implements BridgeTool {
        private final String name;
        private final ToolAccessLevel level;
        private final java.util.function.BiFunction<JsonObject, ToolContext, CompletableFuture<JsonElement>> handler;

        private SimpleTool(
                String name,
                ToolAccessLevel level,
                java.util.function.BiFunction<JsonObject, ToolContext, CompletableFuture<JsonElement>> handler
        ) {
            this.name = name;
            this.level = level;
            this.handler = handler;
        }

        @Override
        public String canonicalName() {
            return name;
        }

        @Override
        public String description() {
            return "Test tool " + name;
        }

        @Override
        public ToolAccessLevel accessLevel() {
            return level;
        }

        @Override
        public JsonObject inputSchema() {
            JsonObject obj = new JsonObject();
            obj.addProperty("type", "object");
            obj.add("properties", new JsonObject());
            return obj;
        }

        @Override
        public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
            return handler.apply(args, ctx);
        }
    }
}
