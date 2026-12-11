package com.regionalapi.platform;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.api.RegionalApi;
import com.regionalapi.core.cache.IPlayerRegionTracker;
import com.regionalapi.core.cache.ThreadLocalRegionCache;
import com.regionalapi.core.region.RegionRegistry;
import com.regionalapi.network.ClientboundSyncPlayerRegionPacket;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collection;

/**
 * Centralized server lifecycle and player-synchronization coordinator shared across
 * Fabric, NeoForge, and Forge.
 * <p>
 * Eliminates loader-specific duplication and guarantees identical two-phase startup,
 * shutdown cleanup, login layout synchronization, channel-registration fallback,
 * respawn sync, and dimension-change sync across every mod loader.
 */
public final class CommonRegionalSyncManager {

    private static volatile long activeSaltedRegionalSeed = 0L;

    private CommonRegionalSyncManager() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated.");
    }

    /**
     * Returns the current server's active salted regional seed, or {@code 0L} when no server is running.
     */
    public static long getActiveSaltedRegionalSeed() {
        return activeSaltedRegionalSeed;
    }

    /**
     * Phase 1 server startup hook ({@code SERVER_STARTING} on Fabric, {@code ServerAboutToStartEvent} on NeoForge/Forge).
     * Locks the authoritative salted regional seed and freezes {@link RegionRegistry} BEFORE
     * {@code loadLevel()} and {@code prepareLevels()} load or generate spawn chunks.
     */
    public static void onServerAboutToStart(MinecraftServer server) {
        if (server == null) {
            return;
        }

        long rawWorldSeed = server.getWorldData().worldGenOptions().seed();
        activeSaltedRegionalSeed = ClientboundSyncRegionalSeedPacket.computeSaltedRegionalSeed(rawWorldSeed);

        ThreadLocalRegionCache.setAuthoritativeRegionalSeed(activeSaltedRegionalSeed);
        RegionalApi.getInstance().clearServerCache();
        RegionRegistry.getInstance().freezeAndIndex(server);
    }

    /**
     * Phase 2 server startup hook ({@code SERVER_STARTED} on Fabric, {@code ServerStartingEvent} on NeoForge/Forge).
     * Persists and reconciles {@code isUnique == true} anchor coordinates once Overworld
     * {@code DimensionDataStorage} is available.
     */
    public static void onServerStarted(MinecraftServer server) {
        if (server == null) {
            return;
        }
        RegionRegistry.getInstance().syncUniqueRegionsWithOverworld(server);
    }

    /**
     * Server shutdown hook ({@code SERVER_STOPPED} on Fabric, {@code ServerStoppedEvent} on NeoForge/Forge).
     * Clears all server caches and resets authoritative state so subsequent worlds or server connections start clean.
     */
    public static void onServerStopped() {
        activeSaltedRegionalSeed = 0L;
        RegionalApi.getInstance().clearServerCache();
        RegionRegistry.getInstance().onServerStopped();
        ThreadLocalRegionCache.resetSeed();
    }

    /**
     * Synchronizes the authoritative regional layout, salted seed, and active player region
     * when a {@link ServerPlayer} joins the server.
     */
    public static void onPlayerJoin(ServerPlayer player) {
        if (player == null) {
            return;
        }

        ResourceLocation currentRegionId = CommonRegionMovementTracker.evaluatePlayerRegionOnLifecycle(player, true);
        sendFullRegionalSync(player, currentRegionId, "join");
    }

    /**
     * Channel-registration safety net invoked when a client advertises newly receivable S2C channels
     * during Play phase (e.g., behind proxies or delayed channel negotiation on Fabric).
     */
    public static void onPlayerChannelsRegistered(ServerPlayer player, Collection<ResourceLocation> channels) {
        if (player == null || channels == null || channels.isEmpty()) {
            return;
        }

        boolean relevantChannel = channels.contains(ClientboundSyncRegionalLayoutPacket.TYPE.id())
                || channels.contains(ClientboundSyncRegionalSeedPacket.TYPE.id())
                || channels.contains(ClientboundSyncPlayerRegionPacket.TYPE.id());
        if (!relevantChannel) {
            return;
        }

        if (player instanceof IPlayerRegionTracker tracker && tracker.regional$isLayoutSynced()) {
            return;
        }

        ResourceLocation currentRegionId = CommonRegionMovementTracker.evaluatePlayerRegionOnLifecycle(player, false);
        sendFullRegionalSync(player, currentRegionId, "channel_register");
    }

    /**
     * Re-evaluates and transmits the player's authoritative region after respawning.
     */
    public static void onPlayerRespawn(ServerPlayer player) {
        if (player == null) {
            return;
        }

        ResourceLocation currentRegionId = CommonRegionMovementTracker.evaluatePlayerRegionOnLifecycle(player, true);
        IPlatformHelper.getInstance().sendSyncPlayerRegionPacket(player, currentRegionId);
        RegionalModConstants.LOGGER.debug(
                "Synced active region {} to {} after respawn.",
                currentRegionId,
                player.getGameProfile().getName()
        );
    }

    /**
     * Re-evaluates and transmits the player's authoritative region after changing dimensions.
     */
    public static void onPlayerChangedDimension(ServerPlayer player) {
        if (player == null) {
            return;
        }

        ResourceLocation currentRegionId = CommonRegionMovementTracker.evaluatePlayerRegionOnLifecycle(player, true);
        IPlatformHelper.getInstance().sendSyncPlayerRegionPacket(player, currentRegionId);
        RegionalModConstants.LOGGER.debug(
                "Synced active region {} to {} after dimension change.",
                currentRegionId,
                player.getGameProfile().getName()
        );
    }

    private static void sendFullRegionalSync(ServerPlayer player, ResourceLocation currentRegionId, String trigger) {
        long seed = activeSaltedRegionalSeed;
        if (seed == 0L) {
            seed = ThreadLocalRegionCache.getActiveWorldSeed();
        }
        if (seed == 0L && player.getServer() != null) {
            long rawSeed = player.getServer().getWorldData().worldGenOptions().seed();
            seed = ClientboundSyncRegionalSeedPacket.computeSaltedRegionalSeed(rawSeed);
            activeSaltedRegionalSeed = seed;
        }

        RegionRegistry registry = RegionRegistry.getInstance();
        ClientboundSyncRegionalLayoutPacket layoutPacket = registry.createLayoutSyncPacket(seed, currentRegionId);

        IPlatformHelper platform = IPlatformHelper.getInstance();
        boolean layoutSent = platform.sendSyncLayoutPacket(player, layoutPacket);
        platform.sendSyncSeedPacket(player, seed);
        platform.sendSyncPlayerRegionPacket(player, currentRegionId);

        if (layoutSent) {
            if (player instanceof IPlayerRegionTracker tracker) {
                tracker.regional$setLayoutSynced(true);
            }
            RegionalModConstants.LOGGER.info(
                    "Sent authoritative regional sync to {} on {} (regions={}, uniqueAnchors={}, cellShift={}, mode={}, initialRegion={}).",
                    player.getGameProfile().getName(),
                    trigger,
                    registry.getEvaluatedRegionCount(),
                    layoutPacket.uniqueAnchors().size(),
                    layoutPacket.voronoiCellShift(),
                    layoutPacket.generationMode(),
                    currentRegionId
            );
        } else {
            RegionalModConstants.LOGGER.info(
                    "Deferred regional layout sync for {} on {} (channel {} not yet advertised by client; awaiting channel registration or vanilla client).",
                    player.getGameProfile().getName(),
                    trigger,
                    ClientboundSyncRegionalLayoutPacket.TYPE.id()
            );
        }
    }
}
