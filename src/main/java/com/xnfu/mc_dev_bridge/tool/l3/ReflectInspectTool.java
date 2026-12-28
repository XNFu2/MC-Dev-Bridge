package com.xnfu.mc_dev_bridge.tool.l3;

import static com.xnfu.mc_dev_bridge.tool.ToolSchemas.prop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xnfu.mc_dev_bridge.tool.BridgeException;
import com.xnfu.mc_dev_bridge.tool.BridgeTool;
import com.xnfu.mc_dev_bridge.tool.ToolAccessLevel;
import com.xnfu.mc_dev_bridge.tool.ToolContext;
import com.xnfu.mc_dev_bridge.tool.support.WorldSerializeSupport;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * L3 reflection inspection tool operating on NeoForge's TransformingClassLoader and JPMS ModuleLayer.
 * Class lookup uses {@code initialize=false}. Explicit static value reads can initialize the class.
 */
public final class ReflectInspectTool implements BridgeTool {
    private final ClassLoader classLoader;
    private final ClassNameSearch classNames;

    public ReflectInspectTool() {
        this(ReflectInspectTool.class.getClassLoader());
    }

    public ReflectInspectTool(ClassLoader classLoader) {
        this.classLoader = classLoader;
        this.classNames = new ClassNameSearch(classLoader);
    }

    public void clearCache() {
        classNames.clear();
    }

    @Override
    public String canonicalName() {
        return "reflect.inspect";
    }

    @Override
    public String description() {
        return "Inspect class fields/methods/signatures via TransformingClassLoader (initialize=false), or search classes in ModuleLayer.";
    }

    @Override
    public ToolAccessLevel accessLevel() {
        return ToolAccessLevel.READ;
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("className", prop("string", "Fully qualified class name to inspect (initialize=false)."));
        props.add("includeInherited", prop("boolean", "Include inherited superclass fields/methods (default false)."));
        props.add("includePrivate", prop("boolean", "Include non-public declared members (default true)."));
        props.add("includeStaticValues", prop("boolean", "Read public static final primitive/String values. Requires enableStaticFieldReads and may initialize the class."));
        props.add("memberFilter", prop("string", "Case-insensitive substring filter for field/method names."));
        props.add("search", prop("string", "Search classes across ModuleLayer by class name substring."));
        props.add("packagePrefix", prop("string", "Restrict search to this package and subpackages (dot or slash separated)."));
        props.add("refresh", prop("boolean", "Clear cached class searches before scanning, e.g. after adding development classes."));
        props.add("includeInner", prop("boolean", "Include '$' inner classes during search (default false)."));
        props.add("limit", prop("integer", "Maximum search results (default 100, max 500)."));
        schema.add("properties", props);
        return schema;
    }

    @Override
    public CompletableFuture<JsonElement> execute(JsonObject args, ToolContext ctx) {
        String className = WorldSerializeSupport.getStringOrNull(args, "className");
        String search = WorldSerializeSupport.getStringOrNull(args, "search");
        String packagePrefix = WorldSerializeSupport.getStringOrNull(args, "packagePrefix");

        if (className != null && !className.isBlank()) {
            boolean includeInherited = WorldSerializeSupport.getBoolean(args, "includeInherited", false);
            boolean includePrivate = WorldSerializeSupport.getBoolean(args, "includePrivate", true);
            boolean includeStaticValues = WorldSerializeSupport.getBoolean(args, "includeStaticValues", false);
            if (includeStaticValues && !ctx.currentSettings().security().enableStaticFieldReads()) {
                throw BridgeException.toolDisabled("Static values require security.enableStaticFieldReads=true.");
            }
            String memberFilter = WorldSerializeSupport.getStringOrNull(args, "memberFilter");
            return CompletableFuture.completedFuture(inspectClass(
                    className.trim(), includeInherited, includePrivate, includeStaticValues, memberFilter
            ));
        }

        if ((search != null && !search.isBlank()) || (packagePrefix != null && !packagePrefix.isBlank())) {
            boolean includeInner = WorldSerializeSupport.getBoolean(args, "includeInner", false);
            int limit = Math.max(1, Math.min(WorldSerializeSupport.getInt(args, "limit", 100), 500));
            boolean refresh = WorldSerializeSupport.getBoolean(args, "refresh", false);
            return CompletableFuture.completedFuture(classNames.search(
                    search, packagePrefix, includeInner, limit, refresh, ctx::checkActive));
        }

        return CompletableFuture.failedFuture(
                BridgeException.invalidArgument("Provide 'className' to inspect a class, or 'search'/'packagePrefix' to search classes.")
        );
    }

    public JsonObject inspectClass(
            String className,
            boolean includeInherited,
            boolean includePrivate,
            boolean includeStaticValues,
            String memberFilter
    ) {
        Class<?> clazz;
        try {
            clazz = Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException ex) {
            throw BridgeException.notFound("Class not found: " + className);
        } catch (Throwable ex) {
            throw BridgeException.internalError("Failed to load class metadata for " + className + ": " + ex.getMessage(), ex);
        }

        String lowerFilter = (memberFilter == null || memberFilter.isBlank())
                ? null
                : memberFilter.trim().toLowerCase(Locale.ROOT);

        JsonObject out = new JsonObject();
        out.addProperty("className", clazz.getName());
        out.addProperty("simpleName", clazz.getSimpleName());
        out.addProperty("kind", resolveKind(clazz));
        out.addProperty("modifiers", Modifier.toString(clazz.getModifiers()));
        Module mod = clazz.getModule();
        out.addProperty("module", mod != null && mod.getName() != null ? mod.getName() : "unnamed");
        if (clazz.getSuperclass() != null) {
            out.addProperty("superclass", clazz.getSuperclass().getName());
        }

        JsonArray ifaces = new JsonArray();
        for (Class<?> iface : clazz.getInterfaces()) {
            ifaces.add(iface.getName());
        }
        out.add("interfaces", ifaces);

        JsonArray annotations = new JsonArray();
        for (Annotation a : clazz.getDeclaredAnnotations()) {
            annotations.add(a.annotationType().getName());
        }
        out.add("annotations", annotations);

        // Constructors
        JsonArray ctors = new JsonArray();
        Constructor<?>[] ctorArray = includePrivate ? clazz.getDeclaredConstructors() : clazz.getConstructors();
        for (Constructor<?> ctor : ctorArray) {
            JsonObject c = new JsonObject();
            c.addProperty("modifiers", Modifier.toString(ctor.getModifiers()));
            c.add("parameterTypes", typeArray(ctor.getParameterTypes()));
            c.add("exceptionTypes", typeArray(ctor.getExceptionTypes()));
            ctors.add(c);
        }
        out.add("constructors", ctors);

        // Fields
        JsonArray fieldsArr = new JsonArray();
        Set<String> seenFields = new LinkedHashSet<>();
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            Field[] fields = includePrivate ? curr.getDeclaredFields() : curr.getFields();
            for (Field f : fields) {
                String name = f.getName();
                if (lowerFilter != null && !name.toLowerCase(Locale.ROOT).contains(lowerFilter)) {
                    continue;
                }
                String key = curr.getName() + "#" + name;
                if (!seenFields.add(key)) {
                    continue;
                }
                JsonObject fo = new JsonObject();
                fo.addProperty("name", name);
                fo.addProperty("type", f.getType().getTypeName());
                fo.addProperty("modifiers", Modifier.toString(f.getModifiers()));
                fo.addProperty("declaringClass", curr.getName());
                if (includeStaticValues
                        && Modifier.isPublic(f.getModifiers())
                        && Modifier.isStatic(f.getModifiers())
                        && Modifier.isFinal(f.getModifiers())
                        && (f.getType().isPrimitive() || f.getType() == String.class)) {
                    try {
                        Object val = f.get(null);
                        if (val != null) {
                            fo.addProperty("value", String.valueOf(val));
                        }
                    } catch (Throwable ignored) {
                        // Never force setAccessible.
                    }
                }
                fieldsArr.add(fo);
            }
            if (!includeInherited) {
                break;
            }
            curr = curr.getSuperclass();
        }
        out.add("fields", fieldsArr);

        // Methods
        JsonArray methodsArr = new JsonArray();
        Set<String> seenMethods = new LinkedHashSet<>();
        curr = clazz;
        while (curr != null) {
            Method[] methods = includePrivate ? curr.getDeclaredMethods() : curr.getMethods();
            for (Method m : methods) {
                String name = m.getName();
                if (lowerFilter != null && !name.toLowerCase(Locale.ROOT).contains(lowerFilter)) {
                    continue;
                }
                String sigKey = curr.getName() + "#" + name + "(" + paramKey(m.getParameterTypes()) + ")";
                if (!seenMethods.add(sigKey)) {
                    continue;
                }
                JsonObject mo = new JsonObject();
                mo.addProperty("name", name);
                mo.addProperty("returnType", m.getReturnType().getTypeName());
                mo.add("parameterTypes", typeArray(m.getParameterTypes()));
                mo.add("exceptionTypes", typeArray(m.getExceptionTypes()));
                mo.addProperty("modifiers", Modifier.toString(m.getModifiers()));
                mo.addProperty("declaringClass", curr.getName());
                methodsArr.add(mo);
            }
            if (!includeInherited || curr == Object.class) {
                break;
            }
            curr = curr.getSuperclass();
        }
        out.add("methods", methodsArr);
        out.addProperty("fieldCount", fieldsArr.size());
        out.addProperty("methodCount", methodsArr.size());
        return out;
    }

    private static String resolveKind(Class<?> c) {
        if (c.isAnnotation()) return "annotation";
        if (c.isInterface()) return "interface";
        if (c.isEnum()) return "enum";
        if (c.isRecord()) return "record";
        return "class";
    }

    private static JsonArray typeArray(Class<?>[] types) {
        JsonArray arr = new JsonArray();
        for (Class<?> t : types) {
            arr.add(t.getTypeName());
        }
        return arr;
    }

    private static String paramKey(Class<?>[] types) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(types[i].getName());
        }
        return sb.toString();
    }

}
