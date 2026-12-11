package com.regionalapi.neoforge;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.network.ClientRegionSyncHandler;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * Client-only NeoForge entry point for cleaning up synchronized regional state on disconnect.
 */
@Mod(value = RegionalModConstants.MOD_ID, dist = Dist.CLIENT)
public final class RegionalNeoForgeClientMod {

    public RegionalNeoForgeClientMod() {
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onClientLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        ClientRegionSyncHandler.onClientDisconnect();
    }
}
