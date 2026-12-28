package com.xnfu.mc_dev_bridge.tool.l3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xnfu.mc_dev_bridge.tool.l3.EvalCompilationCache.Source;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class EvalCompilationCacheTest {
    private static final Source SOURCE = new Source("42", null, List.of());
    private static InMemoryJavaCompiler.CompiledEval sample;

    @BeforeAll
    static void compileOnce() {
        sample = InMemoryJavaCompiler.compileSnippet("42", List.of(), EvalCompilationCacheTest.class.getClassLoader());
    }

    @Test
    void immutableKeysSeparateModesAndOrderedImportsAndHonorLruAndIdleTimeout() {
        AtomicLong clock = new AtomicLong();
        var cache = new EvalCompilationCache(2, 8192, clock::get, key -> sample);
        Source a = new Source("42", null, List.of("a", "b"));
        Source b = new Source("42", null, List.of("b", "a"));
        Source c = new Source("42", "A", List.of("a", "b"));
        assertFalse(cache.get(a).join().cacheHit());
        assertFalse(cache.get(b).join().cacheHit());
        assertTrue(cache.get(a).join().cacheHit());
        assertFalse(cache.get(c).join().cacheHit());
        assertTrue(cache.get(a).join().cacheHit());
        assertFalse(cache.get(b).join().cacheHit());
        clock.addAndGet(TimeUnit.MINUTES.toNanos(11));
        assertFalse(cache.get(b).join().cacheHit());
    }

    @Test
    void respectsByteLimitAndDoesNotRetainFailures() {
        var calls = new AtomicInteger();
        long limit = sample.bytecodeBytes() + SOURCE.estimatedBytes();
        var cache = new EvalCompilationCache(32, limit, System::nanoTime, key -> {
            if (calls.incrementAndGet() == 1) throw new IllegalArgumentException("compile failed");
            return sample;
        });
        assertThrows(CompletionException.class, () -> cache.get(SOURCE).join());
        assertFalse(cache.get(SOURCE).join().cacheHit());
        assertTrue(cache.get(SOURCE).join().cacheHit());
        var big = new Source("123", null, List.of());
        assertFalse(cache.get(big).join().cacheHit());
        assertFalse(cache.get(big).join().cacheHit());
        assertTrue(cache.get(SOURCE).join().cacheHit());
        assertFalse(cache.get(new Source("24", null, List.of())).join().cacheHit());
        assertFalse(cache.get(SOURCE).join().cacheHit());
        assertEquals(6, calls.get());
    }

    @Test
    void joinsPendingCompileWithoutBlockingOrSharingCancellation() throws Exception {
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        var cache = new EvalCompilationCache(32, 8192, System::nanoTime, key -> {
            calls.incrementAndGet();
            started.complete(null);
            release.orTimeout(10, TimeUnit.SECONDS).join();
            return sample;
        });
        var owner = CompletableFuture.supplyAsync(() -> cache.get(SOURCE).join());
        try {
            started.get(10, TimeUnit.SECONDS);
            cache.get(SOURCE).cancel(false);
            var shared = cache.get(SOURCE);
            assertFalse(shared.isDone());
            release.complete(null);
            assertFalse(owner.get(10, TimeUnit.SECONDS).shared());
            assertTrue(shared.get(10, TimeUnit.SECONDS).shared());
            assertTrue(cache.get(SOURCE).join().cacheHit());
            assertEquals(1, calls.get());
        } finally {
            release.complete(null);
        }
    }
}
