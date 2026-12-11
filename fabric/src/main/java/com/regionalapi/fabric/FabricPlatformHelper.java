package com.regionalapi.fabric;

import com.regionalapi.core.region.RegionDefinition;
import com.regionalapi.network.ClientboundSyncPlayerRegionPacket;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import com.regionalapi.platform.IPlatformHelper;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.level.ServerLevelAccessor;

import java.nio.file.Path;

/**
 * Fabric implementation of {@link IPlatformHelper}.
 */
public final class FabricPlatformHelper implements IPlatformHelper {

    @Override
    public Path getConfigDirectory() {
        return FabricLoader.getInstance().getConfigDir();
    }

    @Override
    public boolean isModLoaded(String modId) {
        return FabricLoader.getInstance().isModLoaded(modId);
    }

    @Override
    public boolean sendSyncLayoutPacket(ServerPlayer player, ClientboundSyncRegionalLayoutPacket packet) {
        if (player == null || player.connection == null) {
            return false;
        }
        if (!ServerPlayNetworking.canSend(player, ClientboundSyncRegionalLayoutPacket.TYPE)) {
            return false;
        }
        ServerPlayNetworking.send(player, packet);
        return true;
    }

    @Override
    public void sendSyncSeedPacket(ServerPlayer player, long saltedRegionalSeed) {
        if (player == null || player.connection == null) {
            return;
        }
        if (ServerPlayNetworking.canSend(player, ClientboundSyncRegionalSeedPacket.TYPE)) {
            ServerPlayNetworking.send(player, new ClientboundSyncRegionalSeedPacket(saltedRegionalSeed));
        }
    }

    @Override
    public void sendSyncPlayerRegionPacket(ServerPlayer player, ResourceLocation regionId) {
        if (player == null || player.connection == null || regionId == null) {
            return;
        }
        if (ServerPlayNetworking.canSend(player, ClientboundSyncPlayerRegionPacket.TYPE)) {
            ServerPlayNetworking.send(player, new ClientboundSyncPlayerRegionPacket(regionId));
        }
    }

    @Override
    public void postPlayerRegionEnter(
            ServerPlayer player,
            short previousRegionRawId,
            RegionDefinition previousRegionDefinition,
            short newRegionRawId,
            RegionDefinition newRegionDefinition
    ) {
        FabricRegionalEvents.PLAYER_ENTER_REGION.invoker().onRegionEnter(
                player,
                previousRegionRawId,
                previousRegionDefinition,
                newRegionRawId,
                newRegionDefinition
        );
    }

    @Override
    public boolean postEntitySpawnInRegion(
            Mob mob,
            ServerLevelAccessor levelAccessor,
            int blockX,
            int blockY,
            int blockZ,
            MobSpawnType spawnType,
            short regionRawId,
            RegionDefinition definition
    ) {
        return FabricRegionalEvents.ENTITY_SPAWN_IN_REGION.invoker().shouldSpawn(
                mob,
                levelAccessor,
                blockX,
                blockY,
                blockZ,
                spawnType,
                regionRawId,
                definition
        );
    }
}
