package com.xnfu.mc_dev_bridge.tool.l3;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;

/**
 * In-memory {@link ForwardingJavaFileManager} that resolves bytecode from NeoForge's
 * {@code TransformingClassLoader} and JPMS {@code ModuleLayer} without touching disk.
 */
final class ModuleAwareFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
    private static final Map<String, List<ClassEntry>> CACHED_PACKAGE_INDEX = new HashMap<>();
    private static final Map<String, ClassEntry> CACHED_CLASS_INDEX = new HashMap<>();
    private static volatile boolean indexBuilt = false;
    private static final Object INDEX_LOCK = new Object();

    private final ClassLoader classLoader;
    private final Map<String, ByteArrayOutputStream> compiledOutputs = new LinkedHashMap<>();

    ModuleAwareFileManager(StandardJavaFileManager delegate, ClassLoader classLoader) {
        super(delegate);
        this.classLoader = classLoader;
        ensureIndexBuilt();
    }

    Map<String, byte[]> getCompiledBytes() {
        Map<String, byte[]> result = new LinkedHashMap<>();
        for (Map.Entry<String, ByteArrayOutputStream> entry : compiledOutputs.entrySet()) {
            result.put(entry.getKey(), entry.getValue().toByteArray());
        }
        return result;
    }

    private void ensureIndexBuilt() {
        if (indexBuilt) {
            return;
        }
        synchronized (INDEX_LOCK) {
            if (indexBuilt) {
                return;
            }
            Set<String> indexedBinaryNames = new HashSet<>();

            // Primary: index all NeoForge-loaded mod files (MC, NeoForge, dev dirs, and third-party mods) via SecureJar.getRootPath().
            indexLoadedModFiles(indexedBinaryNames);

            Set<ModuleLayer> visitedLayers = new LinkedHashSet<>();
            Set<String> visitedModules = new LinkedHashSet<>();
            Deque<ModuleLayer> queue = new ArrayDeque<>();

            ModuleLayer modLayer = ModuleAwareFileManager.class.getModule().getLayer();
            if (modLayer != null) {
                queue.add(modLayer);
            }
            ModuleLayer boot = ModuleLayer.boot();
            if (boot != null) {
                queue.add(boot);
            }

            while (!queue.isEmpty()) {
                ModuleLayer layer = queue.poll();
                if (!visitedLayers.add(layer)) {
                    continue;
                }
                for (ResolvedModule rm : layer.configuration().modules()) {
                    String modName = rm.name();
                    // System java.*/jdk.* modules are resolved natively by StandardJavaFileManager.
                    if (modName.startsWith("java.") || modName.startsWith("jdk.")) {
                        continue;
                    }
                    if (!visitedModules.add(modName)) {
                        continue;
                    }
                    ModuleReference ref = rm.reference();
                    try (ModuleReader reader = ref.open()) {
                        Stream<String> list = reader.list();
                        if (list == null) {
                            continue;
                        }
                        try (Stream<String> closable = list) {
                            closable.filter(r -> r != null && r.endsWith(".class") && !r.equals("module-info.class"))
                                    .forEach(resource -> {
                                        String binaryName = resource.substring(0, resource.length() - 6).replace('/', '.');
                                        if (indexedBinaryNames.add(binaryName)) {
                                            int lastSlash = resource.lastIndexOf('/');
                                            String pkg = lastSlash >= 0 ? resource.substring(0, lastSlash).replace('/', '.') : "";
                                            ClassEntry ce = new ClassEntry(binaryName, resource, ref, null);
                                            CACHED_PACKAGE_INDEX
                                                    .computeIfAbsent(pkg, k -> new ArrayList<>())
                                                    .add(ce);
                                            CACHED_CLASS_INDEX.putIfAbsent(binaryName, ce);
                                        }
                                    });
                        }
                    } catch (Throwable ignored) {
                        // Skip unreadable or custom SecureJar modules returning null/error streams.
                    }
                }
                for (ModuleLayer parent : layer.parents()) {
                    if (!visitedLayers.contains(parent)) {
                        queue.add(parent);
                    }
                }
            }
            indexBuilt = true;
        }
    }

    private void indexLoadedModFiles(Set<String> indexedBinaryNames) {
        net.neoforged.fml.ModList modList;
        try {
            modList = net.neoforged.fml.ModList.get();
        } catch (Throwable ignored) {
            return;
        }
        if (modList == null) {
            return;
        }
        modList.forEachModFile(modFile -> {
            try {
                cpw.mods.jarhandling.SecureJar secureJar = modFile.getSecureJar();
                if (secureJar == null) {
                    return;
                }
                java.nio.file.Path root = secureJar.getRootPath();
                if (root == null || !java.nio.file.Files.exists(root)) {
                    return;
                }
                try (Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(root)) {
                    walk.filter(java.nio.file.Files::isRegularFile).forEach(p -> {
                        String fileName = p.getFileName().toString();
                        if (!fileName.endsWith(".class") || "module-info.class".equals(fileName)) {
                            return;
                        }
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        if (rel.startsWith("/")) {
                            rel = rel.substring(1);
                        }
                        String binaryName = rel.substring(0, rel.length() - 6).replace('/', '.');
                        if (indexedBinaryNames.add(binaryName)) {
                            int lastSlash = rel.lastIndexOf('/');
                            String pkg = lastSlash >= 0 ? rel.substring(0, lastSlash).replace('/', '.') : "";
                            ClassEntry ce = new ClassEntry(binaryName, rel, null, p);
                            CACHED_PACKAGE_INDEX
                                    .computeIfAbsent(pkg, k -> new ArrayList<>())
                                    .add(ce);
                            CACHED_CLASS_INDEX.putIfAbsent(binaryName, ce);
                        }
                    });
                }
            } catch (Throwable ignored) {
                // Skip unreadable mod archives.
            }
        });
    }

    @Override
    public Iterable<JavaFileObject> list(
            Location location,
            String packageName,
            Set<JavaFileObject.Kind> kinds,
            boolean recurse
    ) throws IOException {
        if (location != StandardLocation.CLASS_PATH || !kinds.contains(JavaFileObject.Kind.CLASS)) {
            return super.list(location, packageName, kinds, recurse);
        }

        List<JavaFileObject> merged = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();

        // Primary: NeoForge ModList / ModuleLayer deobfuscated classes MUST take priority over java.class.path
        // (production launchers keep Mojang's obfuscated minecraft-1.21.1-client.jar on classpath, which shadows
        // classes like net.minecraft.server.MinecraftServer).
        if (!recurse) {
            List<ClassEntry> entries = CACHED_PACKAGE_INDEX.get(packageName);
            if (entries != null) {
                for (ClassEntry entry : entries) {
                    if (seenNames.add(entry.binaryName())) {
                        merged.add(new LayerClassFileObject(entry, classLoader));
                    }
                }
            }
        } else {
            String prefix = packageName.isEmpty() ? "" : packageName + ".";
            for (Map.Entry<String, List<ClassEntry>> pkgEntry : CACHED_PACKAGE_INDEX.entrySet()) {
                String pkg = pkgEntry.getKey();
                if (pkg.equals(packageName) || pkg.startsWith(prefix)) {
                    for (ClassEntry entry : pkgEntry.getValue()) {
                        if (seenNames.add(entry.binaryName())) {
                            merged.add(new LayerClassFileObject(entry, classLoader));
                        }
                    }
                }
            }
        }

        boolean hasModIndex = !CACHED_CLASS_INDEX.isEmpty();
        Iterable<JavaFileObject> base = super.list(location, packageName, kinds, recurse);
        for (JavaFileObject fo : base) {
            String bin = super.inferBinaryName(location, fo);
            if (bin != null && hasModIndex && bin.startsWith("net.minecraft.") && isObfuscatedMojangJar(fo)) {
                continue;
            }
            if (bin == null || seenNames.add(bin)) {
                merged.add(fo);
            }
        }
        return merged;
    }

    @Override
    public JavaFileObject getJavaFileForInput(Location location, String className, JavaFileObject.Kind kind) throws IOException {
        if (location == StandardLocation.CLASS_PATH && kind == JavaFileObject.Kind.CLASS) {
            ClassEntry entry = CACHED_CLASS_INDEX.get(className);
            if (entry != null) {
                return new LayerClassFileObject(entry, classLoader);
            }
        }
        return super.getJavaFileForInput(location, className, kind);
    }

    private static boolean isObfuscatedMojangJar(JavaFileObject fo) {
        try {
            String uri = fo.toUri().toString().replace('\\', '/');
            return uri.contains("/com/mojang/minecraft/") && uri.contains("-client.jar");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public String inferBinaryName(Location location, JavaFileObject file) {
        if (file instanceof LayerClassFileObject lcfo) {
            return lcfo.entry.binaryName();
        }
        return super.inferBinaryName(location, file);
    }

    @Override
    public JavaFileObject getJavaFileForOutput(
            Location location,
            String className,
            JavaFileObject.Kind kind,
            FileObject sibling
    ) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compiledOutputs.put(className, out);
        URI uri = URI.create("mem:///" + className.replace('.', '/') + kind.extension);
        return new SimpleJavaFileObject(uri, kind) {
            @Override
            public OutputStream openOutputStream() {
                return out;
            }
        };
    }

    private record ClassEntry(String binaryName, String resourcePath, ModuleReference moduleRef, java.nio.file.Path filePath) {
    }

    private static final class LayerClassFileObject extends SimpleJavaFileObject {
        private final ClassEntry entry;
        private final ClassLoader classLoader;

        private LayerClassFileObject(ClassEntry entry, ClassLoader classLoader) {
            super(URI.create("mclayer:///" + entry.resourcePath()), Kind.CLASS);
            this.entry = entry;
            this.classLoader = classLoader;
        }

        @Override
        public InputStream openInputStream() throws IOException {
            // Prefer TransformingClassLoader so javac sees the exact transformed bytecode if available.
            InputStream fromLoader = classLoader.getResourceAsStream(entry.resourcePath());
            if (fromLoader != null) {
                return fromLoader;
            }
            if (entry.filePath() != null && java.nio.file.Files.isRegularFile(entry.filePath())) {
                return java.nio.file.Files.newInputStream(entry.filePath());
            }
            if (entry.moduleRef() != null) {
                try (ModuleReader reader = entry.moduleRef().open()) {
                    var opt = reader.open(entry.resourcePath());
                    if (opt.isPresent()) {
                        try (InputStream in = opt.get()) {
                            return new ByteArrayInputStream(in.readAllBytes());
                        }
                    }
                }
            }
            throw new IOException("Cannot read class bytecode for " + entry.binaryName());
        }
    }
}
