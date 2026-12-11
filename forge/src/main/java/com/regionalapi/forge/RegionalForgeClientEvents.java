package com.regionalapi.forge;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.network.ClientRegionSyncHandler;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only Forge event subscriber for cleaning up synchronized regional state on disconnect.
 */
@Mod.EventBusSubscriber(modid = RegionalModConstants.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class RegionalForgeClientEvents {

    private RegionalForgeClientEvents() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated.");
    }

    @SubscribeEvent
    public static void onClientLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        ClientRegionSyncHandler.onClientDisconnect();
    }
}
