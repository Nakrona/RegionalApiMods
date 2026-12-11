package com.regionalapi.platform;

import com.regionalapi.core.region.RegionDefinition;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.level.ServerLevelAccessor;

import java.nio.file.Path;
import java.util.ServiceLoader;

/**
 * Multi-loader service provider interface (SPI) for loader-dependent operations.
 */
public interface IPlatformHelper {

    static IPlatformHelper getInstance() {
        return PlatformHelperHolder.INSTANCE;
    }

    /**
     * Resolves the filesystem path to the platform's configuration directory.
     *
     * @return Path pointing to the game's config directory.
     */
    Path getConfigDirectory();

    /**
     * Checks if a mod is loaded on the current platform.
     *
     * @param modId The mod identifier.
     * @return {@code true} if present.
     */
    boolean isModLoaded(String modId);

    /**
     * Transmits the complete authoritative regional layout synchronization packet to the connecting player.
     *
     * @param player The recipient player.
     * @param packet The authoritative layout sync payload.
     * @return {@code true} if the client advertised support for the channel and the packet was sent,
     *         {@code false} if deferred or unsupported.
     */
    boolean sendSyncLayoutPacket(ServerPlayer player, ClientboundSyncRegionalLayoutPacket packet);

    /**
     * Transmits the salted regional seed packet to the connecting player.
     *
     * @param player             The recipient player.
     * @param saltedRegionalSeed The salted regional world seed.
     */
    void sendSyncSeedPacket(ServerPlayer player, long saltedRegionalSeed);

    /**
     * Transmits the player's current authoritative region identifier to the client.
     *
     * @param player   The recipient player.
     * @param regionId The current {@link net.minecraft.resources.ResourceLocation} region identifier.
     */
    void sendSyncPlayerRegionPacket(ServerPlayer player, net.minecraft.resources.ResourceLocation regionId);

    /**
     * Dispatches the player region transition event to the platform's native event bus or callbacks.
     */
    void postPlayerRegionEnter(
            ServerPlayer player,
            short previousRegionRawId,
            RegionDefinition previousRegionDefinition,
            short newRegionRawId,
            RegionDefinition newRegionDefinition
    );

    /**
     * Dispatches the entity spawn event to the platform's native event bus or callbacks.
     *
     * @return {@code true} if spawn is allowed, {@code false} if cancelled.
     */
    boolean postEntitySpawnInRegion(
            Mob mob,
            ServerLevelAccessor levelAccessor,
            int blockX,
            int blockY,
            int blockZ,
            MobSpawnType spawnType,
            short regionRawId,
            RegionDefinition definition
    );

    final class PlatformHelperHolder {
        private static final IPlatformHelper INSTANCE = ServiceLoader.load(
                        IPlatformHelper.class,
                        IPlatformHelper.class.getClassLoader()
                )
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Failed to load IPlatformHelper service implementation!"));
    }
}
