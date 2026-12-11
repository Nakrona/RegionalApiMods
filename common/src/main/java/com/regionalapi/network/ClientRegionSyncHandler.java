package com.regionalapi.network;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.core.region.RegionRegistry;
import net.minecraft.resources.ResourceLocation;

/**
 * Side-safe client payload receiver and authoritative state coordinator shared across all loaders.
 * <p>
 * Strictly avoids importing {@code net.minecraft.client.*} so loader network registrars in
 * NeoForge and Forge can safely reference its handlers on Dedicated Servers without any
 * {@link NoClassDefFoundError} risk.
 * <p>
 * All packet handler methods MUST be invoked on the client main/render thread
 * ({@code client.execute(...)} on Fabric, {@code context.enqueueWork(...)} on NeoForge,
 * {@code addMain(...)} on Forge).
 */
public final class ClientRegionSyncHandler {

    private static volatile ResourceLocation currentRegionId = RegionRegistry.FALLBACK_WILDS_LOCATION;

    private ClientRegionSyncHandler() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated.");
    }

    /**
     * Updates the local player's current authoritative region identifier.
     *
     * @param regionId The new {@link ResourceLocation} region ID.
     */
    public static void setCurrentRegion(ResourceLocation regionId) {
        currentRegionId = (regionId != null) ? regionId : RegionRegistry.FALLBACK_WILDS_LOCATION;
    }

    /**
     * Retrieves the current cached authoritative region identifier on the client.
     */
    public static ResourceLocation getCurrentRegion() {
        return currentRegionId;
    }

    /**
     * Processes {@link ClientboundSyncRegionalLayoutPacket} on the client main thread.
     */
    public static void handleSyncLayout(ClientboundSyncRegionalLayoutPacket payload) {
        if (payload == null) {
            return;
        }

        RegionRegistry registry = RegionRegistry.getInstance();
        boolean appliedRemoteLayout = registry.applyClientSyncedLayout(payload);
        ClientboundSyncRegionalSeedPacket.setClientRegionalSeed(payload.regionalSeed());
        setCurrentRegion(payload.initialPlayerRegionId());

        if (appliedRemoteLayout) {
            RegionalModConstants.LOGGER.info(
                    "Received authoritative regional layout from server (regions={}, uniqueAnchors={}, cellShift={}, mode={}, initialRegion={}).",
                    registry.getEvaluatedRegionCount(),
                    payload.uniqueAnchors().size(),
                    payload.voronoiCellShift(),
                    payload.generationMode(),
                    currentRegionId
            );
        } else {
            RegionalModConstants.LOGGER.debug(
                    "Received local integrated-server regional layout sync (regions={}, initialRegion={}); preserving server-authoritative registry.",
                    registry.getEvaluatedRegionCount(),
                    currentRegionId
            );
        }
    }

    /**
     * Processes {@link ClientboundSyncRegionalSeedPacket} on the client main thread.
     */
    public static void handleSyncSeed(ClientboundSyncRegionalSeedPacket payload) {
        if (payload == null) {
            return;
        }

        long seed = payload.regionalSeed();
        ClientboundSyncRegionalSeedPacket.setClientRegionalSeed(seed);

        RegionRegistry registry = RegionRegistry.getInstance();
        if (!registry.isFrozen()) {
            // Backward compatibility with servers running older RegionalAPI (< 1.0.12) that only transmit the seed packet
            registry.freezeLocalFallbackForClient(seed);
            RegionalModConstants.LOGGER.info(
                    "Received regional seed from legacy server; froze {} local region definitions on client fallback.",
                    registry.getEvaluatedRegionCount()
            );
        } else {
            RegionalModConstants.LOGGER.debug("Confirmed salted regional seed synchronization on client.");
        }
    }

    /**
     * Processes {@link ClientboundSyncPlayerRegionPacket} on the client main thread.
     */
    public static void handleSyncPlayerRegion(ClientboundSyncPlayerRegionPacket payload) {
        if (payload == null) {
            return;
        }

        ResourceLocation previous = currentRegionId;
        setCurrentRegion(payload.regionId());
        if (!currentRegionId.equals(previous)) {
            RegionalModConstants.LOGGER.debug("Synced active client region: {} -> {}", previous, currentRegionId);
        }
    }

    /**
     * Clears client-side regional sync state upon disconnecting from a server or exiting a world.
     * Prevents remote server seeds, configs, or region layouts from leaking into subsequent sessions.
     */
    public static void onClientDisconnect() {
        currentRegionId = RegionRegistry.FALLBACK_WILDS_LOCATION;
        ClientboundSyncRegionalSeedPacket.resetClientRegionalSeed();

        boolean clearedRemoteSync = RegionRegistry.getInstance().resetClientSync();
        if (clearedRemoteSync) {
            RegionalModConstants.LOGGER.info("Cleared remote server regional layout, seed, and tracker state on disconnect.");
        } else {
            RegionalModConstants.LOGGER.debug("Reset client region tracker on disconnect (integrated server shutdown pending).");
        }
    }
}
