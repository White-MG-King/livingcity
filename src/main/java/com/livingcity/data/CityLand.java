package com.livingcity.data;

import java.util.*;
import citysim.BuildingEntry;
import citysim.BuildingKind;
import citysim.CityLedger;
import citysim.CityFrontier;
import com.livingcity.stage.CityBlueprint;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.chunk.WorldChunk;

/** Physical road samples and planned sites. Unknown building footprints stay anchors. */
public final class CityLand {
    final Set<Long> chunks = new LinkedHashSet<>();
    final Set<Long> perimeter = new HashSet<>();
    private final Map<Long,List<BlockPos>> roads = new TreeMap<>();
    private final Map<Integer,BlockPos> entrances = new TreeMap<>();
    private Set<BlockPos> connectedRoads;
    private BlockPos connectedHall;
    private List<BlockPos> accessRoad = List.of();
    private int roadCursor;
    private BlockRotation rotation = BlockRotation.NONE;
    private final Map<Integer,CityPlot> parcels = new TreeMap<>();
    private final Map<Long,List<Integer>> parcelIndex = new HashMap<>();
    private final Map<Integer,CityDemolition> demolitions = new LinkedHashMap<>();
    private CityTerrain.Plan terrainPlan;
    private boolean snapshotReady;
    private final Map<Long,Integer> bedGroups = new HashMap<>();
    public boolean hallMissing;
    private int forestIndex;
    private long forestChunk;
    private boolean woodTypeSampled;
    private BlockPos quarry;
    private int buildId=-1, cursor, foundationColumn;
    private BlockPos origin;
    private String buildBlueprint="house_4bed_combo";
    private String reason = "等待建设需求";
    private long writeDeadline = Long.MAX_VALUE;
    private CityPort.Site portSite;
    private int portSearchIndex;
    private int planningVisits;
    private String portReason = "等待港口勘测";
    private Set<Long> remoteFocus = Set.of();
    private int remoteCursor;
    final CityDevelopment development = new CityDevelopment();
    private int virtualPortCursor;

    boolean awaitingSync(CityData city, BuildingEntry entry) {
        return entry.state != BuildingEntry.State.RUIN && citysim.BuildingDefinitions.exists(entry.kind)
                && city.buildingAnchor(entry.id) == null;
    }
    public int pendingSync(CityData city) {
        return (int) city.harness().city.buildings.stream().filter(b -> awaitingSync(city, b)).count();
    }
    public int pendingSyncBeds(CityData city) {
        return city.harness().city.buildings.stream().filter(b -> b.kind == BuildingKind.HOUSE
                        && b.state == BuildingEntry.State.ACTIVE && awaitingSync(city, b))
                .mapToInt(b -> b.bedCount).sum();
    }
    /** The committed logical position is stable even after an entity anchor appears. */
    BlockPos mapBuilding(CityData city, BuildingEntry entry) {
        var site = development.site(entry.id);
        if (site != null) {
            if (CityDevelopment.PREPARED.equals(site.state())) return null;
            var plot = site.plot();
            return new BlockPos(plot.x() + plot.width() / 2, site.grade(), plot.z() + plot.depth() / 2);
        }
        var anchor = city.buildingAnchor(entry.id);
        if (anchor != null) return anchor;
        var plot = displayPlot(entry);
        return plot == null ? null : new BlockPos(plot.x() + plot.width() / 2, city.townHallPos().getY(),
                plot.z() + plot.depth() / 2);
    }

    String syncStatus(CityData city, BuildingEntry entry) {
        var site = development.site(entry.id);
        if (site != null) {
            if (CityDevelopment.PREPARED.equals(site.state())) return "unlocated";
            if (buildId == entry.id) return "syncing";
            if (city.buildingAnchor(entry.id) != null) return "synced";
            if (CityDevelopment.BLOCKED.equals(site.state())) return "materialization_blocked";
            if (!CityBlueprint.canMaterialize(site.blueprint())) return "asset_pending";
            return "pending";
        }
        if (citysim.DevelopmentPolicy.ordinary(entry.kind) && city.buildingAnchor(entry.id) == null) {
            if (entry.id == buildId) return "syncing";
            return parcels.containsKey(entry.id) ? "pending" : "unlocated";
        }
        if(citysim.BuildingDefinitions.blueprint(entry)==null)return city.buildingAnchor(entry.id)==null?"asset_pending":"core_only";
        if (city.buildingAnchor(entry.id) != null) return "synced";
        if (entry.id == buildId) return "syncing";
        return displayPlot(entry) != null ? "pending" : "unlocated";
    }

    /** Legacy delivered ordinary buildings that still lack a committed site or a physical anchor. */
    public int unlocatedBuildings(CityData city) {
        int unlocated = 0;
        for (var entry : city.harness().city.buildings) {
            if (entry.state == BuildingEntry.State.RUIN || !citysim.DevelopmentPolicy.ordinary(entry.kind)) continue;
            // A delivered site, even an unbuilt one, counts as located: the missing part is only
            // its physical realization, which is the logic backlog's concern.
            if (city.buildingAnchor(entry.id) != null || development.site(entry.id) != null
                    || parcels.containsKey(entry.id)) continue;
            unlocated++;
        }
        return unlocated;
    }

    /** Unbuilt PREPARED sites are logical reservations only; they do not draw on the map. */
    CityPlot displayPlot(BuildingEntry entry) {
        var site = development.site(entry.id);
        if (site != null && CityDevelopment.PREPARED.equals(site.state())) return null;
        var plot = parcels.get(entry.id);
        return plot != null ? plot : entry.kind == BuildingKind.PORT && portSite != null ? portSite.plot() : null;
    }

    Map<Integer, CityPlot> displayPlots(CityData city) {
        var plots = new LinkedHashMap<Integer, CityPlot>();
        parcels.forEach((id, plot) -> {
            var site = development.site(id);
            if (site == null || !CityDevelopment.PREPARED.equals(site.state())) plots.put(id, plot);
        });
        if (portSite == null) return plots;
        for (var entry : city.harness().city.buildings) {
            if (entry.kind == BuildingKind.PORT && entry.state != BuildingEntry.State.RUIN) {
                if (!plots.containsKey(entry.id)) plots.put(entry.id, portSite.plot());
                break;
            }
        }
        return plots;
    }

    public void tickVirtual(ServerWorld world, CityData city) {
        tickVirtual(city, (x, z) -> com.livingcity.web.CityMapTerrain.cachedSurface(world, x, z));
    }
    void tickVirtual(CityData city, java.util.function.BiFunction<Integer, Integer, CityMapSnapshot.Tile> map) {
        if (!city.isFounded()) return;
        var ledger = city.harness().city;
        if (portSite == null && ledger.population >= 8 && ledger.totalBeds() >= ledger.population
                && ledger.buildings.stream().noneMatch(b -> b.kind == BuildingKind.PORT)
                && (ledger.hardEvent == null || ledger.hardEvent.layer != citysim.LayerId.FOOD)) {
            var territory = List.copyOf(chunks);
            for (int n = 0; n < 32 && !territory.isEmpty(); n++) {
                int index = Math.floorMod(virtualPortCursor++, territory.size() * 64);
                var site = CityPort.forecast(city, territory.get(index / 64), index % 64, map);
                if (site == null || !city.registry.spaces().buildingAvailable(city, ledger.nextBuildingId, site.plot())) continue;
                portSite = site;
                city.registry.spaces().port(city, portSite, false);
                ledger.portLocated = true;
                break;
            }
        }
        if (portSite != null && ledger.portActive()
                && ledger.buildings.stream().noneMatch(b -> b.kind == BuildingKind.PORT)) {
            ledger.placeExisting(BuildingKind.PORT, 0);
            ledger.chronicle.log(ledger.dayCount, "港口账本生效 · 等待实景同步");
        }
        city.markDirty();
    }

    boolean hasDemolition() { return !demolitions.isEmpty(); }
    boolean hasRemoteDemand(CityData city) {
        if (!city.isFounded()) return false;
        var ledger = city.harness().city;
        return buildId >= 0 || !demolitions.isEmpty() || development.waiting() != null
                || ledger.population >= 8 && ledger.totalBeds() + ledger.pendingBeds() >= ledger.population
                && ledger.buildings.stream().noneMatch(b -> b.kind == BuildingKind.PORT);
    }

    boolean needsRemoteChunks(ServerWorld world, CityData city) {
        if (!hasRemoteDemand(city)) return false;
        if (buildId >= 0 || !demolitions.isEmpty() || development.waiting() != null) {
            var request = remoteWork(world, city);
            return request != null && request.fixed().stream().anyMatch(key -> world.getChunkManager()
                    .getWorldChunk(CityData.xOf(key), CityData.zOf(key)) == null);
        }
        for (long key : chunks) for (long nearby : neighborhood(key, 2))
            if (world.getChunkManager().getWorldChunk(CityData.xOf(nearby), CityData.zOf(nearby)) == null) return true;
        return false;
    }

    record RemoteWork(String purpose, boolean shore, List<Long> candidates, List<Long> fixed) {}

    void remoteFocus(Set<Long> focus) {
        if (remoteFocus.equals(focus)) return;
        remoteFocus = Set.copyOf(focus);
    }

    RemoteWork remoteWork(ServerWorld world, CityData city) {
        if (!city.isFounded()) return null;
        if (buildId >= 0) {
            var required = new LinkedHashSet<Long>();
            if (terrainPlan != null) required.addAll(terrainPlan.chunks());
            required.add(CityData.xzKey(origin.getX() >> 4, origin.getZ() >> 4));
            for (BlockPos road : accessRoad) required.add(CityData.xzKey(road.getX() >> 4, road.getZ() >> 4));
            return new RemoteWork("建筑施工", false, List.of(), List.copyOf(required));
        }
        for (int id : demolitions.keySet()) {
            var plot = parcels.get(id);
            if (plot != null) return new RemoteWork("建筑拆除", false, List.of(), plot.chunkKeys());
        }
        var ledger = city.harness().city;
        var pending = development.readyToMaterialize(world.getTime());
        if (pending == null) pending = development.waiting();
        if (pending != null) return new RemoteWork("地块整备", false, List.of(), developmentChunks(pending));
        boolean shore = ledger.population >= 8 && ledger.totalBeds() + ledger.pendingBeds() >= ledger.population
                && ledger.buildings.stream().noneMatch(b -> b.kind == BuildingKind.PORT)
                && (ledger.hardEvent == null || ledger.hardEvent.layer != citysim.LayerId.FOOD);
        shore |= ledger.buildings.stream().anyMatch(b -> b.kind == BuildingKind.PORT && awaitingSync(city, b));
        if (!shore) return null;
        if (shore && portSite != null) {
            var required = neighborhood(CityData.xzKey(portSite.entrance().getX() >> 4, portSite.entrance().getZ() >> 4), 2);
            return new RemoteWork("港口验收", true, List.of(), required);
        }
        var hall = city.townHallPos();
        var choices = CityFrontier.candidates(chunks, CityData.xzKey(hall.getX() >> 4, hall.getZ() >> 4),
                key -> city.registry.owner(CityData.xOf(key), CityData.zOf(key)) != null
                && !chunks.contains(key), false);
        if (choices.isEmpty()) return null;
        var batch = new ArrayList<Long>();
        for (int n = 0; n < Math.min(16, choices.size()); n++) batch.add(choices.get(Math.floorMod(remoteCursor++, choices.size())));
        return new RemoteWork("港口勘测", true, List.copyOf(batch), List.of());
    }

    static List<Long> neighborhood(long key, int radius) {
        var result = new ArrayList<Long>();
        for (int z = -radius; z <= radius; z++) for (int x = -radius; x <= radius; x++)
            result.add(CityData.xzKey(CityData.xOf(key) + x, CityData.zOf(key) + z));
        return List.copyOf(result);
    }

    public boolean hasActiveConstruction() { return buildId >= 0; }
    boolean constructionMatches(int id) { return buildId == id; }
    boolean activeGradingOverlaps(citysim.SpatialIndex.Rect corridor) {
        var plot = parcels.get(buildId);
        if (plot == null || terrainPlan == null) return false;
        return corridor.intersects(new citysim.SpatialIndex.Rect(plot.x() - CityTerrain.RADIUS, plot.z() - CityTerrain.RADIUS,
                plot.width() + CityTerrain.RADIUS * 2, plot.depth() + CityTerrain.RADIUS * 2));
    }
    CityPort.Site portSite() { return portSite; }
    boolean portOperating(CityData city) {
        return portSite != null && city.harness().city.buildings.stream().anyMatch(b -> b.kind == BuildingKind.PORT
                && b.state == BuildingEntry.State.ACTIVE && city.harness().city.portActive());
    }

    public int chunkCount() { return chunks.size(); }
    List<BlockPos> roadPoints(long chunk) { return roads.getOrDefault(chunk, List.of()); }
    Set<Long> roadChunks() { return Collections.unmodifiableSet(roads.keySet()); }
    /** A stable token for the latest logical building demand; roads extend once per new building. */
    long roadDemand(CityData city) {
        if (!city.isFounded()) return -1;
        var ledger = city.harness().city;
        return ledger.buildings.isEmpty() ? -1 : ledger.nextBuildingId - 1L;
    }
    List<BlockPos> mapRoads() { return roads.values().stream().flatMap(List::stream).toList(); }
    List<BlockPos> mapRoads(int chunkX, int chunkZ, int width, int depth) {
        long maxX = (long) chunkX + width;
        long maxZ = (long) chunkZ + depth;
        return roads.entrySet().stream().filter(entry -> {
            int x = CityData.xOf(entry.getKey()), z = CityData.zOf(entry.getKey());
            return x >= chunkX && x < maxX && z >= chunkZ && z < maxZ;
        }).flatMap(entry -> entry.getValue().stream()).toList();
    }
    Map<Integer, CityPlot> mapPlots() { return Collections.unmodifiableMap(parcels); }
    boolean hasParcel(int id) { return parcels.containsKey(id); }
    BlockPos mapQuarry() { return quarry; }
    long mapForest() { return forestChunk; }
    public boolean forestScanComplete() { return forestIndex >= FOREST_OFFSETS.size(); }
    public String siteStatus() { return reason; }
    public String portStatus() { return portReason; }
    public int buildCursor() {
        return terrainPlan != null && terrainPlan.structure() != null
                ? Math.max(0, cursor - terrainPlan.terrain().edits().size()) : cursor;
    }
    public int roadCursor() { return roadCursor; }
    public int roadLength() { return accessRoad.size(); }
    private static final int MAX_SITE_GRADE = 6;
    private static final List<int[]> FOREST_OFFSETS=offsets(16);
    private static List<int[]> offsets(int radius) {
        List<int[]> result=new ArrayList<>();
        for(int x=-radius;x<=radius;x++) for(int z=-radius;z<=radius;z++)
            if(x*x+z*z<=radius*radius) result.add(new int[]{x,z});
        result.sort(Comparator.comparingInt(d->d[0]*d[0]+d[1]*d[1]));
        return result;
    }

    public void tickResources(ServerWorld world, CityData city) {
        if (!city.isFounded() || city.harness().city.population <= 0) return;
        var ledger=city.harness().city;
        var hall=city.townHallPos();
        if(ledger.forestAvailable&&!woodTypeSampled){
            var biome=world.getGeneratorStoredBiome(CityData.xOf(forestChunk)*4+2,Math.floorDiv(hall.getY(),4),CityData.zOf(forestChunk)*4+2);
            ledger.economy.woods=citysim.ProductionRecipe.woods(biome.getKey().map(k->k.getValue().getPath()).orElse("forest"));
            woodTypeSampled=true;
        }
        for(int n=0;n<16 && !ledger.forestAvailable && forestIndex<FOREST_OFFSETS.size();n++) {
            int[] off=FOREST_OFFSETS.get(forestIndex++);
            int cx=(hall.getX()>>4)+off[0],cz=(hall.getZ()>>4)+off[1];
            var biome=world.getGeneratorStoredBiome(cx*4+2,Math.floorDiv(hall.getY(),4),cz*4+2);
            if(biome.isIn(net.minecraft.registry.tag.BiomeTags.IS_FOREST) ||
                    biome.isIn(net.minecraft.registry.tag.BiomeTags.IS_TAIGA) ||
                    biome.isIn(net.minecraft.registry.tag.BiomeTags.IS_JUNGLE) || biome.getKey().map(k->
                            java.util.Set.of("savanna","savanna_plateau","windswept_savanna","mangrove_swamp","cherry_grove").contains(k.getValue().getPath())).orElse(false)) {
                ledger.forestAvailable=true; forestChunk=CityData.xzKey(cx,cz);
                ledger.economy.woods=citysim.ProductionRecipe.woods(biome.getKey().map(k->k.getValue().getPath()).orElse("forest"));
                woodTypeSampled=true;
            }
        }
        if(quarry==null && ledger.timber >= CityLedger.QUARRY_TIMBER) {
            int x=(hall.getX()>>4)*16,z=(hall.getZ()>>4)*16;
            for(int i=0;i<256;i++) {
                BlockPos p=new BlockPos(x+i%16,hall.getY(),z+i/16);
                if(hallReserved(p,city) || occupied(p,city) || portSite != null && portSite.plot().contains(p)) continue;
                if (!CityBlueprint.cells("quarry").isEmpty()) throw new IllegalStateException("Expected an empty quarry blueprint");
                if (!city.registry.spaces().quarryAvailable(city, p)) continue;
                quarry = p;
                city.registry.spaces().quarry(city, quarry);
                ledger.quarryLocated = true;
                break;
            }
        }
        city.markDirty();
    }

    private void build(ServerWorld world, CityData city, int budget) {
        if (!world.isChunkLoaded(origin)) {
            reason = "施工暂停：等待区块加载";
            return;
        }
        if (terrainPlan != null) {
            for (long key : terrainPlan.chunks()) {
                if (!world.getChunkManager().isChunkLoaded(CityData.xOf(key), CityData.zOf(key))) {
                    reason = "施工暂停：等待地基和过渡带区块加载";
                    return;
                }
            }
        }
        if (city.registry.owner(origin) != city) {
            reason = "施工暂停：等待领地连通";
            return;
        }
        if (terrainPlan != null && cursor == 0 && roadCursor == 0
                && !canApply(world, city, terrainPlan.terrain().edits(), 0, terrainPlan.terrain().edits().size(), true)) return;
        if (!accessRoad.isEmpty()) {
            BlockPos trunk = accessRoad.get(0);
            if (!CityRoads.hallEntrance(trunk, city.townHallPos()) && !reachableRoads(city).contains(trunk)) {
                reason = "施工暂停 · 干路已断开";
                return;
            }
            for (int i = 0; i < accessRoad.size(); i++) {
                BlockPos floor = accessRoad.get(i);
                if (CityRoads.fillDepth(world, city, floor) < 0) {
                    reason = "施工暂停 · 道路未加载或被阻挡";
                    return;
                }
                // Repair an interrupted stretch when its ground is still safe to pave.
                if (i < roadCursor && (!world.getBlockState(floor).isOf(Blocks.DIRT_PATH)
                        || CitySurface.naturalLeaves(world.getBlockState(floor.up()))
                        || CitySurface.naturalLeaves(world.getBlockState(floor.up(2))))) roadCursor = i;
            }
            reason = "铺设入口道路";
            while (roadCursor < accessRoad.size() && budget > 0 && System.nanoTime() < writeDeadline) {
                BlockPos floor = accessRoad.get(roadCursor);
                int depth = CityRoads.fillDepth(world, city, floor);
                if (depth < 0) return;
                int roadCost = world.getBlockState(floor).isOf(Blocks.DIRT_PATH) ? 0 : depth + 1;
                boolean firstLeaf = CitySurface.naturalLeaves(world.getBlockState(floor.up()));
                boolean secondLeaf = CitySurface.naturalLeaves(world.getBlockState(floor.up(2)));
                if (budget < roadCost + (firstLeaf ? 1 : 0) + (secondLeaf ? 1 : 0)) return;
                for (int y = 1; y <= 2; y++) {
                    if (!(y == 1 ? firstLeaf : secondLeaf)) continue;
                    if (!world.setBlockState(floor.up(y), Blocks.AIR.getDefaultState(), net.minecraft.block.Block.NOTIFY_LISTENERS)) return;
                    budget--;
                }
                if (!world.getBlockState(floor).isOf(Blocks.DIRT_PATH)) {
                    for (int y = depth - 1; y > 0; y--) {
                        if (!world.setBlockState(floor.down(y), Blocks.DIRT.getDefaultState(), net.minecraft.block.Block.NOTIFY_LISTENERS)) return;
                        budget--;
                    }
                    if (!world.setBlockState(floor, Blocks.DIRT_PATH.getDefaultState(), net.minecraft.block.Block.NOTIFY_ALL)) return;
                    budget--;
                }
                rememberRoad(city, floor);
                roadCursor++;
            }
            if (roadCursor < accessRoad.size() || budget == 0) return;
        }
        var design = CityBlueprint.design(buildBlueprint, rotation);
        var blueprint = design.cells();
        reason = "施工 · " + buildBlueprint;
        if (terrainPlan != null) {
            if (!buildFromPlan(world, city, budget)) return;
        } else {
            // Fill only the gap above the existing ground surface.
            var chunk = world.getChunkManager().getWorldChunk(origin.getX() >> 4, origin.getZ() >> 4);
            if (chunk == null) return;
            while (foundationColumn < 256 && budget >= MAX_SITE_GRADE && System.nanoTime() < writeDeadline) {
                int x = foundationColumn % 16, z = foundationColumn / 16;
                int groundY = chunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                int start = Math.max(-MAX_SITE_GRADE, groundY + 1 - origin.getY());
                for (int y = start; y < 0; y++) {
                    BlockPos p=origin.add(x,y,z);
                    if(CityBlueprint.replaceable(world.getBlockState(p))) {
                        if(!world.setBlockState(p,Blocks.DIRT.getDefaultState(),net.minecraft.block.Block.NOTIFY_LISTENERS)) return;
                        budget--;
                    }
                }
                foundationColumn++;
            }
            for(;foundationColumn == 256 && budget>0 && cursor<blueprint.size() && System.nanoTime() < writeDeadline;budget--) {
                var part=blueprint.get(cursor);
                var target=origin.add(part.offset());
                var existing=world.getBlockState(target);
                if(!existing.equals(part.state())) {
                    if(!CityBlueprint.replaceable(existing)) {reason="施工暂停：现场有改建"; return;}
                    if(!world.setBlockState(target,part.state(),net.minecraft.block.Block.NOTIFY_LISTENERS | net.minecraft.block.Block.FORCE_STATE)) return;
                }
                cursor++;
            }
            if (cursor < blueprint.size()) {
                city.markDirty();
                return;
            }
        }
        {
            if (snapshotReady) CityBuildingHistory.get(world).save(city.id, buildId, terrainPlan.structure());
            var foot=blueprint.stream().filter(c->c.state().getBlock() instanceof net.minecraft.block.BedBlock &&
                        c.state().get(net.minecraft.block.BedBlock.PART)==net.minecraft.block.enums.BedPart.FOOT).findFirst();
            city.setBuildingAnchor(buildId,foot.isPresent()?origin.add(foot.get().offset()):origin.up(design.floorY()));
            CityPlot parcel = parcels.get(buildId);
            if (foot.isPresent() && parcel != null) pendingSurveys.addAll(parcel.chunkKeys());
            reason = "建筑已落成";
            var developmentSite = development.site(buildId);
            if (developmentSite == null) city.registry.spaces().approach(city, buildId, List.of());
            else development.update(developmentSite, "DELIVERED", developmentSite.cut(), developmentSite.fill(), reason);
            origin = null;
            buildId = -1;
            cursor = roadCursor = 0;
            accessRoad = List.of();
            terrainPlan = null;
            snapshotReady = false;
            rotation = BlockRotation.NONE;
        }
        city.markDirty();
    }

    private boolean buildFromPlan(ServerWorld world, CityData city, int budget) {
        var terrain = terrainPlan.terrain().edits();
        var structure = terrainPlan.structure();
        if (cursor < terrain.size()) {
            if (structure != null) reason = "整理地基与过渡带";
            var site = development.site(buildId);
            if (site != null && !site.state().equals("GRADING"))
                development.update(site, "GRADING", site.cut(), site.fill(), reason);
            if (!applySlice(world, city, terrain, 0, budget)) return false;
            // The following slice opens the structure stage after all grading writes are finished.
            return structure == null;
        }
        if (structure == null) return true;
        if (!snapshotReady) {
            // Reserve the verified post-grading states before writing any blueprint blocks.
            if (!canApply(world, city, structure.edits(), 0, structure.edits().size(), false)) return false;
            snapshotReady = true;
            var site = development.site(buildId);
            if (site != null) development.update(site, "BUILDING", site.cut(), site.fill(), "地基通过验收 · 开始建筑");
            city.markDirty();
        }
        return applySlice(world, city, structure.edits(), terrain.size(), budget);
    }

    private boolean applySlice(ServerWorld world, CityData city, List<CityBlockChanges.Change> edits, int offset, int budget) {
        int end = Math.min(edits.size(), cursor - offset + budget);
        if (!canApply(world, city, edits, cursor - offset, end, true)) return false;
        for (; cursor - offset < end; cursor++) {
            if ((cursor & 15) == 0 && System.nanoTime() >= writeDeadline) {
                city.markDirty();
                return false;
            }
            var edit = edits.get(cursor - offset);
            if (world.getBlockState(edit.pos()).equals(edit.after())) continue;
            if (!world.setBlockState(edit.pos(), edit.after(),
                    net.minecraft.block.Block.NOTIFY_LISTENERS | net.minecraft.block.Block.FORCE_STATE)) return false;
        }
        city.markDirty();
        return cursor - offset == edits.size();
    }

    private boolean canApply(ServerWorld world, CityData city, List<CityBlockChanges.Change> edits,
                             int start, int end, boolean allowAlreadyApplied) {
        for (int i = start; i < end; i++) {
            var edit = edits.get(i);
            var current = world.getBlockState(edit.pos());
            boolean expected = current.equals(edit.before()) || (allowAlreadyApplied && current.equals(edit.after()));
            if (city.registry.owner(edit.pos()) != city || !expected || development.site(buildId) != null && protectedGround(city, edit.pos())) {
                reason = "施工暂停：地形或方块与勘测时不同";
                return false;
            }
        }
        return true;
    }

    public boolean queueDemolition(ServerWorld world, CityData city, int buildingId) {
        var entry=city.harness().city.buildings.stream().filter(b->b.id==buildingId&&b.state!=BuildingEntry.State.RUIN).findFirst().orElse(null);
        if(entry!=null&&citysim.BuildingDefinitions.blueprint(entry)==null&&!parcels.containsKey(buildingId)) {
            if(entry.kind==BuildingKind.WAREHOUSE&&city.buildingAnchor(buildingId)!=null) {
                var pos=city.buildingAnchor(buildingId);
                if(world.getChunkManager().getWorldChunk(pos.getX()>>4,pos.getZ()>>4)!=null&&world.getBlockState(pos).isOf(com.livingcity.block.LivingCityBlocks.WAREHOUSE))world.breakBlock(pos,true);
                else city.warehouse.breakCore(city,pos);
            } else {entry.state=BuildingEntry.State.RUIN;city.harness().city.economy.resize(city.harness().city,buildingId);}
            if(city.harness().city.activeProject!=null&&city.harness().city.activeProject.targetId==buildingId)city.harness().city.activeProject=null;
            city.markDirty();return true;
        }
        var site = development.site(buildingId);
        if (site != null && site.id() != buildId && city.buildingAnchor(buildingId) == null && entry != null) {
            releaseDevelopment(city, site);
            entry.state = BuildingEntry.State.RUIN;
            city.harness().city.economy.resize(city.harness().city, buildingId);
            city.markDirty();
            return true;
        }
        if (demolitions.containsKey(buildingId)) return true;
        if (city.buildingAnchor(buildingId) == null || !parcels.containsKey(buildingId)) return false;
        var snapshot = CityBuildingHistory.get(world).snapshot(city.id, buildingId);
        if (snapshot == null) return false;
        demolitions.put(buildingId, new CityDemolition(snapshot));
        city.markDirty();
        return true;
    }

    public boolean tickDemolition(ServerWorld world, CityData city, int budget) {
        var jobs = demolitions.entrySet().iterator();
        while (jobs.hasNext()) {
            var entry = jobs.next();
            int id = entry.getKey();
            CityPlot plot = parcels.get(id);
            if (plot == null || city.buildingAnchor(id) == null) {
                jobs.remove();
                city.markDirty();
                continue;
            }
            if (plot.chunkKeys().stream().anyMatch(key -> !world.getChunkManager()
                    .isChunkLoaded(CityData.xOf(key), CityData.zOf(key)))) continue;
            var job = entry.getValue();
            reason = "拆除建筑 #" + id;
            if (job.tick(world, city, plot, budget)) {
                jobs.remove();
                finishDemolition(world, city, id, plot, job.preserved());
            }
            return true;
        }
        if (!demolitions.isEmpty()) reason = "拆除暂停 · 等待建筑区块加载";
        return false;
    }

    private void finishDemolition(ServerWorld world, CityData city, int id, CityPlot plot, int preserved) {
        var ledger = city.harness().city;
        if (ledger.buildings.stream().anyMatch(b -> b.id == id && b.kind == BuildingKind.PORT)) {
            portSite = null;
            city.registry.spaces().port(city, null, false);
            ledger.portLocated = false;
            ledger.portWork = 0;
        }
        ledger.buildings.removeIf(building -> building.id == id);
        ledger.economy.resize(ledger,id);
        city.removeBuildingAnchor(id);
        parcels.remove(id);
        city.registry.spaces().parcel(city, id, null);
        for (long key : plot.chunkKeys()) {
            parcelIndex.computeIfPresent(key, (ignored, ids) -> {
                ids.remove(Integer.valueOf(id));
                return ids.isEmpty() ? null : ids;
            });
            pendingSurveys.add(key);
        }
        entrances.remove(id);
        development.remove(id);
        city.registry.spaces().approach(city, id, List.of());
        CityBuildingHistory.get(world).remove(city.id, id);
        reason = "已拆除建筑 #" + id + (preserved == 0 ? "" : " · 跳过 " + preserved + " 处改动");
        ledger.chronicle.log(ledger.dayCount, reason);
        city.markDirty();
    }

    private Iterator<Long> survey = Collections.emptyIterator();
    private int surveyedSize;
    private int surveyTurns;
    private final Set<Long> pendingSurveys = new LinkedHashSet<>();
    private final Set<Integer> legacyBedCandidates=new HashSet<>();

    void noteLegacyHousing(CityData city) {
        for(var entry:city.harness().city.buildings)
            if(entry.kind==citysim.BuildingKind.HOUSE && city.buildingAnchor(entry.id)!=null)
                legacyBedCandidates.add(entry.id);
    }

    public void requestSurvey(int x,int z) {
        long key=CityData.xzKey(x,z);
        if(chunks.contains(key)) pendingSurveys.add(key);
    }
    public boolean surveyPending() { return !pendingSurveys.isEmpty(); }

    public boolean occupied(BlockPos p, CityData city) {
        if (city.anchors().stream().anyMatch(a -> a.getX()==p.getX() && a.getZ()==p.getZ())) return true;
        return reservedGround(p);
    }

    private boolean reservedGround(BlockPos p) {
        if (quarry != null && p.getX() == quarry.getX() && p.getZ() == quarry.getZ()) return true;
        return parcelIndex.getOrDefault(CityData.xzKey(p.getX() >> 4, p.getZ() >> 4), List.of())
                .stream().anyMatch(id -> parcels.get(id).contains(p));
    }

    public boolean hallReserved(BlockPos p, CityData city) {
        BlockPos hall=city.townHallPos();
        return hall!=null && Math.abs(hall.getX()-p.getX())<=1 && Math.abs(hall.getZ()-p.getZ())<=1;
    }

    public void trackBeds(long chunk,int id) { bedGroups.put(chunk,id); }

    public boolean hasPlotInChunk(int cx, int cz) {
        return parcelIndex.containsKey(CityData.xzKey(cx, cz));
    }

    private void addParcel(int id, CityPlot parcel) {
        parcels.put(id, parcel);
        for (long key : parcel.chunkKeys()) parcelIndex.computeIfAbsent(key, ignored -> new ArrayList<>()).add(id);
    }

    boolean overlapsParcel(CityPlot footprint, List<Long> plotChunks) {
        for (long key : plotChunks) {
            for (int id : parcelIndex.getOrDefault(key, List.of())) {
                if (footprint.intersects(parcels.get(id))) return true;
            }
        }
        return false;
    }

    private void surveyHousingPlot(ServerWorld world, BuildingEntry home, CityPlot plot) {
        if(home.level>1)return; // Old physical beds cannot overwrite an upgraded ledger building.
        int beds = 0;
        for (long key : plot.chunkKeys()) {
            int cx = CityData.xOf(key), cz = CityData.zOf(key);
            var chunk = world.getChunkManager().getWorldChunk(cx, cz);
            if (chunk == null) return; // Do not replace the saved count with a partial survey.
            for (int x = Math.max(plot.x(), cx << 4); x <= Math.min(plot.maxX(), (cx << 4) + 15); x++) {
                for (int z = Math.max(plot.z(), cz << 4); z <= Math.min(plot.maxZ(), (cz << 4) + 15); z++) {
                    int y = chunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
                    for (int h = y; h >= Math.max(world.getBottomY(), y - 12); h--) {
                        var state = chunk.getBlockState(new BlockPos(x, h, z));
                        if (state.getBlock() instanceof net.minecraft.block.BedBlock
                                && state.get(net.minecraft.block.BedBlock.PART) == net.minecraft.block.enums.BedPart.FOOT) beds++;
                    }
                }
            }
        }
        home.bedCount = beds;
    }

    public void surveyNext(ServerWorld world, CityData city) {
        if (chunks.isEmpty()) return;
        long key;
        if (!pendingSurveys.isEmpty()) {
            var pending=pendingSurveys.iterator(); key=pending.next(); pending.remove();
        } else {
            if (++surveyTurns % 10 != 0) return;
            if (!survey.hasNext() || surveyedSize!=chunks.size()) {
                survey = chunks.iterator();
                surveyedSize = chunks.size();
            }
            key=survey.next();
        }
        int cx=CityData.xOf(key), cz=CityData.zOf(key);
        if (!world.getChunkManager().isChunkLoaded(cx,cz)) return;
        var chunk=world.getChunk(cx,cz);
        List<BlockPos> paths=new ArrayList<>();
        Integer housing=bedGroups.get(key);
        if (parcels.containsKey(housing == null ? -1 : housing)) housing = null;
        // Legacy takeover stored the first bed as anchor. Preserve manual bed counts unless
        // both the anchor and the sampled capacity corroborate a legacy housing group.
        var candidates=legacyBedCandidates.stream().filter(id->{
            BlockPos p=city.buildingAnchor(id);
            return p!=null && (p.getX()>>4)==cx && (p.getZ()>>4)==cz;
        }).toList();
        int beds=0;
        for (int x=0;x<16;x++) for(int z=0;z<16;z++) {
            int y=chunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES,x,z);
            BlockPos p=new BlockPos(cx*16+x,y,cz*16+z);
            if (chunk.getBlockState(p).isOf(Blocks.DIRT_PATH)) paths.add(p);
            if(housing!=null || !candidates.isEmpty()) for(int h=y;h>=Math.max(world.getBottomY(),y-12);h--) {
                var s=chunk.getBlockState(p.withY(h));
                if(s.getBlock() instanceof net.minecraft.block.BedBlock &&
                        s.get(net.minecraft.block.BedBlock.PART)==net.minecraft.block.enums.BedPart.FOOT) beds++;
            }
        }
        final int verifiedBeds=beds;
        for(int id:candidates) {
            var anchor=city.buildingAnchor(id);
            if(candidates.size()==1 && chunk.getBlockState(anchor).getBlock() instanceof net.minecraft.block.BedBlock
                    && city.harness().city.buildings.stream().anyMatch(b->b.id==id && b.bedCount==verifiedBeds)) {
                trackBeds(key,id);
            }
            legacyBedCandidates.remove(id);
        }
        // Grid-materialised pavement is authoritative in the road graph. Never import
        // it again as a legacy player path (the test alley surface may use dirt path).
        var gridRedlines = city.registry.gridPlanning().builtRedlines(city.id,
                new citysim.SpatialIndex.Rect(cx * 16, cz * 16, 16, 16));
        if (!gridRedlines.isEmpty()) paths.removeIf(p -> gridRedlines.stream()
                .anyMatch(redline -> redline.contains(p.getX(), p.getZ())));
        List<BlockPos> previous = paths.isEmpty() ? roads.remove(key) : roads.put(key, paths);
        if (!Objects.equals(previous, paths.isEmpty() ? null : paths)) {
            connectedRoads = null;
            city.registry.spaces().roadChunk(city, key, paths);
            city.registry.roadNetwork().roadChanged(city, key);
        }
        if(housing!=null) for(var b:city.harness().city.buildings) if(b.id==housing) { if(b.level==1)b.bedCount=beds; break; }
        var homes = parcelIndex.get(key);
        if (homes != null) {
            for (var home : city.harness().city.buildings) {
                if (home.kind == BuildingKind.HOUSE && homes.contains(home.id) && city.buildingAnchor(home.id) != null) {
                    surveyHousingPlot(world, home, parcels.get(home.id));
                }
            }
        }
        city.markDirty();
    }

    public boolean hasRoads() {return !roads.isEmpty();}
    public List<BlockPos> visibleRoads(ServerWorld world) {
        List<BlockPos> result = new ArrayList<>();
        for(var entry:roads.entrySet()) {
            int x=CityData.xOf(entry.getKey()), z=CityData.zOf(entry.getKey());
            if (!world.getChunkManager().isChunkLoaded(x,z) || world.getPlayers().stream().noneMatch(player ->
                    Math.abs(player.getX()-(x*16.0+8))<=105 && Math.abs(player.getZ()-(z*16.0+8))<=105)) continue;
            for(BlockPos ground:entry.getValue()) {
                BlockPos feet=ground.up();
                if(world.getClosestPlayer(feet.getX()+0.5,feet.getY(),feet.getZ()+0.5,96,false)!=null
                        && world.getBlockState(ground).isOf(Blocks.DIRT_PATH) && safe(world,feet)) result.add(feet);
            }
        }
        return result;
    }

    public static boolean safe(ServerWorld world,BlockPos feet) {
        return world.isChunkLoaded(feet) && world.getBlockState(feet).isAir() && world.getBlockState(feet.up()).isAir()
                && !world.getBlockState(feet.down()).getCollisionShape(world,feet.down()).isEmpty()
                && world.getFluidState(feet.down()).isEmpty();
    }

    private Set<BlockPos> reachableRoads(CityData city) {
        if (connectedRoads == null || !city.townHallPos().equals(connectedHall)) {
            connectedHall = city.townHallPos();
            connectedRoads = CityRoads.connected(roads.values(), connectedHall);
        }
        return connectedRoads;
    }

    private void rememberRoad(CityData city, BlockPos block) {
        long key = CityData.xzKey(block.getX() >> 4, block.getZ() >> 4);
        List<BlockPos> roadChunk = roads.getOrDefault(key, List.of());
        if (roadChunk.contains(block)) return;
        List<BlockPos> updated = new ArrayList<>(roadChunk);
        updated.add(block);
        roads.put(key, updated);
        city.registry.spaces().roadChunk(city, key, updated);
        city.registry.roadNetwork().roadChanged(city, key);
        connectedRoads = null;
    }

    /** Reuse known land, then score only the four-connected perimeter. Roads are a prerequisite. */
    public void tickSites(ServerWorld world, CityData city, int budget) {
        tickResources(world, city);
        tickSites(world, city, budget, Long.MAX_VALUE);
    }

    public void tickPlanning(ServerWorld world, CityData city, long deadline) {
        writeDeadline = deadline;
        if (!city.isFounded() || !demolitions.isEmpty()) return;
        if (buildId >= 0 || portSite != null || (planningVisits++ & 1) == 0) surveyPort(world, city);
        if (buildId < 0) tickSites(world, city, 0, deadline);
    }

    public void tickSites(ServerWorld world, CityData city, int budget, long deadline) {
        writeDeadline = deadline;
        if (!city.isFounded()) return;
        if (buildId >= 0) {
            build(world, city, budget);
            return;
        }
        if (preparePort(world, city, budget)) return;
        var site = development.readyToMaterialize(world.getTime());
        if (site == null) return;
        startDevelopment(world, city, site, budget);
    }

    private static long chunkKey(BlockPos position) {
        return CityData.xzKey(position.getX() >> 4, position.getZ() >> 4);
    }

    private static List<Long> developmentChunks(CityDevelopment.Site site) {
        var footprint = site.plot();
        int margin = CityTerrain.RADIUS;
        var area = new citysim.SpatialIndex.Rect(footprint.x() - margin, footprint.z() - margin,
                footprint.width() + margin * 2, footprint.depth() + margin * 2);
        var required = new LinkedHashSet<Long>();
        for (int z = area.z() >> 4; z <= area.maxZ() >> 4; z++)
            for (int x = area.x() >> 4; x <= area.maxX() >> 4; x++) required.add(CityData.xzKey(x, z));
        required.add(chunkKey(site.approach()));
        required.add(chunkKey(site.streetEdge()));
        return List.copyOf(required);
    }

    /** Validates territory and reserves the footprint and approach before making either visible. */
    boolean reserveDevelopment(CityData city, int id, CityPlot plot, BlockPos entrance, BlockPos streetEdge) {
        if (parcels.containsKey(id) || overlapsParcel(plot, plot.chunkKeys())) return false;
        var added = developmentClaims(city, plot, entrance, streetEdge);
        if (added == null) return false;
        var spaces = city.registry.spaces();
        var held = spaces.reserveConstruction(city, id, plot, List.of(entrance));
        if (held == null || !spaces.commitConstruction(held, city, id)) return false;
        city.registry.addDevelopmentCells(city, added);
        addParcel(id, plot);
        city.markDirty();
        return true;
    }

    /** Used by existing fixed-footprint callers whose approach needs no separate road-edge claim. */
    boolean reserveDevelopment(CityData city, int id, CityPlot plot, BlockPos entrance) {
        return reserveDevelopment(city, id, plot, entrance, entrance);
    }

    private List<Long> developmentClaims(CityData city, CityPlot plot, BlockPos entrance, BlockPos streetEdge) {
        var added = new LinkedHashSet<Long>(plot.chunkKeys());
        added.add(chunkKey(entrance));
        added.add(chunkKey(streetEdge));
        added.removeAll(chunks);
        if (added.isEmpty()) return List.of();
        var rules = city.registry.rules();
        if (!rules.unlimited() && chunks.size() + added.size() > rules.territory()) return null;
        for (long key : added) {
            if (city.registry.owner(CityData.xOf(key), CityData.zOf(key)) != null
                    || city.registry.nations().reserves(key)) return null;
        }
        // Only consider the requested chunks. Find a connected commit order without scanning territory.
        var connected = new LinkedHashSet<Long>();
        while (!added.isEmpty()) {
            var next = added.stream().filter(key -> CityFrontier.adjoining(chunks, key) > 0
                    || CityFrontier.adjoining(connected, key) > 0).findFirst();
            if (next.isEmpty()) return null;
            connected.add(next.get());
            added.remove(next.get());
        }
        return List.copyOf(connected);
    }

    boolean cancelUnstartedDevelopment(CityData city, int id, long tick) {
        var site = development.site(id);
        if (site == null || constructionMatches(id) || city.buildingAnchor(id) != null) return false;
        releaseDevelopment(city, site);
        development.reject(site, tick, "地块预约已释放 · 账本建筑等待重新选址");
        return true;
    }

    /** Drops the undelivered land of a cancelled site; the caller owns ledger and block cleanup. */
    void releaseDevelopment(CityData city, CityDevelopment.Site site) {
        int id = site.id();
        city.registry.spaces().parcel(city, id, null);
        city.registry.spaces().approach(city, id, List.of());
        parcels.remove(id);
        for (long key : site.plot().chunkKeys()) parcelIndex.computeIfPresent(key, (ignored, ids) -> {
            ids.remove(Integer.valueOf(id));
            return ids.isEmpty() ? null : ids;
        });
        development.remove(id);
        city.markDirty();
    }

    private static boolean protectedGround(CityData city, BlockPos pos) {
        var square = new citysim.SpatialIndex.Rect(pos.getX(), pos.getZ(), 1, 1);
        return city.registry.spaces().index().query(square).stream()
                .anyMatch(hit -> hit.claim().role() == citysim.SpatialIndex.Role.PLAYER_PROTECTED);
    }

    private static boolean developmentTerritoryReady(CityData city, CityDevelopment.Site site) {
        return site.plot().chunkKeys().stream().allMatch(city.land.chunks::contains)
                && city.registry.owner(site.approach()) == city && city.registry.owner(site.streetEdge()) == city;
    }

    /** Physical site validation. The logical position never moves; a failed check only blocks this site. */
    private void startDevelopment(ServerWorld world, CityData city, CityDevelopment.Site site, int budget) {
        long tick = world.getTime();
        var plot = site.plot();
        if (!developmentTerritoryReady(city, site)) {
            // Admission happens at logical planning time; missing chunks here come from a
            // reload or a concurrent removal, so the site waits for its next retry instead of
            // releasing land or re-running the claim path from the presentation layer.
            development.siteBlocked(site, "地块或入口不在可施工领地内");
            city.markDirty();
            reason = development.site(site.id()).reason();
            return;
        }
        if (developmentChunks(site).stream().anyMatch(k -> world.getChunkManager()
                .getWorldChunk(CityData.xOf(k), CityData.zOf(k)) == null)) {
            development.postpone(site, tick, "地块待整备 · 等待预定区块加载");
            city.markDirty();
            reason = development.site(site.id()).reason();
            return;
        }
        if (!CityBlueprint.canMaterialize(site.blueprint())) {
            development.postpone(site, tick, "等待建筑素材");
            city.markDirty();
            return;
        }
        var design = CityBlueprint.design(site.blueprint(), site.rotation());
        if (design.width() != plot.width() || design.depth() != plot.depth()) {
            development.siteBlocked(site, "建筑素材尺寸与预约地块不符");
            city.markDirty();
            return;
        }
        var approach = standingSurface(world, site.approach());
        var street = standingSurface(world, site.streetEdge());
        if (approach == null || street == null || Math.abs(approach.getY() - site.grade()) > 1
                || Math.abs(approach.getY() - street.getY()) > 1 || Math.abs(street.getY() - site.grade()) > 1
                || protectedGround(city, approach) || protectedGround(city, street)) {
            // Keep the authoritative location and expense at any chunk state; the controller
            // persists the block and removes the site from the materialization queue until it
            // is cancelled. The presentation layer never releases land directly.
            development.siteBlocked(site, "入口地形与道路设计高程不符");
            city.markDirty();
            reason = development.site(site.id()).reason();
            return;
        }
        int margin = CityTerrain.RADIUS;
        var redlines = city.registry.spaces().gridRedlines(new citysim.SpatialIndex.Rect(plot.x() - margin,
                plot.z() - margin, plot.width() + margin * 2, plot.depth() + margin * 2));
        var survey = CityTerrain.survey(world, plot, pos -> city.registry.owner(pos) == city
                && world.getWorldBorder().contains(pos) && !hallReserved(pos, city)
                && !protectedGround(city, pos) && (plot.contains(pos) || !reservedGround(pos))
                && redlines.stream().noneMatch(redline -> redline.contains(pos.getX(), pos.getZ())));
        survey = CityTerrain.atGrade(survey, site.grade(), development.policy().maximumGrade());
        var plan = survey == null ? null : CityTerrain.plan(world, survey, design, List.of(approach));
        if (plan == null) {
            development.siteBlocked(site, "固定地块现场验收失败 · 保护方块、挖填或地基高差");
            city.markDirty();
            reason = development.site(site.id()).reason();
            return;
        }

        int cut = 0, fill = 0;
        for (int dz = 0; dz < plot.depth(); dz++) for (int dx = 0; dx < plot.width(); dx++) {
            int i = (dz + margin) * survey.area().width() + dx + margin;
            int difference = site.grade() - survey.heights()[i];
            cut += Math.max(0, -difference);
            fill += Math.max(0, difference);
        }
        buildId = site.id();
        buildBlueprint = site.blueprint();
        origin = design.originAtFloor(survey.floorOrigin());
        rotation = site.rotation();
        accessRoad = List.of();
        terrainPlan = plan;
        snapshotReady = false;
        cursor = roadCursor = foundationColumn = 0;
        entrances.put(buildId, approach);
        development.update(site, "TERRAIN_VALIDATED", cut, fill, "实体地块获准整备");
        city.markDirty();
        if (budget > 0) build(world, city, budget);
    }

    private static BlockPos standingSurface(ServerWorld world, BlockPos estimate) {
        var chunk = world.getChunkManager().getWorldChunk(estimate.getX() >> 4, estimate.getZ() >> 4);
        if (chunk == null) return null;
        var column = CityRegistry.get(world.getServer()).groundPreparation().column(chunk, estimate.getX(), estimate.getZ());
        var surface = new BlockPos(estimate.getX(), column.groundY(), estimate.getZ());
        if (!CityTerrain.natural(world.getBlockState(surface)) && !world.getBlockState(surface).isOf(Blocks.DIRT_PATH)) return null;
        return CityBlueprint.replaceable(world.getBlockState(surface.up()))
                && CityBlueprint.replaceable(world.getBlockState(surface.up(2))) ? surface : null;
    }

    private void surveyPort(ServerWorld world, CityData city) {
        var ledger = city.harness().city;
        if (ledger.buildings.stream().anyMatch(b -> b.kind == BuildingKind.PORT)) {
            portReason = portOperating(city) ? "港口账本已运营" + (ledger.buildings.stream().anyMatch(b -> b.kind == BuildingKind.PORT && awaitingSync(city, b)) ? " · 等待实景同步" : " · 已同步") : "港口现场施工";
            return;
        }
        if (ledger.population < 8) { portReason = "人口不足 8，暂不建港"; return; }
        if (ledger.hardEvent != null && ledger.hardEvent.layer == citysim.LayerId.FOOD) {
            portReason = "口粮危机，港口让位"; return;
        }
        // Surveying the shore does not spend construction resources. It can happen
        // while housing is short; actual port funding waits for funded home orders.
        if (portSite == null) {
            var territory = chunks.stream().filter(key -> world.getChunkManager()
                    .getWorldChunk(CityData.xOf(key), CityData.zOf(key)) != null
                    && (remoteFocus.isEmpty() || remoteFocus.contains(key))).toList();
            portReason = territory.isEmpty() ? "等待临水领地加载"
                    : !city.registry.rules().unlimited() && chunks.size() >= city.registry.rules().territory()
                    ? "领地已达上限，寻找城内完整港址" : "寻找可接道路的空闲岸线";
            int plans = 0;
            for (int n = 0; n < 64 && plans < 2 && !territory.isEmpty() && System.nanoTime() < writeDeadline; n++) {
                int attempt = Math.floorMod(portSearchIndex++, territory.size() * CityPort.CANDIDATES_PER_CHUNK);
                var candidate = CityPort.candidate(world, city, territory.get(attempt / CityPort.CANDIDATES_PER_CHUNK),
                        attempt % CityPort.CANDIDATES_PER_CHUNK);
                if (candidate != null) plans++;
                if (candidate == null || !city.registry.spaces().buildingAvailable(city, ledger.nextBuildingId, candidate.plot())) continue;
                var attemptPlan = CityPort.inspect(world, city, candidate, reachableRoads(city));
                if (attemptPlan.plan() == null) { portReason = "上次勘测 · " + attemptPlan.reason(); continue; }
                portSite = candidate;
                city.registry.spaces().port(city, portSite, false);
                ledger.portLocated = ledger.totalBeds() + ledger.pendingBeds() >= ledger.population;
                ledger.chronicle.log(ledger.dayCount, "找到临水港址 · 预留港口产业工时");
                city.markDirty();
                break;
            }
        }
        if (portSite != null) ledger.portLocated = ledger.totalBeds() + ledger.pendingBeds() >= ledger.population;
        if (portSite != null) portReason = ledger.portActive() ? "港口已备料，等待现场排程"
                : ledger.totalBeds() + ledger.pendingBeds() < ledger.population ? "已找到港址，住宅备料优先"
                : String.format(java.util.Locale.ROOT, "港口备料 %.1f/12 工时 · 需 8 木材、4 石材", ledger.portWork);
    }

    private boolean preparePort(ServerWorld world, CityData city, int budget) {
        var ledger = city.harness().city;
        var entry = ledger.buildings.stream().filter(b -> b.kind == BuildingKind.PORT && awaitingSync(city, b)).findFirst().orElse(null);
        if (ledger.buildings.stream().anyMatch(b -> b.kind == BuildingKind.PORT) && entry == null) return false;
        if (portSite == null || !ledger.portActive()) return false;
        if (ledger.hardEvent != null && ledger.hardEvent.layer == citysim.LayerId.FOOD) return false;
        var planned = CityPort.plan(world, city, portSite, reachableRoads(city));
        int targetId = entry == null ? ledger.nextBuildingId : entry.id;
        var spaces = city.registry.spaces();
        var held = planned == null ? null : spaces.reserveConstruction(city, targetId, portSite.plot(), planned.road().path());
        boolean admitted = false;
        if (held != null) {
            if (city.registry.claimPlot(city, portSite.plot())) admitted = spaces.commitConstruction(held, city, targetId);
            else spaces.cancel(held.id());
        }
        if (!admitted) {
            // Failed visual validation must not revoke a funded, operating ledger port.
            portReason = "等待实景同步 · 港址现场未通过，稍后重试";
            city.markDirty();
            return false;
        }
        if (entry == null) entry = ledger.placeExisting(BuildingKind.PORT, 0);
        buildId = entry.id;
        buildBlueprint = "port";
        origin = portSite.origin();
        rotation = portSite.turn();
        accessRoad = planned.road().path();
        terrainPlan = planned.blocks();
        snapshotReady = false;
        cursor = roadCursor = foundationColumn = 0;
        addParcel(buildId, portSite.plot());
        spaces.port(city, portSite, true);
        entrances.put(buildId, planned.road().entrance());
        city.markDirty();
        build(world, city, budget);
        return true;
    }

    void restoreSpaces(CityData city, CitySpaces spaces) {
        for (long chunk : chunks) spaces.territory(city, chunk);
        spaces.hall(city);
        parcels.forEach((id, plot) -> spaces.parcel(city, id, plot));
        city.spaceAnchors().forEach((id, pos) -> spaces.buildingAnchor(city, id, pos));
        roads.forEach((chunk, points) -> spaces.roadChunk(city, chunk, points));
        spaces.quarry(city, quarry);
        if (buildId >= 0 && development.site(buildId) == null) spaces.approach(city, buildId, accessRoad);
        for (int id : parcels.keySet()) {
            var site = development.site(id);
            if (site != null) spaces.approach(city, id, List.of(site.approach()));
        }
        boolean materializedPort = portSite != null && city.harness().city.buildings.stream()
                .anyMatch(entry -> entry.kind == BuildingKind.PORT
                        && (parcels.containsKey(entry.id) || city.buildingAnchor(entry.id) != null));
        spaces.port(city, portSite, materializedPort);
    }

    void write(NbtCompound n) {
        development.write(n);
        if (portSite != null) n.put("portSite", portSite.write());
        n.putLongArray("chunks",chunks.stream().mapToLong(Long::longValue).toArray());
        n.putInt("forestIndex", forestIndex);
        n.putInt("remoteSearchCursor", remoteCursor);
        n.putLong("forestChunk", forestChunk);
        n.putBoolean("forestScanComplete", forestIndex >= FOREST_OFFSETS.size());
        if(quarry!=null) n.putLong("quarry",quarry.asLong());
        if (origin != null) {
            n.putLong("buildOrigin", origin.asLong());
            n.putString("blueprint", buildBlueprint);
            n.putInt("buildId", buildId);
            n.putInt("buildCursor", cursor);
            n.putInt("foundationColumn", foundationColumn);
            n.putInt("rotation", rotation.ordinal());
            n.putLongArray("accessRoad", accessRoad.stream().mapToLong(BlockPos::asLong).toArray());
            n.putInt("roadCursor", roadCursor);
            if (terrainPlan != null) n.put("terrainPlan", terrainPlan.write());
            if (snapshotReady) n.putBoolean("snapshotReady", true);
        }
        if (!demolitions.isEmpty()) {
            NbtCompound queued = new NbtCompound();
            demolitions.forEach((id, job) -> queued.put(id.toString(), job.snapshot.write()));
            n.put("demolitions", queued);
        }
        NbtCompound entries = new NbtCompound();
        entrances.forEach((id, pos) -> entries.putLong(id.toString(), pos.asLong()));
        n.put("entrances", entries);
        n.putString("siteStatus",reason);
        n.putBoolean("hallMissing",hallMissing);
        n.putIntArray("legacyBedCandidates",legacyBedCandidates.stream().mapToInt(Integer::intValue).toArray());
        NbtCompound r=new NbtCompound(), p=new NbtCompound(), b=new NbtCompound();
        roads.forEach((k,v)->r.putLongArray(k.toString(),v.stream().mapToLong(BlockPos::asLong).toArray()));
        parcels.forEach((k,v)->p.put(k.toString(),v.write()));
        bedGroups.forEach((k,v)->b.putInt(k.toString(),v));
        n.put("roads",r); n.put("buildingPlots",p); n.put("surveyedHousing",b);
    }

    void read(NbtCompound n, CityData city) {
        development.read(n);
        if (n.contains("portSite", 10)) portSite = CityPort.Site.read(n.getCompound("portSite"));
        for(long k:n.getLongArray("chunks")) chunks.add(k);
        for(int id:n.getIntArray("legacyBedCandidates")) legacyBedCandidates.add(id);
        forestIndex=n.getInt("forestIndex"); forestChunk=n.getLong("forestChunk");
        remoteCursor=n.getInt("remoteSearchCursor");
        if(n.contains("quarry")) quarry=BlockPos.fromLong(n.getLong("quarry"));
        if (n.contains("buildOrigin")) {
            if (n.contains("blueprint")) buildBlueprint = n.getString("blueprint");
            origin = BlockPos.fromLong(n.getLong("buildOrigin"));
            buildId = n.getInt("buildId");
            cursor = n.getInt("buildCursor");
            foundationColumn = n.getInt("foundationColumn");
            rotation = BlockRotation.values()[Math.floorMod(n.getInt("rotation"), BlockRotation.values().length)];
            accessRoad = Arrays.stream(n.getLongArray("accessRoad")).mapToObj(BlockPos::fromLong).toList();
            roadCursor = Math.max(0, Math.min(n.getInt("roadCursor"), accessRoad.size()));
            if (n.contains("terrainPlan", 10)) terrainPlan = CityTerrain.Plan.read(n.getCompound("terrainPlan"));
            snapshotReady = terrainPlan != null && terrainPlan.structure() != null && n.getBoolean("snapshotReady");
        }
        var queued = n.getCompound("demolitions");
        // Recheck each position on reload. Edits already restored are harmless to visit again.
        for (String id : queued.getKeys()) {
            demolitions.put(Integer.parseInt(id), new CityDemolition(CityBlockChanges.read(queued.getCompound(id))));
        }
        var entries = n.getCompound("entrances");
        for (String id : entries.getKeys()) entrances.put(Integer.parseInt(id), BlockPos.fromLong(entries.getLong(id)));
        if (n.contains("siteStatus")) reason = n.getString("siteStatus");
        if (reason.equals("道路先行测试 · 暂停普通建筑选址")) reason = "等待街区开发调度";
        hallMissing = n.getBoolean("hallMissing");
        NbtCompound r=n.getCompound("roads"),p=n.getCompound("housingParcels"),b=n.getCompound("surveyedHousing");
        for(String k:r.getKeys()) roads.put(Long.parseLong(k),Arrays.stream(r.getLongArray(k)).mapToObj(BlockPos::fromLong).toList());
        var savedPlots = n.getCompound("buildingPlots");
        for (String k : savedPlots.getKeys()) addParcel(Integer.parseInt(k), CityPlot.read(savedPlots.getCompound(k)));
        for (String k : p.getKeys()) {
            int id = Integer.parseInt(k);
            // Dev.2 reserved some parcels with no started construction. Survey those again.
            if (!parcels.containsKey(id) && (id == buildId || city.buildingAnchor(id) != null)) {
                addParcel(id, CityPlot.wholeChunk(p.getLong(k)));
            }
        }
        for(String k:b.getKeys()) bedGroups.put(Long.parseLong(k),b.getInt(k));
    }
}
