package com.livingcity.data;

import citysim.BuildingDefinitions;
import citysim.BuildingEntry;
import citysim.CityFrontier;
import citysim.DevelopmentPolicy;
import citysim.SpatialIndex.Rect;
import com.livingcity.stage.CityBlueprint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One persisted, street-facing site per ledger building. World writes belong to CityLand. */
public final class CityDevelopment {
    static final int BLOCK_BATCH = 12;
    private static final int MAX_SITE_TRIALS = 160;
    private static final int BACKLOG_BATCH = 128;

    record Site(int id, long block, long street, CityPlot plot, int grade, String blueprint, BlockRotation rotation,
                BlockPos approach, BlockPos streetEdge, DevelopmentPolicy.Zone zone, String state,
                int cut, int fill, String reason) {
        Site progress(String state, int cut, int fill, String reason) {
            return new Site(id, block, street, plot, grade, blueprint, rotation, approach, streetEdge, zone,
                    state, cut, fill, reason);
        }
    }

    record Demand(int buildings, long squareMetres, int minimumFrontage, int minimumDepth) {}
    public record Drawing(int id, int city, long block, Rect rect, int grade, String zone, String state, int cut,
                          int fill, int earthwork, String reason, String blueprint, String rotation) {}

    private final Map<Integer, Site> sites = new LinkedHashMap<>();
    private final Map<Rect, Long> denied = new LinkedHashMap<>();
    private final java.util.TreeMap<Integer, citysim.BuildingKind> backlog = new java.util.TreeMap<>();
    private final Map<citysim.BuildingKind, Integer> pendingByKind = new java.util.EnumMap<>(citysim.BuildingKind.class);
    private final LinkedHashMap<Long, Integer> used = new LinkedHashMap<>();
    private int scan, blockCursor, demandCursor, blockedAttempts;
    private long usedArea;
    private long nextScan = Long.MIN_VALUE, retryAt;
    private int waiting = -1;
    private DevelopmentPolicy policy = DevelopmentPolicy.STANDARD;
    private String reason = "等待空间需求";

    DevelopmentPolicy policy() { return policy; }
    void policy(DevelopmentPolicy value) { policy = value; }
    String reason() { return reason; }
    Site site(int id) { return sites.get(id); }
    java.util.Collection<Site> sites() { return List.copyOf(sites.values()); }
    Site waiting() { return sites.get(waiting); }
    int used(long block) { return used.getOrDefault(block, 0); }
    int plannedCount() { return sites.size(); }
    long usedArea() { return usedArea; }
    boolean needsAlternativeLand() { return blockedAttempts >= 3; }
    Demand demand(CityData city, long tick) {
        if (tick >= nextScan) {
            nextScan = tick + 20;
            var ledger = city.harness().city;
            var buildings = ledger.buildings;
            int count = Math.min(BACKLOG_BATCH, buildings.size());
            for (int i = 0; i < count; i++) {
                var row = buildings.get(Math.floorMod(scan++, buildings.size()));
                if (requestsSpace(city, row)) {
                    if (backlog.putIfAbsent(row.id, row.kind) == null) pendingByKind.merge(row.kind, 1, Integer::sum);
                } else removeDemand(row.id);
            }
        }
        return snapshotDemand();
    }

    Demand snapshotDemand() {
        int frontage = 0, depth = 0, largest = 0;
        long area = 0;
        for (var demand : pendingByKind.entrySet()) {
            if (demand.getValue() == 0) continue;
            var definition = BuildingDefinitions.get(demand.getKey());
            int footprint = (definition.width() + 1) * (definition.depth() + 1);
            area += (long) footprint * demand.getValue();
            if (footprint > largest) {
                largest = footprint;
                frontage = Math.min(definition.width(), definition.depth());
                depth = Math.max(definition.width(), definition.depth()) + 1;
            }
        }
        return new Demand(backlog.size(), area, frontage, depth);
    }

    private void removeDemand(int id) {
        var kind = backlog.remove(id);
        if (kind != null) pendingByKind.computeIfPresent(kind, (key, count) -> count - 1);
    }

    private boolean requestsSpace(CityData city, BuildingEntry entry) {
        return entry.state != BuildingEntry.State.RUIN && DevelopmentPolicy.ordinary(entry.kind)
                && city.buildingAnchor(entry.id) == null && !city.land.mapPlots().containsKey(entry.id)
                && !sites.containsKey(entry.id);
    }

    Site allocate(ServerWorld world, CityData city, long deadline) {
        long tick = world.getTime();
        var waitingSite = waiting();
        if (waitingSite != null) return tick >= retryAt ? waitingSite : null;
        if (tick < retryAt || System.nanoTime() >= deadline) return null;
        if (tick >= nextScan) demand(city, tick);
        if (backlog.isEmpty()) {
            reason = "等待账本交付新增建筑";
            return null;
        }

        var next = backlog.higherKey(demandCursor);
        int id = next == null ? backlog.firstKey() : next;
        demandCursor = id;
        var entry = city.harness().city.buildings.stream().filter(b -> b.id == id).findFirst().orElse(null);
        if (entry == null || !requestsSpace(city, entry)) {
            removeDemand(id);
            return null;
        }
        var grid = city.registry.gridPlanning();
        var blocks = grid.blockBatch(city.id, blockCursor++);
        final String blueprint = CityBlueprint.developmentName(entry.kind);
        int checked = 0;
        for (var block : blocks) {
            if (System.nanoTime() >= deadline) break;
            var frontageStreets = grid.frontage(block);
            for (int i = 0; i < frontageStreets.size(); i++) {
                var street = frontageStreets.get(Math.floorMod(i + blockCursor, frontageStreets.size()));
                var road = street.redline();
                if (road == null) continue;
                for (var interior : block.interior()) {
                    Direction frontage = adjacent(interior, road);
                    if (frontage == null) continue;
                    var turn = rotation(blueprint, frontage);
                    var design = CityBlueprint.design(blueprint, turn);
                    if (design.width() > interior.width() || design.depth() > interior.depth()) continue;
                    boolean northSouth = frontage.getAxis() == Direction.Axis.Z;
                    int length = northSouth ? interior.width() - design.width() : interior.depth() - design.depth();
                    for (int offset = 0; offset <= length; offset++) {
                        if (++checked > MAX_SITE_TRIALS) {
                            retryAt = tick + 10;
                            return null;
                        }
                        var plot = footprint(interior, frontage, design, offset);
                        if (plot == null) continue;
                        var rect = CitySpaces.rect(plot);
                        if (denied.getOrDefault(rect, 0L) > tick) continue;
                        int y = street.points().get(0).y();
                        var floor = new BlockPos(plot.x(), y, plot.z());
                        var entrance = design.originAtFloor(floor).add(design.entrance()).offset(frontage);
                        entrance = new BlockPos(entrance.getX(), y, entrance.getZ());
                        var edge = entrance.offset(frontage);
                        if (!road.contains(edge.getX(), edge.getZ())) continue;
                        if (borrowed(world, city, plot, entrance)) continue;
                        if (!siteReachable(city, plot, entrance, edge)) continue;
                        if (!city.land.reserveDevelopment(city, id, plot, entrance)) continue;
                        var site = new Site(id, block.id(), street.id(), plot, y, blueprint, turn, entrance, edge,
                                DevelopmentPolicy.zone(entry.kind), "LOGICAL_DEVELOPED", 0, 0, "等待实景地基验收");
                        sites.put(id, site);
                        used.merge(site.block(), plot.width() * plot.depth(), Integer::sum);
                        usedArea += (long) plot.width() * plot.depth();
                        waiting = id;
                        removeDemand(id);
                        city.markDirty();
                        return site;
                    }
                }
            }
        }
        reason = blocks.isEmpty() ? "等待道路围合产生街区" : "等待有临街入口的空地或领地连通";
        if (!blocks.isEmpty()) blockedAttempts++;
        retryAt = tick + 20;
        return null;
    }

    private static boolean borrowed(ServerWorld world, CityData city, CityPlot plot, BlockPos entrance) {
        return !world.getWorldBorder().contains(entrance)
                || !city.registry.canClaimPlot(city, plot)
                || city.registry.owner(entrance) != null && city.registry.owner(entrance) != city;
    }

    /**
     * The plot and its entrance must be attachable to existing territory now.
     * Otherwise one far block would pin the whole housing backlog outside the
     * city. A site may use its own planned plot chunks as the bridge.
     */
    private static boolean siteReachable(CityData city, CityPlot plot, BlockPos entrance, BlockPos edge) {
        var cells = new java.util.HashSet<Long>(city.land.chunks);
        cells.addAll(plot.chunkKeys());
        if (!plot.chunkKeys().stream().allMatch(city.land.chunks::contains)
                && !city.registry.canClaimPlot(city, plot)) return false;
        return attachable(cells, CityData.xzKey(entrance)) && attachable(cells, CityData.xzKey(edge));
    }

    private static boolean attachable(java.util.Set<Long> cells, long key) {
        return cells.contains(key) || CityFrontier.adjoining(cells, key) > 0;
    }

    static Direction adjacent(Rect lot, Rect road) {
        boolean xOverlap = lot.x() <= road.maxX() && road.x() <= lot.maxX();
        boolean zOverlap = lot.z() <= road.maxZ() && road.z() <= lot.maxZ();
        if (xOverlap && lot.z() == road.maxZ() + 1) return Direction.NORTH;
        if (xOverlap && lot.maxZ() + 1 == road.z()) return Direction.SOUTH;
        if (zOverlap && lot.x() == road.maxX() + 1) return Direction.WEST;
        if (zOverlap && lot.maxX() + 1 == road.x()) return Direction.EAST;
        return null;
    }

    static CityPlot footprint(Rect lot, Direction side, CityBlueprint.Design design, int offset) {
        int x = switch (side) {
            case EAST -> lot.maxX() - design.width();
            case WEST -> lot.x() + 1;
            default -> lot.x() + offset;
        };
        int z = switch (side) {
            case SOUTH -> lot.maxZ() - design.depth();
            case NORTH -> lot.z() + 1;
            default -> lot.z() + offset;
        };
        if (!lot.contains(x, z) || !lot.contains(x + design.width() - 1, z + design.depth() - 1)) return null;
        return new CityPlot(x, z, design.width(), design.depth());
    }

    private static BlockRotation rotation(String blueprint, Direction frontage) {
        for (var turn : BlockRotation.values()) {
            if (CityBlueprint.design(blueprint, turn).facing() == frontage) return turn;
        }
        throw new IllegalArgumentException("Development building needs a horizontal entrance");
    }

    void update(Site site, String state, int cut, int fill, String message) {
        sites.put(site.id(), site.progress(state, cut, fill, message));
        reason = message;
        if (state.equals("TERRAIN_VALIDATED")) { waiting = -1; blockedAttempts = 0; }
    }

    /** Waiting for a loaded chunk is expected to be temporary; do not count it as a land failure. */
    void postpone(Site site, long tick, String message) {
        update(site, "BLOCKED", 0, 0, message);
        retryAt = tick + 80;
    }

    void reject(Site site, long tick, String message) {
        denied.put(CitySpaces.rect(site.plot()), tick + 1200);
        if (denied.size() > 128) denied.remove(denied.keySet().iterator().next());
        remove(site.id());
        blockedAttempts++;
        retryAt = tick + 20;
        reason = message;
    }

    void remove(int id) {
        var site = sites.remove(id);
        if (site != null) {
            int area = site.plot().width() * site.plot().depth();
            used.computeIfPresent(site.block(), (key, old) -> old > area ? old - area : null);
            usedArea -= area;
        }
        if (waiting == id) waiting = -1;
        nextScan = Long.MIN_VALUE;
    }

    Drawing drawing(int city, Site site) {
        return new Drawing(site.id(), city, site.block(), CitySpaces.rect(site.plot()), site.grade(), site.zone().name(),
                site.state(), site.cut(), site.fill(), site.cut() + 2 * site.fill(), site.reason(), site.blueprint(), site.rotation().name());
    }

    void write(NbtCompound tag) {
        tag.putString("developmentPolicy", policy.name());
        var saved = new NbtCompound();
        for (var site : sites.values()) {
            var row = site.plot().write();
            row.putLong("block", site.block());
            row.putLong("street", site.street());
            row.putInt("grade", site.grade());
            row.putString("blueprint", site.blueprint());
            row.putString("rotation", site.rotation().name());
            row.putLong("approach", site.approach().asLong());
            row.putLong("streetEdge", site.streetEdge().asLong());
            row.putString("zone", site.zone().name());
            row.putString("state", site.state());
            row.putInt("cut", site.cut());
            row.putInt("fill", site.fill());
            row.putString("reason", site.reason());
            saved.put(Integer.toString(site.id()), row);
        }
        if (!saved.isEmpty()) tag.put("developmentSites", saved);
        if (waiting >= 0) tag.putInt("developmentWaiting", waiting);
    }

    void read(NbtCompound tag) {
        if (tag.contains("developmentPolicy")) policy = DevelopmentPolicy.valueOf(tag.getString("developmentPolicy"));
        var saved = tag.getCompound("developmentSites");
        for (String key : saved.getKeys()) {
            var row = saved.getCompound(key);
            int id = Integer.parseInt(key);
            var plot = CityPlot.read(row);
            var site = new Site(id, row.getLong("block"), row.getLong("street"), plot, row.getInt("grade"),
                    row.getString("blueprint"), BlockRotation.valueOf(row.getString("rotation")),
                    BlockPos.fromLong(row.getLong("approach")), BlockPos.fromLong(row.getLong("streetEdge")),
                    DevelopmentPolicy.Zone.valueOf(row.getString("zone")), row.getString("state"),
                    row.getInt("cut"), row.getInt("fill"), row.getString("reason"));
            sites.put(id, site);
            used.merge(site.block(), plot.width() * plot.depth(), Integer::sum);
            usedArea += (long) plot.width() * plot.depth();
        }
        if (tag.contains("developmentWaiting") && sites.containsKey(tag.getInt("developmentWaiting")))
            waiting = tag.getInt("developmentWaiting");
    }
}
