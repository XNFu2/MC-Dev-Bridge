package com.xnfu.mc_dev_bridge.tool.l3;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import net.neoforged.fml.ModList;

/** Bounded searches scoped to a tool's class loader. Never retains an open stream or a Class object. */
final class ClassNameSearch {
    private static final int MAX_QUERIES = 64;
    private final ClassLoader loader;
    private volatile Map<Query, Page> cache = newCache();

    ClassNameSearch(ClassLoader loader) {
        this.loader = loader;
    }

    private static Map<Query, Page> newCache() {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Query, Page> eldest) {
                return size() > MAX_QUERIES;
            }
        });
    }

    void clear() {
        // A scan racing a refresh can publish only to its original generation.
        cache = newCache();
    }

    JsonObject search(String search, String prefix, boolean includeInner, int limit, boolean refresh, Runnable checkActive) {
        checkActive.run();
        String needle = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        Query query = new Query(needle, packagePath(prefix), includeInner, limit);
        if (refresh) clear();
        Map<Query, Page> generation = cache;
        Page cached = generation.get(query);
        if (cached != null) return cached.toJson(limit, true);

        Scan scan = new Scan(query, checkActive);
        scan.mods();
        if (!scan.full()) scan.modules();
        if (!scan.full() && !query.path.isEmpty() && loader != null) scan.classPath(loader);
        checkActive.run();
        Page page = new Page(scan.names.stream().limit(limit).sorted().toList(), scan.full());
        if (needle.length() + query.path.length() <= 1024) generation.put(query, page);
        return page.toJson(limit, false);
    }

    private static String packagePath(String prefix) {
        if (prefix == null || prefix.isBlank()) return "";
        String path = prefix.trim().replace('.', '/');
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.contains("//")
                || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0 || path.indexOf('\0') >= 0) {
            throw BridgeException.invalidArgument("packagePrefix must be a package name such as net.minecraft.server.");
        }
        return path;
    }

    private record Query(String needle, String path, boolean includeInner, int limit) {}

    private record Page(List<String> classes, boolean truncated) {
        JsonObject toJson(int limit, boolean hit) {
            JsonArray array = new JsonArray(classes.size());
            classes.forEach(array::add);
            JsonObject result = new JsonObject();
            result.addProperty("count", classes.size());
            result.addProperty("limit", limit);
            result.addProperty("cacheHit", hit);
            result.addProperty("truncated", truncated);
            result.add("classes", array);
            return result;
        }
    }

    private static final class Scan {
        private final Query query;
        private final String resourcePrefix;
        private final Runnable checkActive;
        private final Set<String> names = new LinkedHashSet<>();
        private int visited;

        Scan(Query query, Runnable checkActive) {
            this.query = query;
            this.resourcePrefix = query.path.isEmpty() ? "" : query.path + "/";
            this.checkActive = checkActive;
        }

        // Deduplicate before counting, and look one distinct name ahead to detect truncation.
        boolean full() {
            return names.size() > query.limit;
        }

        private void checkpoint() {
            if ((visited++ & 127) == 0) checkActive.run();
        }

        private void accept(String resource) {
            if (resource == null || !resource.startsWith(resourcePrefix) || !resource.endsWith(".class")
                    || resource.endsWith("module-info.class") || !query.includeInner && resource.indexOf('$') >= 0) return;
            String name = resource.substring(0, resource.length() - 6).replace('/', '.');
            if (query.needle.isEmpty() || name.toLowerCase(Locale.ROOT).contains(query.needle)) names.add(name);
        }

        /** Both the mod and development paths start at the selected package directory. */
        private void directory(Path start) throws IOException {
            try (Stream<Path> files = Files.find(start, Integer.MAX_VALUE, (path, attrs) -> {
                checkpoint();
                return attrs.isRegularFile() && path.getFileName().toString().endsWith(".class");
            })) {
                Iterator<Path> it = files.iterator();
                while (!full() && it.hasNext()) {
                    String relative = start.relativize(it.next()).toString().replace('\\', '/');
                    accept(resourcePrefix + (relative.startsWith("/") ? relative.substring(1) : relative));
                }
            }
        }

        void mods() {
            ModList mods;
            try {
                mods = ModList.get();
            } catch (LinkageError | IllegalStateException unavailable) {
                return;
            }
            if (mods == null) return;
            mods.forEachModFile(file -> {
                if (full()) return;
                checkActive.run();
                try {
                    var jar = file.getSecureJar();
                    if (jar == null) return;
                    Path root = jar.getRootPath();
                    if (root == null) return;
                    Path start = query.path.isEmpty() ? root : root.resolve(query.path);
                    if (Files.isDirectory(start)) directory(start);
                } catch (IOException | UncheckedIOException | UnsupportedOperationException | IllegalStateException ignored) {
                    // A loader can expose a non-walkable union filesystem. Try its module reader next.
                }
            });
        }

        void modules() {
            Set<String> seen = new HashSet<>();
            Set<ModuleLayer> layers = new HashSet<>();
            ArrayDeque<ModuleLayer> queue = new ArrayDeque<>();
            ModuleLayer start = ClassNameSearch.class.getModule().getLayer();
            if (start != null) queue.add(start);
            queue.add(ModuleLayer.boot());
            String pkg = query.path.replace('/', '.');
            String subPackage = pkg + ".";
            while (!queue.isEmpty() && !full()) {
                ModuleLayer layer = queue.remove();
                if (!layers.add(layer)) continue;
                for (ResolvedModule module : layer.configuration().modules()) {
                    if (full()) return;
                    if (!seen.add(module.name())) continue;
                    checkActive.run();
                    ModuleReference ref = module.reference();
                    Set<String> packages = ref.descriptor().packages();
                    if (!pkg.isEmpty() && !packages.isEmpty() && !packages.contains(pkg)
                            && packages.stream().noneMatch(p -> p.startsWith(subPackage))) continue;
                    try (ModuleReader reader = ref.open(); Stream<String> resources = reader.list()) {
                        // Some ModLauncher module readers return null instead of a stream.
                        if (resources != null) consume(resources);
                    } catch (IOException | UncheckedIOException | UnsupportedOperationException | IllegalStateException ignored) {
                        // Keep other modules searchable when one provider cannot enumerate its contents.
                    }
                }
                queue.addAll(layer.parents());
            }
        }

        private void consume(Stream<String> resources) {
            Iterator<String> it = resources.iterator();
            while (!full() && it.hasNext()) {
                checkpoint();
                accept(it.next());
            }
        }

        void classPath(ClassLoader loader) {
            Enumeration<URL> urls;
            try {
                urls = loader.getResources(query.path);
            } catch (IOException unavailable) {
                return;
            }
            while (!full() && urls.hasMoreElements()) {
                checkActive.run();
                URL url = urls.nextElement();
                try {
                    if ("file".equals(url.getProtocol())) {
                        Path start = Path.of(url.toURI());
                        if (Files.isDirectory(start)) directory(start);
                    } else if ("jar".equals(url.getProtocol()) && url.openConnection() instanceof JarURLConnection conn) {
                        conn.setUseCaches(false);
                        try (JarFile jar = conn.getJarFile(); Stream<JarEntry> entries = jar.stream()) {
                            consume(entries.map(JarEntry::getName));
                        }
                    }
                } catch (IOException | URISyntaxException | UncheckedIOException | UnsupportedOperationException | IllegalStateException ignored) {
                    // This fallback is for package directories outside the named modules.
                }
            }
        }
    }
}
