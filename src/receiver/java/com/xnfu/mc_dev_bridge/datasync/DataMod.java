package com.xnfu.mc_dev_bridge.datasync;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

@Mod(value = "mc_dev_bridge_data", dist = Dist.DEDICATED_SERVER)
public final class DataMod {
    public DataMod(IEventBus bus) {
        new DataReceiver(bus);
    }
}
