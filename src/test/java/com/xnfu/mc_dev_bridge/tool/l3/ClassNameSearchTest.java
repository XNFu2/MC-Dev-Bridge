package com.xnfu.mc_dev_bridge.tool.l3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassNameSearchTest {
    private static final Runnable ACTIVE = () -> {};

    @Test
    void packageSearchDeduplicatesBeforeLimitAndRefreshesDevelopmentDirectories(@TempDir Path dir) throws IOException {
        Path first = Files.createDirectories(dir.resolve("first/sample/probe"));
        Path second = Files.createDirectories(dir.resolve("second/sample/probe"));
        Files.createFile(first.resolve("Alpha.class"));
        Files.createFile(second.resolve("Alpha.class"));
        Files.createFile(first.resolve("Alpha$Inner.class"));
        Files.createFile(first.resolve("module-info.class"));
        Files.createFile(Files.createDirectories(second.resolve("nested")).resolve("Beta.class"));
        URL[] urls = {dir.resolve("first").toUri().toURL(), dir.resolve("second").toUri().toURL()};
        try (URLClassLoader loader = new URLClassLoader(urls, null)) {
            ClassNameSearch search = new ClassNameSearch(loader);
            JsonObject page = search.search(null, "sample.probe", false, 2, false, ACTIVE);
            assertEquals(2, page.get("count").getAsInt());
            assertFalse(page.get("cacheHit").getAsBoolean());
            assertFalse(page.get("truncated").getAsBoolean());
            assertEquals("sample.probe.Alpha", page.getAsJsonArray("classes").get(0).getAsString());
            assertEquals("sample.probe.nested.Beta", page.getAsJsonArray("classes").get(1).getAsString());

            page.getAsJsonArray("classes").remove(0);
            Files.createFile(second.resolve("Gamma.class"));
            JsonObject cached = search.search(null, "sample/probe/", false, 2, false, ACTIVE);
            assertTrue(cached.get("cacheHit").getAsBoolean());
            assertEquals(2, cached.getAsJsonArray("classes").size());
            assertFalse(cached.get("truncated").getAsBoolean());
            JsonObject refreshed = search.search(null, "sample.probe", false, 2, true, ACTIVE);
            assertFalse(refreshed.get("cacheHit").getAsBoolean());
            assertTrue(refreshed.get("truncated").getAsBoolean());
            assertEquals(2, refreshed.get("count").getAsInt());
            assertEquals(3, search.search(null, "sample.probe", false, 10, false, ACTIVE).get("count").getAsInt());
            assertEquals(2, search.search("ALPHA", "sample.probe", true, 10, false, ACTIVE).get("count").getAsInt());
            assertTrue(search.search("alpha", "sample.probe", true, 10, false, ACTIVE).get("cacheHit").getAsBoolean());
            assertEquals(1, search.search("alpha", "sample.probe", false, 10, false, ACTIVE).get("count").getAsInt());
            search.clear();
            assertFalse(search.search("alpha", "sample.probe", false, 10, false, ACTIVE).get("cacheHit").getAsBoolean());
        }
    }

    @Test
    void jarFallbackDoesNotMatchSiblingPackages(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("probe.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            for (String item : List.of("sample/probe/", "sample/probe/A.class", "sample/probeX/B.class")) {
                out.putNextEntry(new JarEntry(item));
                out.closeEntry();
            }
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[]{file.toUri().toURL()}, null)) {
            JsonObject result = new ClassNameSearch(loader).search(null, "sample.probe", false, 1, false, ACTIVE);
            assertEquals(1, result.get("count").getAsInt());
            assertEquals("sample.probe.A", result.getAsJsonArray("classes").get(0).getAsString());
            assertFalse(result.get("truncated").getAsBoolean());
        }
    }

    @Test
    void namedModuleSearchHonorsCancellationAndDoesNotCachePartialResults() {
        ClassNameSearch search = new ClassNameSearch(getClass().getClassLoader());
        AtomicInteger checks = new AtomicInteger();
        BridgeException error = assertThrows(BridgeException.class, () ->
                search.search("java.lang.String", "java.lang", false, 1, false, () -> {
                    if (checks.incrementAndGet() == 2) throw BridgeException.timeout("cancelled");
                }));
        assertEquals("TIMEOUT", error.getCode());
        JsonObject result = search.search("java.lang.String", "java.lang", false, 1, false, ACTIVE);
        assertFalse(result.get("cacheHit").getAsBoolean());
        assertTrue(result.get("truncated").getAsBoolean());
        assertEquals(1, result.get("count").getAsInt());
        assertTrue(result.getAsJsonArray("classes").get(0).getAsString().startsWith("java.lang.String"));
    }

    @Test
    void cacheBoundIncludesEmptyPagesAndKeysAreLoaderLocal() {
        ClassNameSearch first = new ClassNameSearch(getClass().getClassLoader());
        ClassNameSearch second = new ClassNameSearch(getClass().getClassLoader());
        String pkg = "sample.probe";
        assertFalse(first.search("0", pkg, false, 1, false, ACTIVE).get("cacheHit").getAsBoolean());
        assertFalse(second.search("0", pkg, false, 1, false, ACTIVE).get("cacheHit").getAsBoolean());
        for (int i = 1; i <= 64; i++) first.search(Integer.toString(i), pkg, false, 1, false, ACTIVE);
        assertFalse(first.search("0", pkg, false, 1, false, ACTIVE).get("cacheHit").getAsBoolean());
        assertTrue(second.search("0", pkg, false, 1, false, ACTIVE).get("cacheHit").getAsBoolean());
    }
}
