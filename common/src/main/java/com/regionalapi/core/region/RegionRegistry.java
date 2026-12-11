package com.regionalapi.core.region;

import com.regionalapi.RegionalModConstants;
import com.regionalapi.core.cache.ThreadLocalRegionCache;
import com.regionalapi.core.config.RegionalApiConfig;
import com.regionalapi.core.math.DeterministicHash;
import com.regionalapi.core.math.VoronoiEngine2D;
import com.regionalapi.network.ClientboundSyncRegionalLayoutPacket;
import com.regionalapi.network.ClientboundSyncRegionalSeedPacket;
import com.regionalapi.platform.IPlatformHelper;
import it.unimi.dsi.fastutil.objects.Object2ShortOpenHashMap;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central deterministic registry mapping {@link ResourceLocation} region identifiers to compact
 * primitive {@code short} IDs ({@code 0, 1, 2...}) and flat lookup arrays.
 * <p>
 * Before world generation and spawn chunk loading ({@code ServerAboutToStartEvent} on NeoForge/Forge,
 * {@code ServerLifecycleEvents.SERVER_STARTING} on Fabric), all registered {@link RegionDefinition}
 * instances are sorted deterministically, assigned sequential primitive {@code short} IDs, bound to direct
 * {@code Holder<Biome>} references, and indexed into a flat ticket table and a 2D QuadTree for
 * {@code isUnique == true} regions.
 */
public final class RegionRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegionRegistry.class);

    /**
     * Reserved primitive ID {@code 0} representing the fallback Wilds / unmapped exterior region.
     */
    public static final short FALLBACK_WILDS_ID = 0;

    public static final ResourceLocation FALLBACK_WILDS_LOCATION =
            ResourceLocation.fromNamespaceAndPath(RegionalModConstants.MOD_ID, "wilds");

    private static final RegionRegistry INSTANCE = new RegionRegistry();

    private final Map<ResourceLocation, RegionDefinition> pendingDefinitions = new ConcurrentHashMap<>();
    private volatile Object2ShortOpenHashMap<ResourceLocation> idToRawMap = createFallbackRawMap();

    // Flat primitive-indexed arrays for O(1) Zero-GC lookups on worldgen and entity spawn hot paths
    private volatile RegionDefinition[] flatDefinitionsByRawId = new RegionDefinition[1];
    private volatile short[] weightedTicketTable = new short[]{FALLBACK_WILDS_ID};
    private volatile UniqueRegionQuadTree uniqueQuadTree = null;
    private volatile List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> uniqueAnchorSnapshots = List.of();
    private volatile boolean hasUniqueRegions = false;
    private volatile boolean frozen = false;
    private volatile boolean serverAuthoritative = false;
    private volatile boolean clientSynced = false;

    private volatile VoronoiEngine2D.GenerationMode generationMode = VoronoiEngine2D.GenerationMode.INFINITE_TESSELLATION;
    private volatile long maxFiniteRadiusSqQuart = (2500L * 2500L); // Default 10,000 blocks (2,500 QuartPos) radius squared
    private volatile int configuredVoronoiCellShift = 0; // 0 = auto-computed from region weight
    private volatile boolean autoComputeCellShift = true;

    private RegionRegistry() {
        RegionDefinition fallback = new RegionDefinition(
                FALLBACK_WILDS_LOCATION,
                0,
                1,
                false,
                0,
                64,
                Optional.empty()
        );
        fallback.assignRawId(FALLBACK_WILDS_ID);
        this.pendingDefinitions.put(FALLBACK_WILDS_LOCATION, fallback);
        this.flatDefinitionsByRawId[0] = fallback;
    }

    private static Object2ShortOpenHashMap<ResourceLocation> createFallbackRawMap() {
        Object2ShortOpenHashMap<ResourceLocation> map = new Object2ShortOpenHashMap<>();
        map.defaultReturnValue((short) -1);
        map.put(FALLBACK_WILDS_LOCATION, FALLBACK_WILDS_ID);
        return map;
    }

    public static RegionRegistry getInstance() {
        return INSTANCE;
    }

    /**
     * Registers a {@link RegionDefinition} prior to server startup freeze.
     *
     * @param definition The region definition to register.
     */
    public synchronized void register(RegionDefinition definition) {
        if (definition == null) {
            throw new IllegalArgumentException("RegionDefinition cannot be null.");
        }
        this.pendingDefinitions.put(definition.id(), definition);
        if (this.autoComputeCellShift) {
            updateDynamicCellShift();
        }
    }

    /**
     * Resolves the maximum weight in blocks across all registered non-fallback regions.
     * Prioritizes non-unique repeating regions, falling back to all regions if only unique regions exist.
     *
     * @return Maximum registered region weight in blocks, or 0 if none registered.
     */
    public int getMaxRegisteredRegionWeight() {
        int maxNonUniqueWeight = 0;
        int maxAnyWeight = 0;
        for (RegionDefinition def : this.pendingDefinitions.values()) {
            if (!FALLBACK_WILDS_LOCATION.equals(def.id())) {
                if (def.weight() > maxAnyWeight) {
                    maxAnyWeight = def.weight();
                }
                if (!def.isUnique() && def.weight() > maxNonUniqueWeight) {
                    maxNonUniqueWeight = def.weight();
                }
            }
        }
        return (maxNonUniqueWeight > 0) ? maxNonUniqueWeight : maxAnyWeight;
    }

    /**
     * Configures the Voronoi grid cell shift.
     *
     * @param shift Log2 shift in range [7, 13], or 0 to enable auto-computation from registered region weights.
     */
    public synchronized void setVoronoiCellShift(int shift) {
        if (shift <= 0) {
            this.configuredVoronoiCellShift = 0;
            this.autoComputeCellShift = true;
            updateDynamicCellShift();
        } else {
            int clamped = Math.clamp(shift, VoronoiEngine2D.MIN_CELL_SHIFT, VoronoiEngine2D.MAX_CELL_SHIFT);
            this.configuredVoronoiCellShift = clamped;
            this.autoComputeCellShift = false;
            VoronoiEngine2D.setActiveCellShift(clamped);
        }
        ThreadLocalRegionCache.invalidateAll();
        com.regionalapi.api.RegionalApi.getInstance().clearServerCache();
    }

    public int getConfiguredVoronoiCellShift() {
        return this.configuredVoronoiCellShift;
    }

    public boolean isAutoComputeCellShift() {
        return this.autoComputeCellShift;
    }

    /**
     * Recalculates and applies the active cell shift to {@link VoronoiEngine2D}.
     */
    public synchronized void updateDynamicCellShift() {
        if (this.autoComputeCellShift) {
            int maxWeight = getMaxRegisteredRegionWeight();
            int computedShift = VoronoiEngine2D.computeCellShiftFromWeight(maxWeight);
            VoronoiEngine2D.setActiveCellShift(computedShift);
        } else {
            VoronoiEngine2D.setActiveCellShift(this.configuredVoronoiCellShift);
        }
    }

    /**
     * Configures the world generation mode and finite centralized radius in block units.
     *
     * @param mode                  The {@link VoronoiEngine2D.GenerationMode} to use.
     * @param maxFiniteRadiusBlocks The maximum radius in blocks around {@code (0, 0)} when using {@code FINITE_CENTRALIZED}.
     */
    public void configureGenerationMode(VoronoiEngine2D.GenerationMode mode, int maxFiniteRadiusBlocks) {
        this.generationMode = mode;
        long radiusQuart = Math.max(16L, maxFiniteRadiusBlocks >> 2);
        this.maxFiniteRadiusSqQuart = radiusQuart * radiusQuart;
        ThreadLocalRegionCache.invalidateAll();
        com.regionalapi.api.RegionalApi.getInstance().clearServerCache();
    }

    public VoronoiEngine2D.GenerationMode getGenerationMode() {
        return this.generationMode;
    }

    public long getMaxFiniteRadiusSqQuart() {
        return this.maxFiniteRadiusSqQuart;
    }

    /**
     * Freezes the registry prior to world and spawn chunk loading ({@code ServerAboutToStartEvent} on NeoForge/Forge,
     * {@code ServerLifecycleEvents.SERVER_STARTING} on Fabric), resolving all {@code Holder<Biome>}
     * references directly and building flat O(1) lookup arrays and the unique region QuadTree.
     *
     * @param server The starting {@link MinecraftServer}.
     */
    public synchronized void freezeAndIndex(MinecraftServer server) {
        if (!RegionalApiConfig.isLoaded()) {
            RegionalApiConfig.loadOrCreate(IPlatformHelper.getInstance().getConfigDirectory());
        }
        updateDynamicCellShift();

        Registry<Biome> biomeRegistry = server.registryAccess().registryOrThrow(Registries.BIOME);
        ServerLevel overworld = server.overworld();
        long rawWorldSeed = server.getWorldData().worldGenOptions().seed();
        long regionalSeed = ClientboundSyncRegionalSeedPacket.computeSaltedRegionalSeed(rawWorldSeed);
        ThreadLocalRegionCache.setAuthoritativeRegionalSeed(regionalSeed);
        UniqueRegionSavedData savedData = (overworld != null) ? UniqueRegionSavedData.getOrCreate(overworld) : null;

        // Sort non-fallback regions deterministically by ResourceLocation string
        List<RegionDefinition> sortedList = new ArrayList<>(this.pendingDefinitions.values());
        sortedList.removeIf(def -> FALLBACK_WILDS_LOCATION.equals(def.id()));
        sortedList.sort(Comparator.comparing(def -> def.id().toString()));

        int totalCount = sortedList.size() + 1;
        if (totalCount > Short.MAX_VALUE) {
            throw new IllegalStateException("RegionalAPI supports at most " + Short.MAX_VALUE + " regions.");
        }

        RegionDefinition[] newFlatArray = new RegionDefinition[totalCount];
        Object2ShortOpenHashMap<ResourceLocation> newIdToRawMap = new Object2ShortOpenHashMap<>(totalCount);
        newIdToRawMap.defaultReturnValue((short) -1);

        RegionDefinition fallback = this.pendingDefinitions.get(FALLBACK_WILDS_LOCATION);
        fallback.assignRawId(FALLBACK_WILDS_ID);
        if (fallback.biomeMaskRule() != null) {
            fallback.biomeMaskRule().freezeHolders(biomeRegistry);
        }
        newFlatArray[FALLBACK_WILDS_ID] = fallback;
        newIdToRawMap.put(FALLBACK_WILDS_LOCATION, FALLBACK_WILDS_ID);

        int totalTickets = 0;
        List<RegionDefinition> uniqueList = new ArrayList<>();

        for (int i = 0; i < sortedList.size(); i++) {
            short rawId = (short) (i + 1);
            RegionDefinition def = sortedList.get(i);
            def.assignRawId(rawId);
            if (def.biomeMaskRule() != null) {
                def.biomeMaskRule().freezeHolders(biomeRegistry);
            }
            newFlatArray[rawId] = def;
            newIdToRawMap.put(def.id(), rawId);

            if (def.isUnique()) {
                uniqueList.add(def);
            } else {
                totalTickets += def.selectionTicketWeight();
            }
        }

        // Build flat ticket lookup array for non-unique tessellating regions
        this.weightedTicketTable = buildWeightedTicketTable(newFlatArray, totalTickets);

        // Pre-compute and index isUnique == true regions into the 2D QuadTree
        if (!uniqueList.isEmpty()) {
            List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> anchorSnapshots = new ArrayList<>(uniqueList.size());
            this.uniqueQuadTree = buildUniqueRegionQuadTree(uniqueList, regionalSeed, savedData, anchorSnapshots);
            this.uniqueAnchorSnapshots = List.copyOf(anchorSnapshots);
            this.hasUniqueRegions = true;
        } else {
            this.uniqueQuadTree = null;
            this.uniqueAnchorSnapshots = List.of();
            this.hasUniqueRegions = false;
        }

        this.flatDefinitionsByRawId = newFlatArray;
        this.idToRawMap = newIdToRawMap;
        this.serverAuthoritative = true;
        this.clientSynced = false;
        this.frozen = true;

        ThreadLocalRegionCache.invalidateAll();
        com.regionalapi.api.RegionalApi.getInstance().clearServerCache();

        LOGGER.info("RegionalAPI frozen {} region definitions ({} unique regions indexed in QuadTree, Voronoi cell shift={}, cell size={} quarts / {} blocks).",
                newFlatArray.length, uniqueList.size(), VoronoiEngine2D.getActiveCellShift(), VoronoiEngine2D.getActiveCellSizeQuarts(), VoronoiEngine2D.getActiveCellSizeQuarts() << 2);
    }

    /**
     * Synchronizes and persists {@code isUnique == true} region anchor coordinates with the Overworld's
     * {@link UniqueRegionSavedData} once {@code server.overworld()} is initialized after level creation.
     *
     * @param server The running {@link MinecraftServer}.
     */
    public synchronized void syncUniqueRegionsWithOverworld(MinecraftServer server) {
        if (!this.frozen) {
            freezeAndIndex(server);
            return;
        }
        if (!this.hasUniqueRegions) {
            return;
        }

        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }

        UniqueRegionSavedData savedData = UniqueRegionSavedData.getOrCreate(overworld);
        long rawWorldSeed = server.getWorldData().worldGenOptions().seed();
        long regionalSeed = ClientboundSyncRegionalSeedPacket.computeSaltedRegionalSeed(rawWorldSeed);

        List<RegionDefinition> uniqueList = new ArrayList<>();
        RegionDefinition[] currentArray = this.flatDefinitionsByRawId;
        for (int i = 1; i < currentArray.length; i++) {
            RegionDefinition def = currentArray[i];
            if (def != null && def.isUnique()) {
                uniqueList.add(def);
            }
        }

        if (uniqueList.isEmpty()) {
            return;
        }

        boolean coordinatesChanged = false;
        UniqueRegionQuadTree currentTree = this.uniqueQuadTree;
        for (int i = 0; i < uniqueList.size(); i++) {
            RegionDefinition uniqueDef = uniqueList.get(i);
            long savedPacked = savedData.getPackedQuartCenter(uniqueDef.id());
            long currentBlockPacked = (currentTree != null) ? currentTree.findCenterBlockPosPacked(uniqueDef.rawId()) : Long.MIN_VALUE;
            if (savedPacked != Long.MIN_VALUE && currentBlockPacked != Long.MIN_VALUE) {
                int savedQX = (int) (savedPacked >> 32);
                int savedQZ = (int) savedPacked;
                int currentQX = ((int) (currentBlockPacked >> 32)) >> 2;
                int currentQZ = ((int) currentBlockPacked) >> 2;
                if (savedQX != currentQX || savedQZ != currentQZ) {
                    coordinatesChanged = true;
                }
            }
        }

        List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> anchorSnapshots = new ArrayList<>(uniqueList.size());
        this.uniqueQuadTree = buildUniqueRegionQuadTree(uniqueList, regionalSeed, savedData, anchorSnapshots);
        this.uniqueAnchorSnapshots = List.copyOf(anchorSnapshots);
        if (coordinatesChanged) {
            ThreadLocalRegionCache.invalidateAll();
            com.regionalapi.api.RegionalApi.getInstance().clearServerCache();
        }
    }

    /**
     * Builds an immutable {@link ClientboundSyncRegionalLayoutPacket} capturing the server's
     * complete frozen region layout, configuration, and persisted unique region anchors.
     *
     * @param regionalSeed          The authoritative salted 64-bit regional seed.
     * @param initialPlayerRegionId The joining player's initial authoritative region identifier.
     * @return Wire-ready layout synchronization payload.
     */
    public ClientboundSyncRegionalLayoutPacket createLayoutSyncPacket(
            long regionalSeed,
            ResourceLocation initialPlayerRegionId
    ) {
        RegionDefinition[] defs = this.flatDefinitionsByRawId;
        List<ClientboundSyncRegionalLayoutPacket.RegionEntry> entries = new ArrayList<>(Math.max(0, defs.length - 1));
        for (int rawId = 1; rawId < defs.length; rawId++) {
            RegionDefinition def = defs[rawId];
            if (def != null) {
                entries.add(new ClientboundSyncRegionalLayoutPacket.RegionEntry(
                        (short) rawId,
                        def.id(),
                        def.weight(),
                        def.selectionTicketWeight(),
                        def.isUnique(),
                        def.uniqueSearchMinRadiusBlocks(),
                        def.uniqueSearchMaxRadiusBlocks()
                ));
            }
        }

        return new ClientboundSyncRegionalLayoutPacket(
                regionalSeed,
                this.generationMode,
                this.maxFiniteRadiusSqQuart,
                VoronoiEngine2D.getActiveCellShift(),
                List.copyOf(entries),
                this.uniqueAnchorSnapshots,
                (initialPlayerRegionId != null) ? initialPlayerRegionId : FALLBACK_WILDS_LOCATION
        );
    }

    /**
     * Applies an authoritative server regional layout snapshot on a Dedicated Server or LAN client.
     * <p>
     * Never mutates {@code pendingDefinitions} so locally registered addon regions remain intact
     * for subsequent Singleplayer worlds. Skips overwriting when {@code serverAuthoritative == true}
     * (Integrated Server / Singleplayer) to preserve server-resolved {@link BiomeMaskRule} holders.
     *
     * @param packet The received server layout synchronization packet.
     * @return {@code true} if the remote layout was applied to this client registry,
     *         {@code false} if skipped because a local integrated server is already authoritative.
     */
    public synchronized boolean applyClientSyncedLayout(ClientboundSyncRegionalLayoutPacket packet) {
        if (packet == null || this.serverAuthoritative) {
            return false;
        }

        List<ClientboundSyncRegionalLayoutPacket.RegionEntry> entries = packet.regions();
        int maxRawId = 0;
        for (int i = 0, size = entries.size(); i < size; i++) {
            int rawId = entries.get(i).rawId();
            if (rawId > maxRawId && rawId < Short.MAX_VALUE) {
                maxRawId = rawId;
            }
        }

        int totalCount = maxRawId + 1;
        RegionDefinition fallback = this.pendingDefinitions.get(FALLBACK_WILDS_LOCATION);
        RegionDefinition[] newFlatArray = new RegionDefinition[totalCount];
        Object2ShortOpenHashMap<ResourceLocation> newIdToRawMap = new Object2ShortOpenHashMap<>(totalCount);
        newIdToRawMap.defaultReturnValue((short) -1);

        newFlatArray[FALLBACK_WILDS_ID] = fallback;
        newIdToRawMap.put(FALLBACK_WILDS_LOCATION, FALLBACK_WILDS_ID);

        int totalTickets = 0;
        for (int i = 0, size = entries.size(); i < size; i++) {
            ClientboundSyncRegionalLayoutPacket.RegionEntry entry = entries.get(i);
            short rawId = entry.rawId();
            if (rawId <= 0 || rawId >= totalCount) {
                continue;
            }
            RegionDefinition syncedDef = new RegionDefinition(
                    entry.id(),
                    entry.weight(),
                    entry.selectionTicketWeight(),
                    entry.isUnique(),
                    entry.uniqueSearchMinRadiusBlocks(),
                    entry.uniqueSearchMaxRadiusBlocks(),
                    Optional.empty()
            );
            syncedDef.assignRawId(rawId);
            newFlatArray[rawId] = syncedDef;
            newIdToRawMap.put(syncedDef.id(), rawId);
            if (!syncedDef.isUnique()) {
                totalTickets += syncedDef.selectionTicketWeight();
            }
        }

        // Fill any sparse gaps safely with fallback so flat array indexing and List.of() never encounter null
        for (int rawId = 1; rawId < totalCount; rawId++) {
            if (newFlatArray[rawId] == null) {
                newFlatArray[rawId] = fallback;
            }
        }

        this.generationMode = packet.generationMode();
        this.maxFiniteRadiusSqQuart = packet.maxFiniteRadiusSqQuart();
        VoronoiEngine2D.setActiveCellShift(packet.voronoiCellShift());
        this.weightedTicketTable = buildWeightedTicketTable(newFlatArray, totalTickets);

        List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> anchors = packet.uniqueAnchors();
        if (!anchors.isEmpty()) {
            UniqueRegionQuadTree quadTree = new UniqueRegionQuadTree(-1_000_000, -1_000_000, 1_000_000, 1_000_000);
            int inserted = 0;
            for (int i = 0, size = anchors.size(); i < size; i++) {
                ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry anchor = anchors.get(i);
                short rawId = anchor.rawId();
                if (rawId <= 0 || rawId >= newFlatArray.length) {
                    continue;
                }
                RegionDefinition uniqueDef = newFlatArray[rawId];
                if (uniqueDef == null || FALLBACK_WILDS_LOCATION.equals(uniqueDef.id())) {
                    continue;
                }
                int influenceRadiusQuart = Math.max(16, uniqueDef.weight() >> 2);
                long siteHash = DeterministicHash.hashGridCell(packet.regionalSeed(), anchor.centerQuartX(), anchor.centerQuartZ());
                long token = (siteHash & 0xFFFF_FFFF_FFFF_0000L) | (uniqueDef.rawId() & 0xFFFFL);
                quadTree.insert(
                        uniqueDef.rawId(),
                        anchor.centerQuartX(),
                        anchor.centerQuartZ(),
                        influenceRadiusQuart,
                        uniqueDef.weightSquaredQuart(),
                        token
                );
                inserted++;
            }
            this.uniqueQuadTree = (inserted > 0) ? quadTree : null;
            this.uniqueAnchorSnapshots = List.copyOf(anchors);
            this.hasUniqueRegions = (inserted > 0);
        } else {
            this.uniqueQuadTree = null;
            this.uniqueAnchorSnapshots = List.of();
            this.hasUniqueRegions = false;
        }

        this.flatDefinitionsByRawId = newFlatArray;
        this.idToRawMap = newIdToRawMap;
        this.frozen = true;
        this.clientSynced = true;

        ThreadLocalRegionCache.setAuthoritativeRegionalSeed(packet.regionalSeed());
        ThreadLocalRegionCache.invalidateAll();
        return true;
    }

    /**
     * Legacy compatibility fallback for clients connecting to older servers (&lt; 1.0.12) that
     * transmit {@link ClientboundSyncRegionalSeedPacket} without {@link ClientboundSyncRegionalLayoutPacket}.
     * Freezes locally registered {@code pendingDefinitions} using the received salted seed.
     *
     * @param regionalSeed The salted regional seed received from the legacy server.
     */
    public synchronized void freezeLocalFallbackForClient(long regionalSeed) {
        if (this.serverAuthoritative || this.frozen || regionalSeed == 0L) {
            return;
        }
        updateDynamicCellShift();

        List<RegionDefinition> sortedList = new ArrayList<>(this.pendingDefinitions.values());
        sortedList.removeIf(def -> FALLBACK_WILDS_LOCATION.equals(def.id()));
        sortedList.sort(Comparator.comparing(def -> def.id().toString()));

        int totalCount = sortedList.size() + 1;
        RegionDefinition[] newFlatArray = new RegionDefinition[totalCount];
        Object2ShortOpenHashMap<ResourceLocation> newIdToRawMap = new Object2ShortOpenHashMap<>(totalCount);
        newIdToRawMap.defaultReturnValue((short) -1);

        RegionDefinition fallback = this.pendingDefinitions.get(FALLBACK_WILDS_LOCATION);
        newFlatArray[FALLBACK_WILDS_ID] = fallback;
        newIdToRawMap.put(FALLBACK_WILDS_LOCATION, FALLBACK_WILDS_ID);

        int totalTickets = 0;
        List<RegionDefinition> uniqueList = new ArrayList<>();
        for (int i = 0; i < sortedList.size(); i++) {
            short rawId = (short) (i + 1);
            RegionDefinition def = sortedList.get(i);
            def.assignRawId(rawId);
            newFlatArray[rawId] = def;
            newIdToRawMap.put(def.id(), rawId);
            if (def.isUnique()) {
                uniqueList.add(def);
            } else {
                totalTickets += def.selectionTicketWeight();
            }
        }

        this.weightedTicketTable = buildWeightedTicketTable(newFlatArray, totalTickets);
        if (!uniqueList.isEmpty()) {
            List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> anchorSnapshots = new ArrayList<>(uniqueList.size());
            this.uniqueQuadTree = buildUniqueRegionQuadTree(uniqueList, regionalSeed, null, anchorSnapshots);
            this.uniqueAnchorSnapshots = List.copyOf(anchorSnapshots);
            this.hasUniqueRegions = true;
        } else {
            this.uniqueQuadTree = null;
            this.uniqueAnchorSnapshots = List.of();
            this.hasUniqueRegions = false;
        }

        this.flatDefinitionsByRawId = newFlatArray;
        this.idToRawMap = newIdToRawMap;
        this.frozen = true;
        this.clientSynced = true;
        ThreadLocalRegionCache.invalidateAll();
    }

    /**
     * Resets remote client-synced layout state upon disconnecting from a Dedicated/LAN server,
     * restoring local {@link RegionalApiConfig} values without affecting {@code pendingDefinitions}.
     *
     * @return {@code true} if remote client state was cleared, {@code false} if a local integrated
     *         server is still active and will perform cleanup in {@link #onServerStopped()}.
     */
    public synchronized boolean resetClientSync() {
        if (this.serverAuthoritative) {
            return false;
        }
        resetRuntimeArraysToFallback();
        this.frozen = false;
        this.clientSynced = false;
        RegionalApiConfig.reapplyLocalConfig();
        ThreadLocalRegionCache.resetSeed();
        return true;
    }

    /**
     * Resets server-authoritative runtime lookup tables when a local or dedicated server stops,
     * keeping {@code pendingDefinitions} intact for future world loads or server connections.
     */
    public synchronized void onServerStopped() {
        resetRuntimeArraysToFallback();
        this.serverAuthoritative = false;
        this.clientSynced = false;
        this.frozen = false;
    }

    private void resetRuntimeArraysToFallback() {
        RegionDefinition fallback = this.pendingDefinitions.get(FALLBACK_WILDS_LOCATION);
        this.flatDefinitionsByRawId = new RegionDefinition[]{fallback};
        this.idToRawMap = createFallbackRawMap();
        this.weightedTicketTable = new short[]{FALLBACK_WILDS_ID};
        this.uniqueQuadTree = null;
        this.uniqueAnchorSnapshots = List.of();
        this.hasUniqueRegions = false;
    }

    private static short[] buildWeightedTicketTable(RegionDefinition[] flatArray, int totalTickets) {
        if (totalTickets <= 0) {
            return new short[]{FALLBACK_WILDS_ID};
        }
        short[] tickets = new short[totalTickets];
        int cursor = 0;
        for (int rawId = 1; rawId < flatArray.length; rawId++) {
            RegionDefinition def = flatArray[rawId];
            if (def != null && !FALLBACK_WILDS_LOCATION.equals(def.id()) && !def.isUnique()) {
                int count = def.selectionTicketWeight();
                for (int t = 0; t < count; t++) {
                    tickets[cursor++] = (short) rawId;
                }
            }
        }
        return tickets;
    }

    private UniqueRegionQuadTree buildUniqueRegionQuadTree(
            List<RegionDefinition> uniqueList,
            long regionalSeed,
            UniqueRegionSavedData savedData,
            List<ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry> outAnchors
    ) {
        UniqueRegionQuadTree quadTree = new UniqueRegionQuadTree(-1_000_000, -1_000_000, 1_000_000, 1_000_000);
        for (int i = 0; i < uniqueList.size(); i++) {
            RegionDefinition uniqueDef = uniqueList.get(i);
            long packedCenter = (savedData != null) ? savedData.getPackedQuartCenter(uniqueDef.id()) : Long.MIN_VALUE;
            int centerQX;
            int centerQZ;

            if (packedCenter != Long.MIN_VALUE) {
                centerQX = (int) (packedCenter >> 32);
                centerQZ = (int) packedCenter;
            } else {
                // Deterministically compute anchor coordinates from regionalSeed and region ID hash
                long regionSeed = DeterministicHash.mixStafford13(regionalSeed ^ uniqueDef.id().toString().hashCode());
                int minRadiusQuart = uniqueDef.uniqueSearchMinRadiusBlocks() >> 2;
                int maxRadiusQuart = uniqueDef.uniqueSearchMaxRadiusBlocks() >> 2;
                int spanQuart = Math.max(1, maxRadiusQuart - minRadiusQuart);

                int distanceQuart = minRadiusQuart + (int) (Long.remainderUnsigned(
                        DeterministicHash.mixStafford13(regionSeed + 0x9E3779B97F4A7C15L), spanQuart));

                // Deterministic octant/quadrant placement without floating-point trig in hot path (only runs once at startup)
                double angleRadians = ((DeterministicHash.mixStafford13(regionSeed + 0xBF58476D1CE4E5B9L) >>> 11) * 0x1.0p-53) * (Math.PI * 2.0D);
                centerQX = (int) Math.round(Math.cos(angleRadians) * distanceQuart);
                centerQZ = (int) Math.round(Math.sin(angleRadians) * distanceQuart);

                if (savedData != null) {
                    savedData.putPackedQuartCenter(uniqueDef.id(), centerQX, centerQZ);
                }
            }

            int influenceRadiusQuart = Math.max(16, uniqueDef.weight() >> 2);
            long siteHash = DeterministicHash.hashGridCell(regionalSeed, centerQX, centerQZ);
            long token = (siteHash & 0xFFFF_FFFF_FFFF_0000L) | (uniqueDef.rawId() & 0xFFFFL);

            quadTree.insert(
                    uniqueDef.rawId(),
                    centerQX,
                    centerQZ,
                    influenceRadiusQuart,
                    uniqueDef.weightSquaredQuart(),
                    token
            );
            if (outAnchors != null) {
                outAnchors.add(new ClientboundSyncRegionalLayoutPacket.UniqueAnchorEntry(
                        uniqueDef.rawId(),
                        centerQX,
                        centerQZ
                ));
            }
        }
        return quadTree;
    }

    public boolean isFrozen() {
        return this.frozen;
    }

    /**
     * Returns {@code true} if the registry currently holds an active layout synchronized from a remote server.
     */
    public boolean isClientSynced() {
        return this.clientSynced;
    }

    public int getEvaluatedRegionCount() {
        return this.flatDefinitionsByRawId.length;
    }

    /**
     * O(1) array-indexed lookup of a {@link RegionDefinition} by primitive {@code short} ID.
     * Zero allocations, safe for worldgen and entity spawn hot paths.
     *
     * @param rawId The primitive {@code short} region ID.
     * @return The corresponding {@link RegionDefinition}, or the fallback region if out of bounds.
     */
    public RegionDefinition getByRawId(short rawId) {
        RegionDefinition[] array = this.flatDefinitionsByRawId;
        if (rawId >= 0 && rawId < array.length) {
            return array[rawId];
        }
        return array[FALLBACK_WILDS_ID];
    }

    /**
     * Resolves the primitive {@code short} ID for a given {@link ResourceLocation}, or {@code -1} if unknown.
     */
    public short getRawId(ResourceLocation id) {
        return this.idToRawMap.getShort(id);
    }

    /**
     * Selects a non-unique region raw ID for a Voronoi cell using the pre-built ticket table.
     */
    public short selectRegionForCell(long cellHash, int gridX, int gridZ) {
        short[] table = this.weightedTicketTable;
        int len = table.length;
        if (len <= 1) {
            return table[0];
        }
        int selector = DeterministicHash.extractRegionSelector(cellHash);
        return table[selector % len];
    }

    /**
     * Queries the pre-computed {@link UniqueRegionQuadTree} if any unique regions exist.
     *
     * @return Winning unique region raw ID, or {@code -1} if none.
     */
    public short evaluateUniqueOverride(int quartX, int quartZ, long currentMinPowerDist) {
        if (!this.hasUniqueRegions) {
            return -1;
        }
        UniqueRegionQuadTree tree = this.uniqueQuadTree;
        return (tree != null) ? tree.queryDominantUniqueRegion(quartX, quartZ, currentMinPowerDist) : -1;
    }

    /**
     * Queries the pre-computed {@link UniqueRegionQuadTree} for the packed 64-bit site token.
     */
    public long evaluateUniqueOverrideToken(int quartX, int quartZ, long currentMinPowerDist) {
        if (!this.hasUniqueRegions) {
            return -1L;
        }
        UniqueRegionQuadTree tree = this.uniqueQuadTree;
        return (tree != null) ? tree.queryDominantUniqueToken(quartX, quartZ, currentMinPowerDist) : -1L;
    }

    /**
     * Queries the center block coordinates {@code ((long) blockX << 32) | (blockZ & 0xFFFFFFFFL)}
     * for a unique region in under 0.05 ms.
     */
    public long findUniqueRegionBlockCenterPacked(short uniqueRegionRawId) {
        UniqueRegionQuadTree tree = this.uniqueQuadTree;
        if (tree == null) {
            return Long.MIN_VALUE;
        }
        return tree.findCenterBlockPosPacked(uniqueRegionRawId);
    }

    public Collection<RegionDefinition> getAllDefinitions() {
        if (this.frozen) {
            return List.of(this.flatDefinitionsByRawId);
        }
        return Collections.unmodifiableCollection(this.pendingDefinitions.values());
    }
}
