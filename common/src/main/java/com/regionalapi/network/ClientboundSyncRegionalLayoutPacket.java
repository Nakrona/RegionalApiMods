package com.regionalapi.network;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.core.math.VoronoiEngine2D;
import com.regionalapi.core.region.RegionRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Authoritative Server-to-Client network payload synchronizing the server's complete
 * frozen regional layout to connecting clients.
 * <p>
 * Transmits the anti-seed-cracking salted regional seed, active {@link VoronoiEngine2D.GenerationMode},
 * finite boundary radius, active {@code voronoiCellShift}, ordered frozen region definitions,
 * persisted {@code isUnique == true} QuadTree anchor coordinates, and the player's initial region.
 * <p>
 * Enables Dedicated Server and LAN clients (including F3 debug HUD and minimap/worldmap mods)
 * to evaluate chunk-homogeneous regions with 100% mathematical parity against the server without
 * ever transmitting the raw world seed.
 */
public record ClientboundSyncRegionalLayoutPacket(
        long regionalSeed,
        VoronoiEngine2D.GenerationMode generationMode,
        long maxFiniteRadiusSqQuart,
        int voronoiCellShift,
        List<RegionEntry> regions,
        List<UniqueAnchorEntry> uniqueAnchors,
        ResourceLocation initialPlayerRegionId
) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<ClientboundSyncRegionalLayoutPacket> TYPE =
            new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(
                    RegionalModConstants.MOD_ID,
                    "sync_regional_layout"
            ));

    public static final StreamCodec<FriendlyByteBuf, ClientboundSyncRegionalLayoutPacket> STREAM_CODEC =
            StreamCodec.of(
                    ClientboundSyncRegionalLayoutPacket::encode,
                    ClientboundSyncRegionalLayoutPacket::decode
            );

    /**
     * Compact wire representation of a frozen non-fallback region definition.
     */
    public record RegionEntry(
            short rawId,
            ResourceLocation id,
            int weight,
            int selectionTicketWeight,
            boolean isUnique,
            int uniqueSearchMinRadiusBlocks,
            int uniqueSearchMaxRadiusBlocks
    ) {
    }

    /**
     * Compact wire representation of a persisted {@code isUnique == true} region QuadTree anchor.
     */
    public record UniqueAnchorEntry(
            short rawId,
            int centerQuartX,
            int centerQuartZ
    ) {
    }

    private static void encode(FriendlyByteBuf buf, ClientboundSyncRegionalLayoutPacket packet) {
        buf.writeVarLong(packet.regionalSeed);
        VoronoiEngine2D.GenerationMode mode = (packet.generationMode != null)
                ? packet.generationMode
                : VoronoiEngine2D.GenerationMode.INFINITE_TESSELLATION;
        buf.writeByte(mode.ordinal());
        buf.writeVarLong(packet.maxFiniteRadiusSqQuart);
        buf.writeByte(packet.voronoiCellShift);

        List<RegionEntry> regionList = (packet.regions != null) ? packet.regions : List.of();
        buf.writeVarInt(regionList.size());
        for (int i = 0, size = regionList.size(); i < size; i++) {
            RegionEntry entry = regionList.get(i);
            buf.writeShort(entry.rawId);
            buf.writeResourceLocation(entry.id);
            buf.writeVarInt(entry.weight);
            buf.writeVarInt(entry.selectionTicketWeight);
            buf.writeBoolean(entry.isUnique);
            buf.writeVarInt(entry.uniqueSearchMinRadiusBlocks);
            buf.writeVarInt(entry.uniqueSearchMaxRadiusBlocks);
        }

        List<UniqueAnchorEntry> anchorList = (packet.uniqueAnchors != null) ? packet.uniqueAnchors : List.of();
        buf.writeVarInt(anchorList.size());
        for (int i = 0, size = anchorList.size(); i < size; i++) {
            UniqueAnchorEntry anchor = anchorList.get(i);
            buf.writeShort(anchor.rawId);
            buf.writeVarInt(anchor.centerQuartX);
            buf.writeVarInt(anchor.centerQuartZ);
        }

        ResourceLocation initialRegion = (packet.initialPlayerRegionId != null)
                ? packet.initialPlayerRegionId
                : RegionRegistry.FALLBACK_WILDS_LOCATION;
        buf.writeResourceLocation(initialRegion);
    }

    private static ClientboundSyncRegionalLayoutPacket decode(FriendlyByteBuf buf) {
        long regionalSeed = buf.readVarLong();

        int modeOrdinal = buf.readByte() & 0xFF;
        VoronoiEngine2D.GenerationMode[] modes = VoronoiEngine2D.GenerationMode.values();
        VoronoiEngine2D.GenerationMode generationMode = (modeOrdinal < modes.length)
                ? modes[modeOrdinal]
                : VoronoiEngine2D.GenerationMode.INFINITE_TESSELLATION;

        long maxFiniteRadiusSqQuart = buf.readVarLong();
        int voronoiCellShift = Math.clamp(
                buf.readByte() & 0xFF,
                VoronoiEngine2D.MIN_CELL_SHIFT,
                VoronoiEngine2D.MAX_CELL_SHIFT
        );

        int regionCount = buf.readVarInt();
        if (regionCount < 0 || regionCount > Short.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid regional layout entry count: " + regionCount);
        }
        List<RegionEntry> regions = new ArrayList<>(regionCount);
        for (int i = 0; i < regionCount; i++) {
            short rawId = buf.readShort();
            ResourceLocation id = buf.readResourceLocation();
            int weight = buf.readVarInt();
            int ticketWeight = buf.readVarInt();
            boolean isUnique = buf.readBoolean();
            int minRadius = buf.readVarInt();
            int maxRadius = buf.readVarInt();
            regions.add(new RegionEntry(rawId, id, weight, ticketWeight, isUnique, minRadius, maxRadius));
        }

        int anchorCount = buf.readVarInt();
        if (anchorCount < 0 || anchorCount > Short.MAX_VALUE) {
            throw new IllegalArgumentException("Invalid unique anchor entry count: " + anchorCount);
        }
        List<UniqueAnchorEntry> anchors = new ArrayList<>(anchorCount);
        for (int i = 0; i < anchorCount; i++) {
            short rawId = buf.readShort();
            int centerQX = buf.readVarInt();
            int centerQZ = buf.readVarInt();
            anchors.add(new UniqueAnchorEntry(rawId, centerQX, centerQZ));
        }

        ResourceLocation initialPlayerRegionId = buf.readResourceLocation();

        return new ClientboundSyncRegionalLayoutPacket(
                regionalSeed,
                generationMode,
                maxFiniteRadiusSqQuart,
                voronoiCellShift,
                List.copyOf(regions),
                List.copyOf(anchors),
                initialPlayerRegionId
        );
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
