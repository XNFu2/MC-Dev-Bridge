package com.xnfu.mc_dev_bridge.datasync;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.*;
import net.minecraft.server.packs.repository.*;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.world.flag.FeatureFlagSet;
import net.neoforged.neoforge.event.AddPackFindersEvent;

/** In KubeJS installations the adapter publishes these resources in its 'last' layer instead. */
final class OverlayPack extends AbstractPackResources {
    static final String ID = "mc_dev_bridge_data:overrides";
    private final Map<ResourceLocation, byte[]> resources = new LinkedHashMap<>();
    private final Set<String> namespaces = new HashSet<>();

    private OverlayPack(PackLocationInfo info) {
        super(info);
        for (var e : RecipeBridge.resources.entrySet()) {
            ResourceLocation id = ResourceLocation.parse(e.getKey() + ".json");
            namespaces.add(id.getNamespace());
            resources.put(id, DataJson.bytes(e.getValue()));
        }
    }

    static void find(AddPackFindersEvent event) {
        if (event.getPackType() != PackType.SERVER_DATA || event.isTrusted() || RecipeBridge.kube()) return;
        Component name = Component.literal("MC Dev Bridge Data");
        event.addRepositorySource(output -> output.accept(new Pack(
                new PackLocationInfo(ID, name, PackSource.BUILT_IN, Optional.empty()),
                new Pack.ResourcesSupplier() {
                    public PackResources openPrimary(PackLocationInfo info) { return new OverlayPack(info); }
                    public PackResources openFull(PackLocationInfo info, Pack.Metadata metadata) { return new OverlayPack(info); }
                }, new Pack.Metadata(name, PackCompatibility.COMPATIBLE, FeatureFlagSet.of(), List.of(), false),
                new PackSelectionConfig(true, Pack.Position.TOP, true))));
    }

    @Override public IoSupplier<InputStream> getRootResource(String... path) { return null; }
    @Override public IoSupplier<InputStream> getResource(PackType type, ResourceLocation id) {
        byte[] bytes = resources.get(id);
        return type == PackType.SERVER_DATA && bytes != null ? () -> new ByteArrayInputStream(bytes) : null;
    }
    @Override public void listResources(PackType type, String ns, String prefix, ResourceOutput out) {
        if (type != PackType.SERVER_DATA) return;
        resources.forEach((id, bytes) -> {
            if (ns.equals(id.getNamespace()) && (prefix.isEmpty() || id.getPath().startsWith(prefix + "/"))) {
                out.accept(id, () -> new ByteArrayInputStream(bytes));
            }
        });
    }
    @Override public Set<String> getNamespaces(PackType type) {
        return type == PackType.SERVER_DATA ? Set.copyOf(namespaces) : Set.of();
    }
    @Override public void close() {}
}
