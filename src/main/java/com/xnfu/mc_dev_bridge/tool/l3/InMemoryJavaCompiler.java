package com.xnfu.mc_dev_bridge.tool.l3;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Pure JDK in-memory Java compiler and ephemeral classloader runner compatible with Java 21 / Java 25 + ZGC.
 */
public final class InMemoryJavaCompiler {
    private static final List<String> DEFAULT_IMPORTS = List.of(
            "java.util.*",
            "java.util.stream.*",
            "java.util.concurrent.*",
            "com.google.gson.*",
            "net.minecraft.core.*",
            "net.minecraft.resources.*",
            "net.minecraft.server.*",
            "net.minecraft.server.level.*",
            "net.minecraft.world.level.*",
            "net.minecraft.world.level.block.*",
            "net.minecraft.world.level.block.state.*",
            "net.minecraft.world.item.*",
            "com.xnfu.mc_dev_bridge.tool.l3.EvalContext"
    );

    private InMemoryJavaCompiler() {
    }

    public static boolean isAvailable() {
        return ToolProvider.getSystemJavaCompiler() != null;
    }

    public static CompiledEval compileSnippet(
            String snippetCode,
            List<String> extraImports,
            ClassLoader parentLoader
    ) {
        String simpleName = "EvalSnippet_" + UUID.randomUUID().toString().replace("-", "");
        String fullClassName = "com.xnfu.mc_dev_bridge.eval." + simpleName;

        String trimmed = snippetCode.trim();
        String methodBody;
        boolean looksSingleExpr = !trimmed.contains(";") && !trimmed.contains("\n")
                && !trimmed.startsWith("return ") && !trimmed.endsWith("}");
        if (looksSingleExpr) {
            methodBody = "        return (" + trimmed + ");";
        } else {
            methodBody = snippetCode;
        }

        StringBuilder src = new StringBuilder();
        src.append("package com.xnfu.mc_dev_bridge.eval;\n");
        for (String imp : DEFAULT_IMPORTS) {
            if (isImportResolvable(imp, parentLoader)) {
                src.append("import ").append(imp).append(";\n");
            }
        }
        if (extraImports != null) {
            for (String imp : extraImports) {
                if (imp != null && !imp.isBlank()) {
                    String clean = imp.trim();
                    if (clean.startsWith("import ")) {
                        clean = clean.substring(7).trim();
                    }
                    if (clean.endsWith(";")) {
                        clean = clean.substring(0, clean.length() - 1).trim();
                    }
                    src.append("import ").append(clean).append(";\n");
                }
            }
        }
        src.append("\npublic final class ").append(simpleName).append(" {\n");
        src.append("    public static Object eval(EvalContext ctx) throws Throwable {\n");
        src.append(methodBody).append("\n");
        if (!looksSingleExpr && !trimmed.contains("return")) {
            src.append("        return null;\n");
        }
        src.append("    }\n}\n");

        return compileClass(fullClassName, src.toString(), parentLoader);
    }

    public static CompiledEval compileClass(
            String fullClassName,
            String source,
            ClassLoader parentLoader
    ) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new BridgeException(
                    "COMPILER_UNAVAILABLE",
                    409,
                    "No system JavaCompiler available (run on a JDK instead of a stripped JRE to use eval.java)."
            );
        }

        long startNanos = System.nanoTime();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager stdManager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);

        try (ModuleAwareFileManager fileManager = new ModuleAwareFileManager(stdManager, parentLoader)) {
            URI srcUri = URI.create("string:///" + fullClassName.replace('.', '/') + ".java");
            JavaFileObject srcFile = new SimpleJavaFileObject(srcUri, JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source;
                }
            };

            List<String> options = List.of("-encoding", "UTF-8", "-proc:none");
            JavaCompiler.CompilationTask task = compiler.getTask(
                    null, fileManager, diagnostics, options, null, List.of(srcFile)
            );
            boolean ok = Boolean.TRUE.equals(task.call());
            long compileMs = (System.nanoTime() - startNanos) / 1_000_000L;

            if (!ok) {
                throw new CompileFailedException(diagnostics, source, compileMs);
            }

            Map<String, byte[]> bytes = fileManager.getCompiledBytes();
            if (!bytes.containsKey(fullClassName)) {
                throw BridgeException.internalError("Compilation succeeded but class bytecode missing: " + fullClassName, null);
            }
            return new CompiledEval(fullClassName, bytes, compileMs, parentLoader);
        } catch (IOException ex) {
            throw BridgeException.internalError("In-memory compiler I/O error: " + ex.getMessage(), ex);
        }
    }

    private static boolean isImportResolvable(String imp, ClassLoader loader) {
        // Keep wildcard imports valid even in pure unit-test environments without MC classes.
        if (imp.startsWith("java.") || imp.startsWith("com.google.gson.") || imp.startsWith("com.xnfu.mc_dev_bridge.")) {
            return true;
        }
        if (imp.equals("net.minecraft.core.*")) {
            return resourceExists("net/minecraft/core/BlockPos.class", loader);
        }
        if (imp.equals("net.minecraft.resources.*")) {
            return resourceExists("net/minecraft/resources/ResourceLocation.class", loader);
        }
        if (imp.equals("net.minecraft.server.*")) {
            return resourceExists("net/minecraft/server/MinecraftServer.class", loader);
        }
        if (imp.equals("net.minecraft.server.level.*")) {
            return resourceExists("net/minecraft/server/level/ServerLevel.class", loader);
        }
        if (imp.equals("net.minecraft.world.level.*")) {
            return resourceExists("net/minecraft/world/level/Level.class", loader);
        }
        if (imp.equals("net.minecraft.world.level.block.*")) {
            return resourceExists("net/minecraft/world/level/block/Blocks.class", loader);
        }
        if (imp.equals("net.minecraft.world.level.block.state.*")) {
            return resourceExists("net/minecraft/world/level/block/state/BlockState.class", loader);
        }
        if (imp.equals("net.minecraft.world.item.*")) {
            return resourceExists("net/minecraft/world/item/ItemStack.class", loader);
        }
        return true;
    }

    private static boolean resourceExists(String path, ClassLoader loader) {
        return loader != null && loader.getResource(path) != null;
    }

    public static final class CompiledEval {
        private final String mainClassName;
        private final Map<String, byte[]> bytecode;
        private final long compileMs;
        private final ClassLoader parentLoader;

        private CompiledEval(String mainClassName, Map<String, byte[]> bytecode, long compileMs, ClassLoader parentLoader) {
            this.mainClassName = mainClassName;
            this.bytecode = bytecode;
            this.compileMs = compileMs;
            this.parentLoader = parentLoader;
        }

        public long compileMs() {
            return compileMs;
        }

        long bytecodeBytes() {
            long total = 0;
            for (byte[] bytes : bytecode.values()) {
                total += bytes.length;
            }
            return total;
        }

        /**
         * Loads into a short-lived ephemeral ClassLoader (ZGC concurrent unloading friendly) and invokes {@code eval(EvalContext)}.
         */
        public Object invoke(EvalContext ctx) throws Throwable {
            EphemeralByteClassLoader loader = new EphemeralByteClassLoader(bytecode, parentLoader);
            Class<?> clazz = loader.loadClass(mainClassName);
            Method evalMethod = clazz.getMethod("eval", EvalContext.class);
            try {
                return evalMethod.invoke(null, ctx);
            } catch (java.lang.reflect.InvocationTargetException ite) {
                throw ite.getCause() != null ? ite.getCause() : ite;
            }
        }
    }

    private static final class EphemeralByteClassLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        private EphemeralByteClassLoader(Map<String, byte[]> classes, ClassLoader parent) {
            super(parent);
            this.classes = classes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] data = classes.get(name);
            if (data != null) {
                return defineClass(name, data, 0, data.length);
            }
            return super.findClass(name);
        }
    }

    public static final class CompileFailedException extends RuntimeException {
        private final JsonObject diagnosticsJson;

        private CompileFailedException(DiagnosticCollector<JavaFileObject> collector, String source, long compileMs) {
            super(buildSummary(collector));
            JsonObject root = new JsonObject();
            root.addProperty("compileMs", compileMs);
            JsonArray arr = new JsonArray();
            for (Diagnostic<? extends JavaFileObject> d : collector.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    JsonObject item = new JsonObject();
                    item.addProperty("line", d.getLineNumber());
                    item.addProperty("column", d.getColumnNumber());
                    item.addProperty("kind", d.getKind().name());
                    item.addProperty("message", d.getMessage(Locale.ROOT));
                    arr.add(item);
                }
            }
            root.add("errors", arr);
            root.addProperty("numberedSource", numberLines(source));
            this.diagnosticsJson = root;
        }

        public JsonObject getDiagnosticsJson() {
            return diagnosticsJson;
        }

        private static String buildSummary(DiagnosticCollector<JavaFileObject> collector) {
            for (Diagnostic<? extends JavaFileObject> d : collector.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    return "Compile error at line " + d.getLineNumber() + ":" + d.getColumnNumber()
                            + ": " + d.getMessage(Locale.ROOT);
                }
            }
            return "Compilation failed.";
        }

        private static String numberLines(String source) {
            String[] lines = source.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                sb.append(String.format(Locale.ROOT, "%3d | %s%n", i + 1, lines[i]));
            }
            return sb.toString();
        }
    }
}
