package com.livingcity.data;

import citysim.BuildingDefinitions;
import citysim.BuildingEntry;
import citysim.BuildingKind;
import citysim.CityLedger;
import citysim.DevelopmentPolicy;
import citysim.SpatialIndex.Rect;
import com.livingcity.stage.CityBlueprint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.EnumMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.function.Predicate;

/** One persisted, street-facing site per ledger building. World writes belong to CityLand. */
public final class CityDevelopment {
    static final int BLOCK_BATCH = 12;
    private static final int MAX_SITE_TRIALS = 96;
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

    static final String PREPARED = "PREPARED";
    static final String LOGICAL_DELIVERED = "LOGICAL_DEVELOPED"; // dev.6/7 save spelling
    static final String DELIVERED = "DELIVERED"; // entity projection complete
    static final String BLOCKED = "MATERIALIZATION_BLOCKED";

    enum Preparation { SUCCEEDED, BLOCKED, IN_PROGRESS, NOT_REQUIRED }

    private final Map<Integer, Site> sites = new LinkedHashMap<>();
    private final Map<Rect, Long> denied = new LinkedHashMap<>();
    private final TreeMap<Integer, BuildingEntry> backlog = new TreeMap<>();
    private final Map<BuildingKind, Integer> pendingByKind = new EnumMap<>(BuildingKind.class);
    private final Map<Long, Integer> used = new LinkedHashMap<>();
    private final Set<Integer> prepared = new LinkedHashSet<>();
    // First pending work and retry ordering are reconstructed from site rows on reload.
    private final TreeSet<Integer> materialization = new TreeSet<>();
    private final Map<Integer, Long> retry = new LinkedHashMap<>();
    private final TreeMap<Long, Set<Integer>> postponed = new TreeMap<>();
    private int scan, blockCursor, demandCursor, blockedAttempts;
    private long usedArea, searchProgress;
    private long nextScan = Long.MIN_VALUE, nextBackfill;
    private final Map<BuildingKind, Long> nextProjectSearch = new EnumMap<>(BuildingKind.class);
    private final Map<CityLedger.Project, Integer> plotUnitCursor = new java.util.IdentityHashMap<>();
    private long plotCycle = Long.MIN_VALUE;
    private SiteSearch projectSearch, legacySearch;
    private CityLedger.Project searchingProject;
    private DevelopmentPolicy policy = DevelopmentPolicy.STANDARD;
    private String reason = "等待空间需求";
    private String projectReason;
    private Demand lastDemand = new Demand(0, 0, 0, 0);

    DevelopmentPolicy policy() { return policy; }
    void policy(DevelopmentPolicy value) { policy = value; }
    String reason() { return reason; }
    String decisionReason(CityData city) {
        return city.harness().city.activeProject != null && projectReason != null ? projectReason : reason;
    }
    Site site(int id) { return sites.get(id); }
    java.util.Collection<Site> sites() { return List.copyOf(sites.values()); }
    Site waiting() {
        if (!materialization.isEmpty()) return sites.get(materialization.first());
        return postponed.isEmpty() ? null : sites.get(postponed.firstEntry().getValue().iterator().next());
    }
    boolean prepared(int id) { return prepared.contains(id); }
    int materializationCount() { return materialization.size() + retry.size(); }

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
                    if (backlog.putIfAbsent(row.id, row) == null) pendingByKind.merge(row.kind, 1, Integer::sum);
                } else removeDemand(row.id);
            }
        }
        var byKind = new EnumMap<>(pendingByKind);
        for (var project : city.harness().city.constructionProjects()) {
            if (project.paused || project.targetId >= 0 || !DevelopmentPolicy.ordinary(project.kind)) continue;
            int remaining = project.constructionUnits.isEmpty() ? 1 : project.constructionUnits.size();
            if (project.constructionUnits.isEmpty()) {
                if (prepared(project.reservedBuildingId)) remaining = 0;
            } else {
                for (var unit : project.constructionUnits) if (prepared(unit.reservedBuildingId)) remaining--;
            }
            if (remaining > 0) byKind.merge(project.kind, remaining, Integer::sum);
        }
        int buildings = 0, frontage = 0, depth = 0, largest = 0;
        long area = 0;
        for (var demand : byKind.entrySet()) {
            if (demand.getValue() == 0) continue;
            buildings += demand.getValue();
            var definition = BuildingDefinitions.get(demand.getKey());
            int footprint = (definition.width() + 1) * (definition.depth() + 1);
            area += (long) footprint * demand.getValue();
            if (footprint > largest) {
                largest = footprint;
                frontage = Math.min(definition.width(), definition.depth());
                depth = Math.max(definition.width(), definition.depth()) + 1;
            }
        }
        lastDemand = new Demand(buildings, area, frontage, depth);
        return lastDemand;
    }

    Demand snapshotDemand() { return lastDemand; }

    private void removeDemand(int id) {
        var row = backlog.remove(id);
        if (row != null) pendingByKind.computeIfPresent(row.kind, (key, count) -> count > 1 ? count - 1 : null);
    }

    private boolean requestsSpace(CityData city, BuildingEntry entry) {
        return entry.state != BuildingEntry.State.RUIN && DevelopmentPolicy.ordinary(entry.kind)
                && city.buildingAnchor(entry.id) == null && !city.land.hasParcel(entry.id)
                && !sites.containsKey(entry.id);
    }

    private record PlotRequest(CityLedger.Project project, CityLedger.ConstructionUnit unit) {
        void reserve(int id) {
            if (unit == null) project.reservedBuildingId = id;
            else unit.reservedBuildingId = id;
        }
    }

    private PlotRequest plotRequest(CityData city, long tick) {
        if (!city.isFounded() || city.land.hallMissing) return null;
        var ledger = city.harness().city;
        if (ledger.cycleCount != plotCycle) {
            plotCycle = ledger.cycleCount;
            plotUnitCursor.clear();
        }
        for (var project : ledger.constructionProjects()) {
            if (project.paused || project.targetId >= 0 || !DevelopmentPolicy.ordinary(project.kind)
                    || tick < nextProjectSearch.getOrDefault(project.kind, Long.MIN_VALUE)) continue;
            if (project.constructionUnits.isEmpty()) {
                if (!prepared(project.reservedBuildingId)) return new PlotRequest(project, null);
            } else {
                int cursor = plotUnitCursor.getOrDefault(project, 0);
                while (cursor < project.constructionUnits.size()
                        && prepared(project.constructionUnits.get(cursor).reservedBuildingId)) cursor++;
                plotUnitCursor.put(project, cursor);
                if (cursor < project.constructionUnits.size()) return new PlotRequest(project, project.constructionUnits.get(cursor));
            }
        }
        return null;
    }

    boolean needsPlot(CityData city, long tick) { return plotRequest(city, tick) != null; }
    long searchProgress() { return searchProgress; }

    /** Reserve one unit per visit so multiple cities can share the same server tick budget. */
    Preparation prepareProject(CityData city, long tick, long deadline, Predicate<BlockPos> inside) {
        var request = plotRequest(city, tick);
        if (request == null) return Preparation.NOT_REQUIRED;
        var project = request.project();
        var ledger = city.harness().city;
        request.reserve(-1);
        if (searchingProject != project) {
            searchingProject = project;
            projectSearch = null;
        }
        if (projectSearch == null) projectSearch = new SiteSearch(city, ledger.nextBuildingId, project.kind, blockCursor++);
        // A sensor can add existing buildings between slices. Use the ID current at reservation.
        int id = ledger.nextBuildingId;
        var site = search(city, projectSearch, id, tick, deadline, inside, PREPARED);
        projectReason = reason;
        if (site == null && !projectSearch.exhausted()) return Preparation.IN_PROGRESS;
        projectSearch = null;
        if (site == null) {
            nextProjectSearch.put(project.kind, tick + 20);
            return needsPlot(city, tick) ? Preparation.IN_PROGRESS : Preparation.BLOCKED;
        }
        ledger.nextBuildingId++;
        request.reserve(id);
        city.markDirty();
        return Preparation.SUCCEEDED;
    }

    /** Separate queue for old economic supply that predates the logical space contract. */
    int backfill(CityData city, long tick, long deadline, Predicate<BlockPos> inside) {
        if (!city.isFounded() || city.land.hallMissing || tick < nextBackfill) return 0;
        demand(city, tick);
        int placed = 0;
        for (int slots = 0; slots < 4 && System.nanoTime() < deadline; slots++) {
            if (legacySearch == null) {
                if (backlog.isEmpty()) break;
                var next = backlog.higherEntry(demandCursor);
                if (next == null) next = backlog.firstEntry();
                demandCursor = next.getKey();
                legacySearch = new SiteSearch(city, demandCursor, next.getValue().kind, blockCursor++);
            }
            int id = legacySearch.id;
            // A demolition or a sensor can invalidate the historical request between ticks.
            var row = backlog.get(id);
            if (row == null || !requestsSpace(city, row)) {
                removeDemand(id);
                legacySearch = null;
                continue;
            }
            if (search(city, legacySearch, id, tick, deadline, inside, LOGICAL_DELIVERED) != null) {
                removeDemand(id);
                legacySearch = null;
                placed++;
            } else if (legacySearch.exhausted()) {
                legacySearch = null;
                nextBackfill = tick + 4;
                break;
            } else break;
        }
        return placed;
    }

    /** Complete the space side of the same server-thread commit which added the ledger row. */
    void afterCycle(CityData city) {
        var ledger = city.harness().city;
        if (prepared.isEmpty()) return;
        var outstanding = new java.util.HashSet<Integer>();
        for (var project : ledger.constructionProjects()) {
            if (project.constructionUnits.isEmpty() && project.reservedBuildingId >= 0) outstanding.add(project.reservedBuildingId);
            for (var unit : project.constructionUnits) {
                if (unit.reservedBuildingId >= 0) outstanding.add(unit.reservedBuildingId);
            }
        }
        if (outstanding.containsAll(prepared)) return;
        var completed = new java.util.HashSet<Integer>();
        for (var row : ledger.buildings) {
            if (row.state != BuildingEntry.State.RUIN && prepared.contains(row.id)) completed.add(row.id);
        }
        for (int id : List.copyOf(prepared)) {
            if (outstanding.contains(id)) continue;
            var site = sites.get(id);
            if (completed.contains(id)) {
                update(site, LOGICAL_DELIVERED, 0, 0, "逻辑已交付 · 等待实体同步");
                city.markDirty();
            } else city.land.releaseDevelopment(city, site);
        }
    }

    void deferProject() {
        projectReason = "本回合选址暂缓 · 继续其他经济结算";
    }

    private static final class SiteSearch {
        final int id;
        final BuildingKind kind;
        final String blueprint;
        final List<CityGridPlanning.Block> blocks;
        final Map<BlockRotation, CityBlueprint.Design> designs = new EnumMap<>(BlockRotation.class);
        int blockIndex, streetIndex, lotIndex, offset;
        List<CityGridPlanning.Street> streets;

        SiteSearch(CityData city, int id, BuildingKind kind, int cursor) {
            this.id = id;
            this.kind = kind;
            blueprint = CityBlueprint.developmentName(kind);
            blocks = city.registry.gridPlanning().blockBatch(city.id, cursor);
            for (var turn : BlockRotation.values()) designs.put(turn, CityBlueprint.logicalDesign(kind, turn));
        }

        boolean exhausted() { return blockIndex >= blocks.size(); }
    }

    private Site search(CityData city, SiteSearch work, int id, long tick, long deadline,
                        Predicate<BlockPos> inside, String state) {
        var grid = city.registry.gridPlanning();
        for (int checked = 0; checked < MAX_SITE_TRIALS && !work.exhausted() && System.nanoTime() < deadline; checked++) {
            searchProgress++;
            var block = work.blocks.get(work.blockIndex);
            // The old topology may be edited while the search is yielded. Never commit a stale face.
            if (work.streets == null) work.streets = grid.frontage(block);
            if (grid.getBlock(block.id()) != block || block.terrain() == null || work.streetIndex >= work.streets.size()) {
                work.streets = null;
                work.blockIndex++;
                work.streetIndex = work.lotIndex = work.offset = 0;
                continue;
            }
            if (work.lotIndex >= block.interior().size()) {
                work.streetIndex++;
                work.lotIndex = work.offset = 0;
                continue;
            }
            var street = work.streets.get(work.streetIndex);
            var lot = block.interior().get(work.lotIndex);
            Direction side = street.redline() == null || street.points().get(0).y() != street.points().get(1).y()
                    ? null : adjacent(lot, street.redline());
            var turn = work.designs.entrySet().stream().filter(e -> e.getValue().facing() == side)
                    .findFirst().orElse(null);
            if (turn == null) {
                work.lotIndex++;
                work.offset = 0;
                continue;
            }
            var design = turn.getValue();
            int length = side.getAxis() == Direction.Axis.Z ? lot.width() - design.width() : lot.depth() - design.depth();
            if (work.offset > length || design.width() > lot.width() || design.depth() > lot.depth()) {
                work.lotIndex++;
                work.offset = 0;
                continue;
            }
            var plot = footprint(lot, side, design, work.offset++);
            if (plot == null || denied.getOrDefault(CitySpaces.rect(plot), 0L) > tick) continue;
            int y = street.points().get(0).y();
            var floor = new BlockPos(plot.x(), y, plot.z());
            var entrance = floor.add(design.entrance()).offset(side);
            var edge = entrance.offset(side);
            if (!street.redline().contains(edge.getX(), edge.getZ()) || !inside.test(entrance) || !inside.test(edge)
                    || !inside.test(floor) || !inside.test(floor.add(plot.width() - 1, 0, plot.depth() - 1))) continue;
            if (!city.land.reserveDevelopment(city, id, plot, entrance, edge)) continue;
            var site = new Site(id, block.id(), street.id(), plot, y, work.blueprint, turn.getKey(), entrance, edge,
                    DevelopmentPolicy.zone(work.kind), state, 0, 0, state.equals(PREPARED)
                    ? "地块已预约 · 等待逻辑交付" : "逻辑已交付 · 等待实体同步");
            sites.put(id, site);
            used.merge(site.block(), plot.width() * plot.depth(), Integer::sum);
            usedArea += (long) plot.width() * plot.depth();
            index(site);
            blockedAttempts = 0;
            reason = site.reason();
            city.markDirty();
            return site;
        }
        if (work.exhausted()) {
            reason = work.blocks.isEmpty() ? "建设受阻 · 等待道路围合产生街区"
                    : "建设受阻 · 本批候选没有合法临街地块";
            if (!work.blocks.isEmpty()) blockedAttempts++;
        } else reason = "正在分片检查临街地块";
        return null;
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

    private void index(Site site) {
        if (site.state().equals(PREPARED)) prepared.add(site.id());
        else if (site.state().equals(LOGICAL_DELIVERED) || site.state().equals("BLOCKED")) materialization.add(site.id());
    }

    private void unindex(int id) {
        prepared.remove(id);
        materialization.remove(id);
        var time = retry.remove(id);
        if (time != null) postponed.computeIfPresent(time, (key, ids) -> {
            ids.remove(id);
            return ids.isEmpty() ? null : ids;
        });
    }

    Site readyToMaterialize(long tick) {
        for (int promoted = 0; promoted < 16 && !postponed.isEmpty() && postponed.firstKey() <= tick; promoted++) {
            int id = postponed.firstEntry().getValue().iterator().next();
            unindex(id);
            materialization.add(id);
        }
        return materialization.isEmpty() ? null : sites.get(materialization.first());
    }

    void update(Site site, String state, int cut, int fill, String message) {
        unindex(site.id());
        var updated = site.progress(state, cut, fill, message);
        sites.put(site.id(), updated);
        index(updated);
    }

    void postpone(Site site, long tick, String message) {
        update(site, LOGICAL_DELIVERED, site.cut(), site.fill(), message);
        materialization.remove(site.id());
        long time = tick + 80;
        retry.put(site.id(), time);
        postponed.computeIfAbsent(time, ignored -> new TreeSet<>()).add(site.id());
    }

    void siteBlocked(Site site, String message) {
        update(site, BLOCKED, site.cut(), site.fill(), message);
    }

    void reject(Site site, long tick, String message) {
        denied.put(CitySpaces.rect(site.plot()), tick + 1200);
        if (denied.size() > 128) denied.remove(denied.keySet().iterator().next());
        remove(site.id());
        reason = message;
    }

    void remove(int id) {
        var site = sites.remove(id);
        if (site != null) {
            int area = site.plot().width() * site.plot().depth();
            used.computeIfPresent(site.block(), (key, old) -> old > area ? old - area : null);
            usedArea -= area;
        }
        unindex(id);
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
            var time = retry.get(site.id());
            if (time != null) row.putLong("retryAt", time);
            saved.put(Integer.toString(site.id()), row);
        }
        if (!saved.isEmpty()) tag.put("developmentSites", saved);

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
            index(site);
            if (row.contains("retryAt")) {
                long time = row.getLong("retryAt");
                materialization.remove(id);
                retry.put(id, time);
                postponed.computeIfAbsent(time, ignored -> new TreeSet<>()).add(id);
            }
        }
    }
}
