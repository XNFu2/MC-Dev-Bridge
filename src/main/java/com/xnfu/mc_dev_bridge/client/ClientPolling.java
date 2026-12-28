package com.xnfu.mc_dev_bridge.client;

import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** One outstanding sample at a time. Samples and frame accounting only run on the client thread. */
final class ClientPolling {
    private static long frame;

    private ClientPolling() {}

    static void frameRendered() {
        frame++;
    }

    static long deadline(int timeoutMs) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    static <T> CompletableFuture<T> until(ToolContext ctx, long deadline, int intervalMs,
                                           String timeoutMessage, Callable<T> sample) {
        return ctx.scheduler().supplyClient(() -> {
            ctx.checkActive();
            if (System.nanoTime() - deadline >= 0) {
                throw BridgeException.timeout(timeoutMessage);
            }
            return sample.call();
        }).thenCompose(value -> {
            if (value != null) {
                return CompletableFuture.completedFuture(value);
            }
            var delay = CompletableFuture.delayedExecutor(intervalMs, TimeUnit.MILLISECONDS);
            return CompletableFuture.completedFuture(null).thenComposeAsync(
                    unused -> until(ctx, deadline, intervalMs, timeoutMessage, sample), delay);
        });
    }

    static final class Stability {
        private final long nanos;
        private final int frames;
        private long since;
        private long startFrame;
        private boolean tracking;

        Stability(int stableMs, int stableFrames) {
            nanos = TimeUnit.MILLISECONDS.toNanos(stableMs);
            frames = stableFrames;
        }

        boolean matches(boolean nowMatches) {
            return sample(nowMatches, System.nanoTime(), frame);
        }

        boolean sample(boolean nowMatches, long now, long currentFrame) {
            if (!nowMatches) {
                tracking = false;
                return false;
            }
            if (!tracking) {
                tracking = true;
                since = now;
                startFrame = currentFrame;
            }
            return now - since >= nanos && currentFrame - startFrame >= frames;
        }
    }
}
