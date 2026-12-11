package com.regionalapi.fabric;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.api.RegionalApi;
import com.regionalapi.command.LocateRegionCommand;
import com.regionalapi.core.config.RegionalApiConfig;
import com.regionalapi.network.ClientboundSyncPlayerRegionPacket;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import com.regionalapi.platform.CommonRegionalSyncManager;
import com.regionalapi.platform.IPlatformHelper;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.S2CPlayChannelEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

/**
 * Main Fabric entry point for **RegionalAPI** ({@code regionalapi}).
 * <p>
 * Executes on both Dedicated Servers and Clients. Strictly free of {@code net.minecraft.client.*}
 * imports; client receivers and disconnect listeners reside exclusively in {@link RegionalFabricClientMod}.
 */
public final class RegionalFabricMod implements ModInitializer {

    @Override
    public void onInitialize() {
        // Load or initialize regionalapi.json config
        RegionalApiConfig.loadOrCreate(IPlatformHelper.getInstance().getConfigDirectory());

        // 1. Two-Step Networking Step 1: Register all S2C payload types on common/server + client
        PayloadTypeRegistry.playS2C().register(
                ClientboundSyncRegionalLayoutPacket.TYPE,
                ClientboundSyncRegionalLayoutPacket.STREAM_CODEC
        );
        PayloadTypeRegistry.playS2C().register(
                ClientboundSyncRegionalSeedPacket.TYPE,
                ClientboundSyncRegionalSeedPacket.STREAM_CODEC
        );
        PayloadTypeRegistry.playS2C().register(
                ClientboundSyncPlayerRegionPacket.TYPE,
                ClientboundSyncPlayerRegionPacket.STREAM_CODEC
        );
        RegionalModConstants.LOGGER.info(
                "Registered Fabric S2C network payloads: {}, {}, {}",
                ClientboundSyncRegionalLayoutPacket.TYPE.id(),
                ClientboundSyncRegionalSeedPacket.TYPE.id(),
                ClientboundSyncPlayerRegionPacket.TYPE.id()
        );

        // 2. Command registration
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                LocateRegionCommand.register(dispatcher, registryAccess)
        );

        // 3. Two-phase server lifecycle listeners
        ServerLifecycleEvents.SERVER_STARTING.register(CommonRegionalSyncManager::onServerAboutToStart);
        ServerLifecycleEvents.SERVER_STARTED.register(CommonRegionalSyncManager::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CommonRegionalSyncManager.onServerStopped());

        // 4. Player connection, channel registration safety net, respawn, and dimension-change sync
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                CommonRegionalSyncManager.onPlayerJoin(handler.getPlayer())
        );
        S2CPlayChannelEvents.REGISTER.register((handler, sender, server, channels) ->
                CommonRegionalSyncManager.onPlayerChannelsRegistered(handler.getPlayer(), channels)
        );
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) ->
                CommonRegionalSyncManager.onPlayerRespawn(newPlayer)
        );
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) ->
                CommonRegionalSyncManager.onPlayerChangedDimension(player)
        );

        // 5. Chunk unload cache eviction
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) ->
                RegionalApi.getInstance().evictChunkFromServerCache(chunk.getPos().toLong())
        );

        RegionalModConstants.LOGGER.info("RegionalAPI Fabric initialized (2D Laguerre-Voronoi & 3D Biome Masking Engine).");
    }
}
