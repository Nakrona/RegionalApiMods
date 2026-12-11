package com.regionalapi.fabric;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.network.ClientRegionSyncHandler;
import com.regionalapi.network.ClientboundSyncPlayerRegionPacket;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

/**
 * Client-side Fabric entry point for receiving authoritative regional layout, salted seed,
 * and active player region updates, as well as cleaning up state upon disconnecting from servers.
 */
public final class RegionalFabricClientMod implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        // Two-Step Networking Step 2: Register client S2C receivers explicitly on the client thread
        ClientPlayNetworking.registerGlobalReceiver(
                ClientboundSyncRegionalLayoutPacket.TYPE,
                (payload, context) -> context.client().execute(() -> ClientRegionSyncHandler.handleSyncLayout(payload))
        );
        ClientPlayNetworking.registerGlobalReceiver(
                ClientboundSyncRegionalSeedPacket.TYPE,
                (payload, context) -> context.client().execute(() -> ClientRegionSyncHandler.handleSyncSeed(payload))
        );
        ClientPlayNetworking.registerGlobalReceiver(
                ClientboundSyncPlayerRegionPacket.TYPE,
                (payload, context) -> context.client().execute(() -> ClientRegionSyncHandler.handleSyncPlayerRegion(payload))
        );

        // Reset remote client sync state when disconnecting from a server or exiting a world
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                client.execute(ClientRegionSyncHandler::onClientDisconnect)
        );

        RegionalModConstants.LOGGER.info(
                "Registered Fabric client S2C receivers: {}, {}, {}",
                ClientboundSyncRegionalLayoutPacket.TYPE.id(),
                ClientboundSyncRegionalSeedPacket.TYPE.id(),
                ClientboundSyncPlayerRegionPacket.TYPE.id()
        );
    }
}
