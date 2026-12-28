package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

final class LogAppenderStartupTest {
    @Test
    void firstCallbackDoesNotLoadBridgeClassesUnderTheMixinLock() throws Exception {
        // Isolate the appender even if other tests have already used it.
        Class<?> type = LogRingBufferAppender.class;
        URL classes = type.getProtectionDomain().getCodeSource().getLocation();
        List<String> loads = new ArrayList<>();
        try (var loader = new URLClassLoader(new URL[]{classes}, type.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(type.getPackageName() + ".")) return super.loadClass(name, resolve);
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loads.add(name);
                    loaded = findClass(name);
                }
                if (resolve) resolveClass(loaded);
                return loaded;
            }
        }) {
            var appender = (Appender) loader.loadClass(type.getName()).getConstructor(int.class).newInstance(8);
            appender.start();
            try {
                loads.clear();
                appender.append(Log4jLogEvent.newBuilder().setLevel(Level.DEBUG)
                        .setMessage(new SimpleMessage("Mixing classes")).build());
                appender.append(Log4jLogEvent.newBuilder().setLevel(Level.WARN)
                        .setThrown(new IllegalStateException("test")).build());
                assertEquals(List.of(), loads);
                assertEquals(2L, appender.getClass().getMethod("currentSeq").invoke(appender));
            } finally {
                appender.stop();
            }
        }
    }
}
