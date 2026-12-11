package com.livingcity.data;

import citysim.CityFrontier;
import citysim.WarSimulation;
import com.livingcity.sensor.CityAdmissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.function.LongPredicate;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.PersistentState;

/** All overworld cities and their exclusive chunk ownership are serialized together. */
public final class CityRegistry extends PersistentState {
    public static final int SAVE_VERSION = 10;
    private final TreeMap<Integer, CityData> cities = new TreeMap<>();
    private final Map<Long, CityData> owners = new HashMap<>();
    private final CityRules rules = new CityRules();
    private final GroundPreparation groundPreparation = new GroundPreparation();
    private final CityConstructionQueue construction = new CityConstructionQueue();
    private final CityDeliveryCycle deliveryCycle = new CityDeliveryCycle();
    private final CitySpaces spaces = new CitySpaces(this);
    private final CityRoadNetwork roadNetwork = new CityRoadNetwork(this);
    private final CityGridPlanning gridPlanning = new CityGridPlanning(this);
    private final CityRoadWorks roadWorks = new CityRoadWorks(this);
    private long landRevision;
    private final CityAdmissions admissions = new CityAdmissions();
    private final CityNations nations = new CityNations();
    private final CityTrade trade = new CityTrade();
    private final CityCampaignWorld battlefield = new CityCampaignWorld(this);
    private WarSimulation war = new WarSimulation();
    private long worldCycle;

    public CityRules rules() { return rules; }
    public GroundPreparation groundPreparation() { return groundPreparation; }
    public CityConstructionQueue construction() { return construction; }
    public CitySpaces spaces() { return spaces; }
    public CityRoadNetwork roadNetwork() { return roadNetwork; }
    public CityGridPlanning gridPlanning() { return gridPlanning; }
    public CityRoadWorks roadWorks() { return roadWorks; }

    public Map<String, Object> developmentStatus(int id) {
        var city = byId(id);
        if (city == null) return Map.of();
        var development = city.land.development;
        var demand = development.snapshotDemand();
        return Map.of("policy", development.policy().name(), "buildings", demand.buildings(),
                "demandArea", demand.squareMetres(), "reservedArea", gridPlanning.reservedLand(id),
                "usedArea", development.usedArea(), "sites", development.plannedCount(), "reason", city.land.siteStatus());
    }

    public boolean cancelDevelopment(int cityId, int building, long tick) {
        var city = byId(cityId);
        return city != null && city.land.cancelUnstartedDevelopment(city, building, tick);
    }

    public void configureDevelopment(int id, citysim.DevelopmentPolicy policy) {
        var city = byId(id);
        if (city == null || !city.isFounded()) throw new IllegalArgumentException("城市不存在");
        city.land.development.policy(policy);
        city.markDirty();
    }
    public long landRevision() { return landRevision; }
    public List<ChunkPos> claimedChunks(int limit) {
        if (limit < 1 || limit > citysim.MapBatch.CHUNK_LIMIT || owners.size() > limit) {
            throw new IllegalArgumentException("City territory exceeds the batch chunk limit");
        }
        return owners.keySet().stream().map(key -> new ChunkPos(CityData.xOf(key), CityData.zOf(key))).toList();
    }
    public List<ChunkPos> boundaries() {
        return cities.values().stream().filter(CityData::isFounded)
                .flatMap(city -> city.land.perimeter.stream()).distinct()
                .map(key -> new ChunkPos(CityData.xOf(key), CityData.zOf(key))).toList();
    }
    public CityAdmissions admissions() { return admissions; }
    public CityNations nations() { return nations; }
    public CityTrade trade() { return trade; }
    public long worldCycle() { return worldCycle; }
    public WarSimulation.View warView() { return war.view(); }
    public boolean hostile(int a,int b){return war.hostile(a,b);}

    public void advanceWorldCycle() {
        worldCycle++;
        spaces.expire();
        markDirty();
    }

    public void stepCampaign(ServerWorld world) {
        battlefield.begin(world);
        war.step(battlefield, worldCycle);
    }

    public WarSimulation.Action warAction(boolean declare, int a, int b) {
        var outcome = declare ? war.declare(battlefield, a, b, worldCycle) : war.truce(battlefield, a, b, worldCycle);
        if (WarSave.accepted(outcome)) markDirty();
        return outcome;
    }

    public void updateCampaignTerrain(int x, int z) { battlefield.invalidate(x, z); }

    public CityRegistry() { attach(1, new CityData()); }

    public static CityRegistry get(MinecraftServer server) {
        return server.getOverworld().getPersistentStateManager()
                .getOrCreate(CityRegistry::read, CityRegistry::new, CityData.ID);
    }

    private CityData attach(int id, CityData data) {
        data.registry = this;
        data.id = id;
        cities.put(id, data);
        for (long chunk : data.land.chunks) {
            if (owners.putIfAbsent(chunk, data) != null)
                throw new IllegalStateException("Conflicting ownership for chunk " + chunk);
            indexPerimeter(data.land, chunk);
        }
        return data;
    }

    public CityDeliveryCycle deliveryCycle() { return deliveryCycle; }

    public Collection<CityData> cities() { return Collections.unmodifiableCollection(cities.values()); }
    public CityData byId(int id) { return cities.get(id); }
    CityData nextCity(int after) {
        var next = cities.higherEntry(after);
        return next == null ? cities.firstEntry().getValue() : next.getValue();
    }
    public CityData owner(int x, int z) { return owners.get(CityData.xzKey(x, z)); }
    public CityData owner(BlockPos p) { return owner(p.getX() >> 4, p.getZ() >> 4); }

    public CityData at(BlockPos p) {
        CityData owned = owner(p);
        if (owned != null) return owned;
        CityData nearest = byId(1);
        double best = Double.POSITIVE_INFINITY;
        for (CityData city : cities.values()) {
            if (!city.isFounded()) continue;
            double distance = Math.hypot((double)city.townHallPos().getX()-p.getX(), (double)city.townHallPos().getZ()-p.getZ());
            if (distance < best) { best = distance; nearest = city; }
        }
        return nearest;
    }

    public boolean claim(CityData city, int x, int z) {
        long key = CityData.xzKey(x,z);
        if (city.land.chunks.contains(key)) return true;
        if (nations.reserves(key)) return false;
        if (owner(x,z)!=null && owner(x,z)!=city) return false;
        if (city.land.chunks.isEmpty()) {
            addCell(city,key);
            return true;
        }
        // Search outward from the requested plot. Publish the entire route only on success.
        ArrayDeque<Long> queue=new ArrayDeque<>();
        Map<Long,Long> previous=new HashMap<>();
        queue.add(key);
        previous.put(key,key);
        while (!queue.isEmpty()) {
            long here=queue.remove();
            if (city.land.chunks.contains(here)) {
                while (here!=key) {
                    here=previous.get(here);
                    addCell(city,here);
                }
                return true;
            }
            for (long next:neighbors(here)) {
                int nx=CityData.xOf(next), nz=CityData.zOf(next);
                if (Math.abs(nx-x)+Math.abs(nz-z)>16 || previous.containsKey(next)) continue;
                CityData owner=owners.get(next);
                if ((owner!=null && owner!=city) || nations.reserves(next)) continue;
                previous.put(next,here);
                queue.add(next);
            }
        }
        return false;
    }

    boolean canClaimPlot(CityData city, CityPlot plot) {
        var keys = plot.chunkKeys();
        long extra = keys.stream().filter(key -> !city.land.chunks.contains(key)).count();
        return (rules.unlimited() || city.land.chunkCount() + extra <= rules.territory())
                && keys.stream().allMatch(key -> !nations.reserves(key)
                && (owner(CityData.xOf(key), CityData.zOf(key)) == null || owner(CityData.xOf(key), CityData.zOf(key)) == city))
                && keys.stream().anyMatch(key -> city.land.chunks.contains(key)
                || java.util.Arrays.stream(neighbors(key)).anyMatch(city.land.chunks::contains));
    }

    boolean claimPlot(CityData city, CityPlot plot) {
        if (!canClaimPlot(city, plot)) return false;
        // A rectangular footprint is four-connected, so every added cell joins the existing city.
        var pending = new java.util.LinkedHashSet<>(plot.chunkKeys());
        while (!pending.isEmpty()) {
            long next = pending.stream().filter(key -> city.land.chunks.contains(key)
                    || java.util.Arrays.stream(neighbors(key)).anyMatch(city.land.chunks::contains)).findFirst().orElseThrow();
            addCell(city, next);
            pending.remove(next);
        }
        return true;
    }


    public void tickExpansion(ServerWorld world, CityData city) {
        var claimed = tryTimedExpansion(city, key -> {
            int x = CityData.xOf(key), z = CityData.zOf(key);
            if (!world.getWorldBorder().contains(new ChunkPos(x, z))) return false;
            var terrain = com.livingcity.web.CityMapTerrain.developmentLand(world, x, z, citysim.TerrainWorkQueue.Priority.P1);
            return terrain != null && terrain.ordinary();
        }, key -> com.livingcity.web.CityMapTerrain.developmentCost(world, CityData.xOf(key), CityData.zOf(key)));
        claimed.ifPresent(key -> {
            int x = CityData.xOf(key), z = CityData.zOf(key);
            // Unloaded claims enter the physical survey queue when their chunk loads.
            if (world.getChunkManager().isChunkLoaded(x, z)) city.land.requestSurvey(x, z);
        });
    }

    /**
     * The validated outcome of one land acquisition: the chunks that may be published, or the
     * reason the request must be refused.
     */
    record DevelopmentLand(List<Long> cells, String refusal) {}

    /**
     * Validates a contiguous land acquisition without publishing it.
     *
     * <p>Committed roads and blocks must lie entirely inside the owning city's territory. A
     * planning candidate may extend past the border, but it may only be committed once the land
     * has been legally obtained. The request is rejected as a whole when any chunk belongs to
     * another city, lies in a national reserve, is not reachable from existing territory, or would
     * exceed the territory limit.
     *
     * <p>Nothing is published here: the caller decides when to commit. That keeps the acquisition
     * a single transaction, so a later failure can still be rolled back completely.
     *
     * @return the chunks in a safe commit order, or a refusal reason
     */
    DevelopmentLand planDevelopment(CityData city, java.util.Collection<Long> requested) {
        var wanted = new LinkedHashSet<Long>();
        for (long key : requested) {
            var current = owners.get(key);
            if (current == city) continue;
            if (current != null) return new DevelopmentLand(List.of(), "候选范围进入其他城市领地");
            if (nations.reserves(key)) return new DevelopmentLand(List.of(), "候选范围进入国家保留区");
            wanted.add(key);
        }
        if (wanted.isEmpty()) return new DevelopmentLand(List.of(), null);
        if (!rules.unlimited() && city.land.chunks.size() + wanted.size() > rules.territory()) {
            return new DevelopmentLand(List.of(), "领地已达上限（" + city.land.chunks.size() + "+" + wanted.size()
                    + " > " + rules.territory() + "）");
        }
        // Only chunks that join the existing territory may be added, so the city never gains an
        // exclave. The breadth-first walk publishes the whole route, so the returned order lets the
        // caller add the cells without ever holding a disconnected piece.
        var ordered = new java.util.ArrayList<Long>();
        var frontier = new java.util.ArrayDeque<Long>();
        for (long key : wanted) {
            if (CityFrontier.adjoining(city.land.chunks, key) > 0) frontier.add(key);
        }
        while (!frontier.isEmpty()) {
            long key = frontier.remove();
            if (!wanted.remove(key)) continue;
            ordered.add(key);
            for (long neighbor : neighbors(key)) {
                if (wanted.contains(neighbor)) frontier.add(neighbor);
            }
        }
        if (!wanted.isEmpty()) return new DevelopmentLand(List.of(), "候选范围与现有领地不连通");
        return new DevelopmentLand(List.copyOf(ordered), null);
    }

    OptionalLong tryTimedExpansion(CityData city, LongPredicate landEligible) {
        return tryTimedExpansion(city, landEligible, ignored -> 0);
    }

    private OptionalLong tryTimedExpansion(CityData city, LongPredicate landEligible, java.util.function.LongToDoubleFunction cost) {
        var ledger = city.harness().city;
        if (!rules.timedExpansion() || !city.isFounded() || ledger.population <= 0
                || !CityRules.isExpansionCycle(ledger.cycleCount) || !rules.mayExpand(city.land.chunkCount())) return OptionalLong.empty();
        BlockPos hall = city.townHallPos();
        long center = CityData.xzKey(hall.getX() >> 4, hall.getZ() >> 4);
        var next = CityFrontier.bestClaim(city.land.perimeter, city.land.chunks, center,
                key -> !owners.containsKey(key) && !nations.reserves(key) && landEligible.test(key), cost);
        next.ifPresent(key -> addCell(city, key, false));
        return next;
    }

    boolean claimForBuilding(CityData city, long key, Long approach) {
        return claimForBuilding(city, key, approach, false);
    }

    /**
     * A funded building site may claim its own adjacent entrance chunks even
     * when timed expansion is on. Timed expansion remains the idle-growth
     * cadence; it must not leave paid housing pinned forever outside the
     * territory.
     */
    boolean claimForBuilding(CityData city, long key, Long approach, boolean siteDriven) {
        CityData current = owners.get(key);
        if (current == city) return true;
        if (current != null || nations.reserves(key) || !siteDriven && rules.timedExpansion()
                || !rules.mayExpand(city.land.chunks.size())) return false;
        if (approach == null) {
            if (CityFrontier.adjoining(city.land.chunks, key) == 0) return false;
        } else {
            if (owners.containsKey(approach) || nations.reserves(approach) || !rules.mayExpand(city.land.chunks.size() + 1)
                    || CityFrontier.adjoining(city.land.chunks, approach) == 0
                    || Math.abs(CityFrontier.x(approach) - CityFrontier.x(key))
                       + Math.abs(CityFrontier.z(approach) - CityFrontier.z(key)) != 1) return false;
            addCell(city, approach);
        }
        addCell(city, key);
        return true;
    }

    private static long[] neighbors(long k) {
        int x=CityData.xOf(k),z=CityData.zOf(k);
        return new long[]{CityData.xzKey(x+1,z),CityData.xzKey(x-1,z),CityData.xzKey(x,z+1),CityData.xzKey(x,z-1)};
    }

    private static void indexPerimeter(CityLand land, long key) {
        land.perimeter.remove(key);
        for (long adjacent : CityFrontier.neighbors(key)) {
            if (!land.chunks.contains(adjacent)) land.perimeter.add(adjacent);
        }
    }

    /** Server-thread publication of the small, prevalidated chunk set owned by a logical site. */
    void addDevelopmentCells(CityData city, List<Long> cells) {
        for (long key : cells) addCell(city, key);
    }

    /**
     * Undoes a published development acquisition.
     *
     * <p>A committed development is one transaction: when a later step fails, the chunks that
     * were acquired for it must be released again, together with their spatial projection. Only
     * chunks this city actually gained are removed, so a rollback never takes land away from
     * another owner or from the city's older holdings.
     *
     */
    void releaseDevelopmentCells(CityData city, List<Long> cells) {
        for (long key : cells) {
            if (owners.get(key) != city) continue;
            owners.remove(key, city);
            if (!city.land.chunks.remove(key)) continue;
            city.land.discardSurvey(key);
            spaces.releaseTerritory(city, key);
            landRevision++;
        }
        for (long key : cells) {
            if (CityFrontier.adjoining(city.land.chunks, key) > 0) city.land.perimeter.add(key);
            else city.land.perimeter.remove(key);
            for (long adjacent : neighbors(key)) {
                if (!city.land.chunks.contains(adjacent) && CityFrontier.adjoining(city.land.chunks, adjacent) == 0) {
                    city.land.perimeter.remove(adjacent);
                }
            }
        }
        if (!cells.isEmpty()) markDirty();
    }

    private void addCell(CityData city,long k) {
        addCell(city, k, true);
    }

    private void addCell(CityData city, long k, boolean survey) {
        owners.put(k,city);
        if(city.land.chunks.add(k)) {
            landRevision++;
            spaces.territory(city, k);
            indexPerimeter(city.land, k);
            if (survey) city.land.requestSurvey(CityData.xOf(k), CityData.zOf(k));
            markDirty();
        }
    }

    private void repairLegacyBorders() {
        for(CityData city:cities.values()) {
            if(!city.isFounded()) continue;
            Set<Long> remaining=new LinkedHashSet<>(city.land.chunks);
            city.land.chunks.clear();
            city.land.perimeter.clear();
            long hall=CityData.xzKey(city.townHallPos().getX()>>4,city.townHallPos().getZ()>>4);
            addCell(city,hall);
            // Attach existing contiguous holdings before seeking a short bridge to an island.
            ArrayDeque<Long> frontier=new ArrayDeque<>();
            frontier.add(hall);
            remaining.remove(hall);
            while(!frontier.isEmpty()) {
                long k=frontier.remove();
                for(long n:neighbors(k)) if(remaining.remove(n)) {addCell(city,n);frontier.add(n);}
            }
            for(long k:remaining) if(!claim(city,CityData.xOf(k),CityData.zOf(k))) owners.remove(k,city);
        }
    }

    /** The hall and its entrance occupy a 3x3 footprint, including across chunk edges. */
    public boolean canPlaceHall(CityData city, BlockPos pos) {
        for (int x=-1;x<=1;x++) for (int z=-1;z<=1;z++) {
            BlockPos cell = pos.add(x,0,z);
            if (nations.reserves(CityData.xzKey(cell.getX() >> 4, cell.getZ() >> 4))) return false;
            CityData owner = owner(cell);
            if (owner != null && owner != city) return false;
            if (city != null && city.land.occupied(cell, city)) return false;
        }
        return spaces.hallAvailable(city, pos);
    }

    public boolean moveHall(CityData city, BlockPos pos) {
        if (!spaces.hallAvailable(city, pos)) return false;
        if (!claim(city,pos.getX()>>4,pos.getZ()>>4)) return false;
        for (int x=-1;x<=1;x++) for (int z=-1;z<=1;z++)
            claim(city,(pos.getX()+x)>>4,(pos.getZ()+z)>>4);
        city.foundCity(pos);
        if (city.nationId > 0) war.reconcile(battlefield, worldCycle);
        return true;
    }

    public CityData found(BlockPos pos) {
        CityData city = byId(1);
        CityData existing = owner(pos);
        if ((existing != null && existing.isFounded()) || !canPlaceHall(city.isFounded() ? null : city,pos)) return null;
        if (city.isFounded()) city = attach(cities.lastKey()+1,new CityData());
        if (!moveHall(city,pos)) return null;
        nations.registerIndependent(city);
        war.reconcile(battlefield, worldCycle);
        return city;
    }

    CityData foundColony(BlockPos pos, int nation, int parent) {
        int x = pos.getX() & 15, z = pos.getZ() & 15;
        long key = CityData.xzKey(pos.getX() >> 4, pos.getZ() >> 4);
        if (x == 0 || x == 15 || z == 0 || z == 15 || owners.containsKey(key) || !nations.reserves(key)) return null;
        CityData city = attach(cities.lastKey() + 1, new CityData());
        city.nationId = nation;
        city.foundedFrom = parent;
        city.foundCity(pos);
        addCell(city, key);
        war.reconcile(battlefield, worldCycle);
        return city;
    }

    @Override public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt("registryVersion", SAVE_VERSION);
        nbt.putLong("worldCycle", worldCycle);
        nbt.put("cityRules", rules.write());
        nbt.put("spaces", spaces.write());
        nbt.put("roadNetwork", roadNetwork.write());
        nbt.put("gridPlanning", CityGridSave.write(gridPlanning.snapshot()));
        nbt.put("roadWorks", roadWorks.write());
        nbt.put("nations", nations.write());
        WarSave.write(nbt, war);
        trade.write(nbt);
        NbtCompound records = new NbtCompound();
        cities.forEach((id,city)->records.put(id.toString(),city.writeNbt(new NbtCompound())));
        nbt.put("cities",records);
        return nbt;
    }

    public static CityRegistry read(NbtCompound nbt) {
        CityRegistry registry = new CityRegistry();
        registry.spaces.deferProjection();
        registry.rules.read(nbt.getCompound("cityRules"));
        if (!nbt.contains("registryVersion")) {
            CityData old = registry.attach(1,CityData.fromNbt(nbt));
            old.land.noteLegacyHousing(old);
            if (old.isFounded()) registry.moveHall(old,old.townHallPos());
            for (BlockPos anchor : old.anchors()) registry.claim(old,anchor.getX()>>4,anchor.getZ()>>4);
            registry.markDirty();
        } else {
            if (nbt.getInt("registryVersion") > SAVE_VERSION) throw new IllegalArgumentException("Unknown city registry version");
            NbtCompound records = nbt.getCompound("cities");
            for (String key : records.getKeys()) registry.attach(Integer.parseInt(key),CityData.fromNbt(records.getCompound(key)));
        }
        if (nbt.getInt("registryVersion") == 1) {
            registry.repairLegacyBorders();
            registry.markDirty();
        }
        registry.worldCycle = nbt.getInt("registryVersion") >= 5
                ? nbt.getLong("worldCycle") : registry.byId(1).harness().city.cycleCount;
        if (registry.worldCycle < 0 || registry.worldCycle >= Long.MAX_VALUE / 2) {
            throw new IllegalArgumentException("Invalid world cycle");
        }
        registry.nations.read(registry, nbt.getCompound("nations"));
        registry.war = WarSave.read(nbt, registry.battlefield, registry.worldCycle);
        registry.trade.read(registry, nbt);
        registry.spaces.restore(registry.cities(), nbt.getCompound("spaces"));
        registry.roadNetwork.read(nbt.getCompound("roadNetwork"));
        registry.gridPlanning.restore(CityGridSave.read(nbt.getCompound("gridPlanning")));
        registry.roadWorks.read(nbt.getCompound("roadWorks"));
        for (var city : registry.cities()) registry.roadWorks.settle(city);
        return registry;
    }
}
