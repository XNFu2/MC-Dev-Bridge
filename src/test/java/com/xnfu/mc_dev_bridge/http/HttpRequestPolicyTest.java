package com.xnfu.mc_dev_bridge.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.Headers;
import com.xnfu.mc_dev_bridge.security.HostGuard;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class HttpRequestPolicyTest {
    @Test
    void authorityMustMatchTheActualListenerPort() {
        assertTrue(HostGuard.isAllowedHost("localhost:25581", 25581));
        assertTrue(HostGuard.isAllowedHost("127.0.0.1:25581", 25581));
        assertTrue(HostGuard.isAllowedHost("[::1]:25581", 25581));
        assertFalse(HostGuard.isAllowedHost("localhost:25580", 25581));
        assertFalse(HostGuard.isAllowedHost("localhost", 25581));
        assertTrue(HostGuard.isAllowedHost("localhost", 80));
    }

    @Test
    void nativeAndSameOriginRequestsAreSupported() {
        Headers headers = new Headers();
        String host = "127.0.0.1:25581";
        assertTrue(GuardedHttpHandler.trustedSource(headers, host));
        headers.set("Origin", "http://" + host);
        headers.set("Sec-Fetch-Site", "same-origin");
        assertTrue(GuardedHttpHandler.trustedSource(headers, host));
        assertFalse(GuardedHttpHandler.trustedSource(headers, "localhost:25581"));
        headers.set("Sec-Fetch-Site", "cross-site");
        assertFalse(GuardedHttpHandler.trustedSource(headers, host));
        headers.add("Origin", "http://" + host);
        assertNull(GuardedHttpHandler.single(headers, "Origin"));
    }

    @Test
    void onlyLegacyNativeRestMayOmitTheJsonMediaType() {
        Headers headers = new Headers();
        assertTrue(GuardedHttpHandler.acceptsJson(headers, false));
        assertFalse(GuardedHttpHandler.acceptsJson(headers, true));
        headers.set("Sec-Fetch-Site", "same-origin");
        assertFalse(GuardedHttpHandler.acceptsJson(headers, false));
        for (boolean mcp : new boolean[]{false, true}) {
            headers.set("Content-Type", "application/json; charset=utf-8");
            assertTrue(GuardedHttpHandler.acceptsJson(headers, mcp));
            headers.set("Content-Type", "Application/Json; charset=\"UTF-8\"");
            assertTrue(GuardedHttpHandler.acceptsJson(headers, mcp));
            headers.set("Content-Type", "text/plain");
            assertFalse(GuardedHttpHandler.acceptsJson(headers, mcp));
            headers.set("Content-Type", "application/json; charset=UTF-16");
            assertFalse(GuardedHttpHandler.acceptsJson(headers, mcp));
        }
    }

    @Test
    void requestBytesAreBoundedAndDecodedAsUtf8() throws Exception {
        String message = "{\"msg\":\"测试\"}";
        var bytes = message.getBytes(StandardCharsets.UTF_8);
        assertEquals(message, JsonCodec.readBodyUtf8(new ByteArrayInputStream(bytes), -1));
        assertThrows(CharacterCodingException.class,
                () -> JsonCodec.readBodyUtf8(new ByteArrayInputStream(new byte[]{(byte) 0xC3}), 1));
        assertThrows(JsonCodec.BodyTooLargeException.class,
                () -> JsonCodec.readBodyUtf8(InputStream.nullInputStream(), JsonCodec.MAX_BODY_BYTES + 1L));
        assertThrows(JsonCodec.BodyTooLargeException.class,
                () -> JsonCodec.readBodyUtf8(new ByteArrayInputStream(new byte[JsonCodec.MAX_BODY_BYTES + 1]), -1));
    }

    @Test
    void nestingCountsContainersOnlyAndPreservesScalars() {
        String atLimit = "{\"v\":" + "[".repeat(JsonCodec.MAX_DEPTH - 1)
                + "\"[{}]\",null,1234.50,true" + "]".repeat(JsonCodec.MAX_DEPTH - 1) + "}";
        assertEquals(atLimit, JsonCodec.parseObject(atLimit).toString());
        assertThrows(IllegalArgumentException.class, () -> JsonCodec.parseObject("{\"v\":" + atLimit + "}"));
        assertThrows(IllegalArgumentException.class, () -> JsonCodec.parseObject("{\"key\":1,\"key\":2}"));
        assertThrows(IllegalArgumentException.class, () -> JsonCodec.parseObject("{} {}"));
        assertThrows(IllegalArgumentException.class, () -> JsonCodec.parseObject(
                "{\"items\":[" + "null,".repeat(JsonCodec.MAX_VALUES - 2) + "null]}"));
    }

    @Test
    void sessionIdleTimeoutRefreshesAndRevocationIsImmediate() {
        var clock = new AtomicLong();
        var authorized = new AtomicBoolean(true);
        var sessions = new McpSessions(clock::get);
        String first = sessions.create(authorized::get);
        clock.addAndGet(McpSessions.IDLE_NANOS - 1);
        assertTrue(sessions.accept(first, false));
        clock.addAndGet(McpSessions.IDLE_NANOS - 1);
        assertTrue(sessions.accept(first, true));
        assertFalse(sessions.accept(first, false));
        String second = sessions.create(authorized::get);
        clock.addAndGet(McpSessions.IDLE_NANOS);
        assertFalse(sessions.accept(second, false));
        String third = sessions.create(authorized::get);
        authorized.set(false);
        assertFalse(sessions.accept(third, false));
    }

    @Test
    void evictsTheLeastRecentlyUsedSessionWhenFull() {
        var sessions = new McpSessions(() -> 0L);
        String first = sessions.create(() -> true);
        String second = sessions.create(() -> true);
        for (int i = 2; i < McpSessions.MAX_SESSIONS; i++) {
            sessions.create(() -> true);
        }
        assertTrue(sessions.accept(first, false));
        sessions.create(() -> true);
        assertFalse(sessions.accept(second, false));
        assertTrue(sessions.accept(first, false));
    }
}
