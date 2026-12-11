package com.regionalapi.client;

import com.regionalapi.api.RegionalApi;
import com.regionalapi.core.cache.ThreadLocalRegionCache;
import com.regionalapi.core.region.RegionRegistry;
import com.regionalapi.network.ClientRegionSyncHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * Client-side tracker storing the authoritative player region and providing
 * debug string formatting for the F3 debug screen.
 */
public final class ClientRegionTracker {

    private ClientRegionTracker() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated.");
    }

    /**
     * Updates the local player's current authoritative region identifier.
     *
     * @param regionId The new {@link ResourceLocation} region ID.
     */
    public static void setCurrentRegion(ResourceLocation regionId) {
        ClientRegionSyncHandler.setCurrentRegion(regionId);
    }

    /**
     * Resets the client region tracker back to the fallback Wilds region.
     */
    public static void reset() {
        ClientRegionSyncHandler.setCurrentRegion(RegionRegistry.FALLBACK_WILDS_LOCATION);
    }

    /**
     * Retrieves the current cached region identifier on the client.
     */
    public static ResourceLocation getCurrentRegion() {
        return ClientRegionSyncHandler.getCurrentRegion();
    }

    /**
     * Formats the debug line for the F3 overlay (e.g. {@code "Region: regionalapi:wilds"}).
     * <p>
     * In singleplayer, evaluates the exact player block position in real time using the integrated server.
     * In dedicated multiplayer, evaluates in real time using the server-synced regional layout and
     * salted seed when available, falling back to the latest server-pushed active region identifier.
     *
     * @param minecraft The Minecraft client instance.
     * @param cameraPos The current block position of the camera.
     * @return Formatted string for the F3 debug screen.
     */
    public static String getDebugRegionString(Minecraft minecraft, BlockPos cameraPos) {
        BlockPos targetPos = (minecraft != null && minecraft.player != null) ? minecraft.player.blockPosition() : cameraPos;
        if (minecraft != null && minecraft.hasSingleplayerServer() && minecraft.level != null && targetPos != null) {
            MinecraftServer server = minecraft.getSingleplayerServer();
            if (server != null) {
                ServerLevel serverLevel = server.getLevel(minecraft.level.dimension());
                if (serverLevel != null) {
                    ResourceLocation localRegion = RegionalApi.getInstance().getRegionId(
                            serverLevel,
                            targetPos.getX(),
                            targetPos.getZ()
                    );
                    if (localRegion != null && !RegionRegistry.FALLBACK_WILDS_LOCATION.equals(localRegion)) {
                        return "Region: " + localRegion;
                    }
                }
            }
        } else if (targetPos != null
                && RegionRegistry.getInstance().isClientSynced()
                && ThreadLocalRegionCache.getActiveWorldSeed() != 0L) {
            ResourceLocation syncedRegion = RegionalApi.getInstance().getClientRegionId(
                    targetPos.getX(),
                    targetPos.getZ()
            );
            if (syncedRegion != null) {
                return "Region: " + syncedRegion;
            }
        }

        ResourceLocation id = ClientRegionSyncHandler.getCurrentRegion();
        return "Region: " + ((id != null) ? id : RegionRegistry.FALLBACK_WILDS_LOCATION);
    }
}
