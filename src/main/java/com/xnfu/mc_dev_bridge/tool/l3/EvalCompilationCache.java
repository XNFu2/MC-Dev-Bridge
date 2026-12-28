package com.xnfu.mc_dev_bridge.tool.l3;

import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.l3.InMemoryJavaCompiler.CompiledEval;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * One generation per tool, parent loader and fixed compiler configuration.
 * Only successful bytecode is retained. Neither contexts nor defined classes belong in this cache.
 */
final class EvalCompilationCache {
    record Source(String code, String className, List<String> imports) {
        Source {
            imports = List.copyOf(imports);
        }

        long estimatedBytes() {
            long bytes = 2L * code.length() + (className == null ? 0L : 2L * className.length());
            for (String name : imports) {
                bytes += 48L + 2L * name.length();
            }
            return bytes;
        }
    }

    record Result(CompiledEval compiled, boolean cacheHit, boolean shared, long phaseMs) {}

    private record Entry(CompiledEval compiled, long weight, long lastUsed) {}

    private final LinkedHashMap<Source, Entry> ready = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<Source, CompletableFuture<CompiledEval>> pending = new HashMap<>();
    private final Function<Source, CompiledEval> compiler;
    private final LongSupplier clock;
    private final int maxEntries;
    private final long maxBytes;
    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(10);
    private long weight;

    EvalCompilationCache(ClassLoader loader) {
        this(32, 8L * 1024 * 1024, System::nanoTime, source -> source.className() == null
                ? InMemoryJavaCompiler.compileSnippet(source.code(), source.imports(), loader)
                : InMemoryJavaCompiler.compileClass(source.className(), source.code(), loader));
    }

    EvalCompilationCache(int maxEntries, long maxBytes, LongSupplier clock, Function<Source, CompiledEval> compiler) {
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.clock = clock;
        this.compiler = compiler;
    }

    CompletableFuture<Result> get(Source source) {
        long start = clock.getAsLong();
        CompletableFuture<CompiledEval> compilation;
        boolean shared;
        synchronized (this) {
            long now = clock.getAsLong();
            while (!ready.isEmpty() && now - ready.firstEntry().getValue().lastUsed() >= IDLE_NANOS) {
                weight -= ready.pollFirstEntry().getValue().weight();
            }
            Entry entry = ready.get(source);
            if (entry != null) {
                ready.put(source, new Entry(entry.compiled(), entry.weight(), now));
                return CompletableFuture.completedFuture(new Result(entry.compiled(), true, false, elapsed(start)));
            }
            compilation = pending.get(source);
            shared = compilation != null;
            if (!shared) {
                compilation = new CompletableFuture<>();
                pending.put(source, compilation);
            }
        }

        // javac and future continuations must never run while holding the cache lock.
        if (!shared) {
            try {
                CompiledEval compiled = compiler.apply(source);
                remember(source, compiled);
                compilation.complete(compiled);
            } catch (InMemoryJavaCompiler.CompileFailedException ex) {
                compilation.completeExceptionally(new BridgeException(
                        "COMPILE_ERROR", 400, ex.getMessage(), ex.getDiagnosticsJson()));
            } catch (Throwable ex) {
                compilation.completeExceptionally(ex);
            } finally {
                synchronized (this) {
                    pending.remove(source);
                }
            }
        }
        return compilation.thenApply(compiled -> new Result(compiled, false, shared, elapsed(start)));
    }

    private long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - start);
    }

    private synchronized void remember(Source source, CompiledEval compiled) {
        long bytes = compiled.bytecodeBytes() + source.estimatedBytes();
        if (bytes > maxBytes) {
            return;
        }
        while (ready.size() >= maxEntries || weight + bytes > maxBytes) {
            weight -= ready.pollFirstEntry().getValue().weight();
        }
        ready.put(source, new Entry(compiled, bytes, clock.getAsLong()));
        weight += bytes;
    }
}
