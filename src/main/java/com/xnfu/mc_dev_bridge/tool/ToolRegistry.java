package com.xnfu.mc_dev_bridge.tool;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry supporting dual lookup by canonical dot name and MCP underscore name.
 */
public final class ToolRegistry {
    private final Map<String, BridgeTool> byCanonical = new ConcurrentHashMap<>();
    private final Map<String, BridgeTool> byAlias = new ConcurrentHashMap<>();
    private final Map<String, BridgeTool> ordered = Collections.synchronizedMap(new LinkedHashMap<>());

    public void register(BridgeTool tool) {
        String canonical = tool.canonicalName();
        String mcp = tool.mcpName();
        byCanonical.put(canonical, tool);
        byAlias.put(canonical, tool);
        byAlias.put(mcp, tool);
        ordered.put(canonical, tool);
    }

    public Optional<BridgeTool> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        BridgeTool direct = byAlias.get(name);
        if (direct != null) {
            return Optional.of(direct);
        }
        return Optional.ofNullable(byCanonical.get(name.replace('_', '.')));
    }

    public Collection<BridgeTool> listAll() {
        synchronized (ordered) {
            return java.util.List.copyOf(ordered.values());
        }
    }

    public int size() {
        return byCanonical.size();
    }
}
