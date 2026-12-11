package com.regionalapi.forge;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.core.config.RegionalApiConfig;
import com.regionalapi.network.ClientRegionSyncHandler;
import com.regionalapi.network.ClientboundSyncPlayerRegionPacket;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import com.regionalapi.platform.IPlatformHelper;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.Channel;
import net.minecraftforge.network.ChannelBuilder;

/**
 * Main Forge entry point for **RegionalAPI** ({@code regionalapi}).
 * <p>
 * Executes on both Dedicated Servers and Clients. Strictly free of {@code net.minecraft.client.*}
 * imports; client-only lifecycle hooks reside in {@link RegionalForgeClientEvents}.
 */
@Mod(RegionalModConstants.MOD_ID)
public final class RegionalForgeMod {

    public static final Channel<CustomPacketPayload> NETWORK_CHANNEL = ChannelBuilder
            .named(ResourceLocation.fromNamespaceAndPath(RegionalModConstants.MOD_ID, "main"))
            .optional()
            .payloadChannel()
            .play()
            .clientbound()
            .addMain(
                    ClientboundSyncRegionalLayoutPacket.TYPE,
                    ClientboundSyncRegionalLayoutPacket.STREAM_CODEC.cast(),
                    (payload, context) -> ClientRegionSyncHandler.handleSyncLayout(payload)
            )
            .addMain(
                    ClientboundSyncRegionalSeedPacket.TYPE,
                    ClientboundSyncRegionalSeedPacket.STREAM_CODEC.cast(),
                    (payload, context) -> ClientRegionSyncHandler.handleSyncSeed(payload)
            )
            .addMain(
                    ClientboundSyncPlayerRegionPacket.TYPE,
                    ClientboundSyncPlayerRegionPacket.STREAM_CODEC.cast(),
                    (payload, context) -> ClientRegionSyncHandler.handleSyncPlayerRegion(payload)
            )
            .build();

    public RegionalForgeMod() {
        RegionalApiConfig.loadOrCreate(IPlatformHelper.getInstance().getConfigDirectory());
        MinecraftForge.EVENT_BUS.register(new RegionForgeGameplayListeners());

        RegionalModConstants.LOGGER.info(
                "Registered Forge S2C network payloads on channel {}: {}, {}, {}",
                NETWORK_CHANNEL.getName(),
                ClientboundSyncRegionalLayoutPacket.TYPE.id(),
                ClientboundSyncRegionalSeedPacket.TYPE.id(),
                ClientboundSyncPlayerRegionPacket.TYPE.id()
        );
        RegionalModConstants.LOGGER.info("RegionalAPI Forge initialized (2D Laguerre-Voronoi & 3D Biome Masking Engine).");
    }
}
