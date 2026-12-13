package com.livingcity.data;

import citysim.LandSuitability;
import citysim.RoadFaces;
import citysim.RoadGrid;
import citysim.RoadGrowth;
import citysim.RoadNetwork;
import citysim.RoadNetwork.Direction;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Segment;
import citysim.SpatialIndex;
import citysim.SpatialIndex.Claim;
import citysim.SpatialIndex.Rect;
import citysim.TerrainWorkQueue.Priority;
import com.livingcity.web.CityMapTerrain;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** City land demand reserves a bounded street grid without handing it to construction or routing. */
public final class CityGridPlanning {
    static final String ROAD = "grid-road";
    static final String BLOCK = "grid-block";
    private static final int SIDES_PER_BEARING = 2;
    private static final int REVIEWS_PER_TICK = 4;
    private static final int GRID_CANDIDATES = 16;
    private static final int LINK_PROBES = 6;
    private static final int MAX_FREE_LOTS = 24;
    private static final int BLOCK_MARGIN = 72;
    private static final int MAX_ROADS_IN_VIEW = 1024;

    public record Terrain(int minY, int maxY, double meanCost, int observed, int estimated) {}
    public record Block(long id, int city, List<Point> ring, List<Long> roads, List<Rect> interior, int area,
                        Terrain terrain, String state) {
        public Block {
            ring = List.copyOf(ring);
            roads = List.copyOf(roads);
            interior = List.copyOf(interior);
        }
    }
    public record BlockDrawing(long id, int city, List<Point> ring, List<Rect> interior, int area, String state) {}
    public record BlockDetail(Block block, int surveyedLots, int occupiedLots, RoadGrid.Trait trait,
                              List<CityDevelopment.Drawing> development) {}
    public record Street(long id, int city, List<Point> points, int width, int reserveWidth, int travelWidth,
                         String level, String state, Rect paved, Rect redline, String phase) {}
    public record RoadDetail(Street road, RoadGrid.Section section, int capacity, List<Long> blocks, RoadGrid.Trait trait,
                             String phase, int progress, String blocked, double requiredHours, double paidHours,
                             int timber, int stone, boolean canUpgrade) {}
    record Settings(int city, RoadGrid.Trait trait) {}
    record Save(long nextBlock, List<Long> roads, List<Block> blocks, List<Settings> settings, List<Integer> testCities,
                List<GridSetting> grids) {}
    /**
     * Authoritative planning parameters of one city. The base grid itself is implicit, so only the
     * parameters are persisted; cells and spans are derived on demand.
     */
    record GridSetting(int city, int originX, int originZ, int spacingX, int spacingZ, int redlineX, int redlineZ, boolean strict) {}
    public record Status(int city, int roads, int blocks, boolean testMode, String result, String reason) {}
    record Ground(long tick, int seaLevel, java.util.function.Predicate<Rect> inside,
                  java.util.function.BiFunction<Integer, Integer, LandSuitability.Evaluation> sample) {}
    private sealed interface Intent permits SideIntent, StartIntent, GridIntent {}
    private record SideIntent(CityStreetFrontier.Side side) implements Intent {}
    private record StartIntent(Point point, Direction direction, int span, int approach, boolean legacy,
                               boolean sampleHeight, boolean first, boolean left) implements Intent {}
    /**
     * One base grid cell offered as a block. Walls lie on grid lines, so a neighbour shares its
     * boundary road exactly and no cell can be skipped between two blocks.
     */
    private record GridIntent(int i, int j, int cellsX, int cellsZ, int y) implements Intent {}
    private static final class Search {
        final java.util.ArrayDeque<Intent> intents;
        final java.util.ArrayDeque<RoadGrowth.Patch> patches = new java.util.ArrayDeque<>();
        final boolean firstFeasible;
        RoadGrowth.Patch best;
        double score;
        String reason = "未找到可开发的街区边缘";
        Search(List<Intent> intents) { this(intents, false); }
        Search(List<Intent> intents, boolean firstFeasible) {
            this.intents = new java.util.ArrayDeque<>(intents);
            this.firstFeasible = firstFeasible;
        }
        boolean finished() { return intents.isEmpty() && patches.isEmpty(); }
    }
    private record Review(String reason, Map<Long, LandSuitability.Evaluation> terrain, double score) {
        Review(String reason) { this(reason, null, 0); }
    }
    private record PendingBlocks(int city, Rect changed, long retryAt, int tries) {}

    private final CityRegistry registry;
    private final Map<Integer, RoadGrid.Trait> traits = new LinkedHashMap<>();
    private final Map<Integer, citysim.PlanningGrid> grids = new LinkedHashMap<>();
    private final Map<Integer, LayeredGridFrontier> layeredGrids = new HashMap<>();
    private final Map<Integer, List<long[]>> lastReviewChunks = new HashMap<>();
    private final Map<Integer, Long> lastAcceptedTick = new HashMap<>();

    /** Read-only: world tick of the last accepted (committed) plan for this city, or -1. */
    public long lastAcceptedTick(int city) {
        return lastAcceptedTick.getOrDefault(city, -1L);
    }

    /** Read-only: bounding rect of each committed block's ring, in block coordinates. */
    public List<Rect> blockRingBounds(int city) {
        var result = new ArrayList<Rect>();
        for (long id : blocks(city)) {
            var block = blocks.get(id);
            if (block != null) result.add(bounds(block.ring()));
        }
        return result;
    }

    private void storeReviewChunks(int city, Map<Long, Integer> required) {
        var packed = new ArrayList<long[]>(required.size());
        for (var entry : required.entrySet()) packed.add(new long[]{entry.getKey(), entry.getValue()});
        lastReviewChunks.put(city, List.copyOf(packed));
    }

    /** Read-only diagnostic: last deferred candidate's chunks as (packed xz, owner id; 0 = unowned). */
    public List<long[]> reviewChunks(int city) {
        return lastReviewChunks.getOrDefault(city, List.of());
    }
    private final Map<Integer, LinkedHashSet<Long>> roadsByCity = new HashMap<>();
    private final Map<Integer, LinkedHashSet<Long>> blocksByCity = new HashMap<>();
    private final Map<Integer, java.util.NavigableSet<Long>> blockOrder = new HashMap<>();
    private final Map<Integer, Long> blockAreas = new HashMap<>();
    private final Map<Integer, CityStreetFrontier> frontiers = new HashMap<>();
    private final Map<Long, Block> blocks = new LinkedHashMap<>();
    private final Map<Integer, Long> retryAt = new HashMap<>();
    private final Map<Integer, Search> searches = new HashMap<>();
    private final Map<Integer, Integer> missedBatches = new HashMap<>();
    private final Map<Integer, CityRoadNetwork.Result> lastResult = new HashMap<>();
    private final Set<Integer> testCities = new LinkedHashSet<>();
    private final java.util.ArrayDeque<PendingBlocks> pendingBlocks = new java.util.ArrayDeque<>();
    private long nextBlock = 1;

    CityGridPlanning(CityRegistry registry) { this.registry = registry; }

    public RoadGrid.Trait trait(int city) { return traits.getOrDefault(city, RoadGrid.Trait.standard()); }
    public void configure(int city, RoadGrid.Trait trait) {
        if (registry.byId(city) == null) throw new IllegalArgumentException("未知城市");
        traits.put(city, java.util.Objects.requireNonNull(trait));
        resetSearch(city);
        registry.markDirty();
    }

    public boolean testMode(int city) { return testCities.contains(city); }

    public void setTestMode(int city, boolean enabled) {
        if (registry.byId(city) == null) throw new IllegalArgumentException("未知城市");
        if (!(enabled ? testCities.add(city) : testCities.remove(city))) return;
        resetSearch(city);
        lastResult.remove(city);
        registry.markDirty();
    }

    public Status status(int city) {
        var last = lastResult.get(city);
        return new Status(city, roads(city).size(), blocks(city).size(), testMode(city),
                last == null ? "未运行" : last.accepted() ? "规划成功" : "暂未提交",
                last == null ? "等待自动规划轮次" : last.reason());
    }

    private void resetSearch(int city) {
        retryAt.remove(city);
        searches.remove(city);
        missedBatches.remove(city);
        var frontier = frontiers.get(city);
        if (frontier != null) frontier.preferCentre();
    }

    private RoadNetwork graph() { return registry.roadNetwork().graph(); }
    private SpatialIndex spaces() { return registry.spaces().index(); }
    private Set<Long> roads(int city) { return roadsByCity.getOrDefault(city, new LinkedHashSet<>()); }
    private Set<Long> blocks(int city) { return blocksByCity.getOrDefault(city, new LinkedHashSet<>()); }

    /** Stable view for the road materialisation adapter. */
    public Set<Long> roadIds(int city) { return Set.copyOf(roads(city)); }

    void tick(ServerWorld world, CityData city, long deadline) {
        var pending = pendingBlocks.peek();
        if (pending != null && pending.retryAt() <= world.getTime() && System.nanoTime() < deadline) {
            pendingBlocks.remove();
            if (rebuild(pending.city(), pending.changed(), List.of(), lots -> surveyBlock(world, pending.city(), lots))
                    && pending.tries() < 4) {
                pendingBlocks.add(new PendingBlocks(pending.city(), pending.changed(), world.getTime() + 80, pending.tries() + 1));
            }
        }
        if (world.getTime() < retryAt.getOrDefault(city.id, 0L)) return;
        plan(world, city, deadline);
    }

    public CityRoadNetwork.Result plan(ServerWorld world, CityData city, long deadline) {
        if (world != world.getServer().getOverworld()) return reject("当前维度不能规划道路");
        return plan(city, new Ground(world.getTime(), world.getSeaLevel(), rect -> inside(world, rect),
                (x, z) -> CityMapTerrain.developmentLand(world, x, z, Priority.P0)), deadline);
    }

    CityRoadNetwork.Result plan(CityData city, Ground ground, long deadline) {
        var result = planCandidate(city, ground, deadline);
        lastResult.put(city.id, result);
        return result;
    }

    private CityRoadNetwork.Result planCandidate(CityData city, Ground ground, long deadline) {
        if (!city.isFounded() || city.land.hallMissing) return defer(ground, city, 200, "市政厅尚未登记或缺失");
        var trait = trait(city.id);
        if (trait.style() != RoadGrid.Style.ORTHOGONAL) return defer(ground, city, 200, "该规划风格尚未实现");
        if (System.nanoTime() >= deadline) return defer(ground, city, 20, "本轮共享计算预算已用完");

        var ledger = city.harness().city;
        int missing = Math.max(0, ledger.population - ledger.totalBeds());
        boolean newProject = ledger.activeProject != null && ledger.activeProject.targetId < 0;
        int wanted = Math.min(MAX_FREE_LOTS, (missing + 3) / 4);
        var demand = city.land.development.demand(city, ground.tick());
        if (wanted == 0 && (newProject || demand.buildings() > 0
                || testMode(city.id) && blocks(city.id).isEmpty())) wanted = 1;
        if (wanted == 0) return defer(ground, city, 100, "当前没有新增土地需求");
        // Outstanding ledger buildings require space even when their beds already count.
        long neededArea = demand.squareMetres() * city.land.development.policy().reservePercent() / 100;
        long availableArea = Math.max(0, blockAreas.getOrDefault(city.id, 0L) - city.land.development.usedArea());
        boolean canFit = demand.buildings() == 0;
        for (var block : blockBatch(city.id, 0)) {
            int remaining = block.area() - city.land.development.used(block.id());
            if (remaining >= (long) demand.minimumFrontage() * demand.minimumDepth()) {
                canFit |= block.interior().stream().anyMatch(r -> Math.min(r.width(), r.depth()) >= demand.minimumFrontage()
                        && Math.max(r.width(), r.depth()) >= demand.minimumDepth());
            }
        }
        if (demand.buildings() > 0 && canFit && availableArea >= neededArea && !city.land.development.needsAlternativeLand())
            return defer(ground, city, 40, "既有街区可承接空间需求");
        int reserve = (wanted * trait.expansionReserve() + 199) / 200;
        int forecastLimit = switch (city.land.development.policy()) { case COMPACT -> 4; case STANDARD -> 6; case EXPANSIVE -> 12; };
        int needed = Math.min(forecastLimit, wanted + reserve);
        int previous = 0;
        for (var block : demand.buildings() > 0 ? List.<Block>of() : blockBatch(city.id, 0)) {
            previous += freeLots(block.interior(), needed - previous);
            if (previous >= needed && !city.land.development.needsAlternativeLand())
                return defer(ground, city, 100, "已有足够待整备街区");
        }
        if (System.nanoTime() >= deadline) return defer(ground, city, 20, "本轮共享计算预算已用完");

        return search(ground, city, trait, deadline);
    }

    private CityRoadNetwork.Result search(Ground ground, CityData city, RoadGrid.Trait trait, long deadline) {
        var cache = new HashMap<Long, LandSuitability.Evaluation>();
        int id = city.id;
        // A cached search may have been opened before the city gained its first block, when the
        // administrative ring was still the only intent. Reopen it once that state changes, or the
        // city would keep replaying stale intents and never get the block it now requires.
        var cached = searches.get(id);
        if (cached != null && !cached.firstFeasible && blocks(id).isEmpty()) searches.remove(id);
        var search = searches.computeIfAbsent(id, ignored -> {
            var intents = intents(city, trait, city.land.development.snapshotDemand());
            // The first intent is the administrative ring whenever the city has no block yet.
            boolean firstFeasible = layeredGrids.containsKey(id) || blocks(id).isEmpty() && !intents.isEmpty()
                    && intents.get(0) instanceof StartIntent start && start.first() && start.approach() == 0;
            return new Search(intents, firstFeasible);
        });
        for (int reviewed = 0; !search.finished() && reviewed < REVIEWS_PER_TICK && System.nanoTime() < deadline; reviewed++) {
            if (search.patches.isEmpty()) {
                search.patches.addAll(resolve(search.intents.remove(), ground, city, trait, cache, search));
                if (search.patches.isEmpty()) continue;
            }
            var patch = search.patches.remove();
            var candidate = review(ground, city, patch, trait, cache);
            if (candidate.reason() != null) search.reason = candidate.reason();
            else if (search.firstFeasible) {
                // The strict grid commits the first feasible inner-layer candidate. Historical
                // cities still compare their legacy road alternatives.
                search.best = patch;
                search.score = candidate.score();
                search.intents.clear();
                search.patches.clear();
                break;
            } else if (search.best == null || candidate.score() > search.score) {
                search.best = patch;
                search.score = candidate.score();
            }
        }
        if (!search.finished() || System.nanoTime() >= deadline)
            return defer(ground, city, 20, "正在比较局部街区边缘：" + search.reason);
        searches.remove(id);
        if (search.best == null) {
            missedBatches.merge(id, 1, Integer::sum);
            return defer(ground, city, 20, search.reason);
        }
        // Land, protection and competing reservations may have changed while the batch was running.
        var chosen = search.best;
        var review = review(ground, city, chosen, trait, cache);
        if (review.reason() != null) return defer(ground, city, 20, review.reason());
        var lots = chosen.land() == null ? List.<Rect>of() : List.of(chosen.land());
        var accepted = reserve(city.id, chosen.added(), chosen.reused(), lots,
                area -> summarize(lotTerrain(area, review.terrain())), formName(chosen.form()));
        if (accepted.accepted()) {
            lastAcceptedTick.put(id, ground.tick());
            missedBatches.remove(id);
            var frontier = frontiers.get(id);
            if (frontier != null) frontier.preferCentre();
            var layered = layeredGrids.get(id);
            if (layered != null) layered.restart();
        } else missedBatches.merge(id, 1, Integer::sum);
        int delay = accepted.accepted() ? (layeredGrids.containsKey(id) ? 1 : 80) : 20;
        retryAt.put(id, ground.tick() + delay);
        return accepted;
    }

    private List<Intent> intents(CityData city, RoadGrid.Trait trait, CityDevelopment.Demand demand) {
        var result = new ArrayList<Intent>();
        var hall = city.townHallPos();
        var planning = grid(city);
        var layered = layeredGrids.get(city.id);
        if (layered != null) {
            if (blocks(city.id).isEmpty()) return List.of(new GridIntent(0, 0, 1, 1, hall.getY()));
            return layeredIntents(city, planning, layered, demand);
        }
        // A newly founded grid city must be offered its administrative ring before any frontier or
        // legacy candidate can return early below. The fallbacks are appended after it, so a
        // refused ring still leaves the city able to grow.
        var street = RoadGrid.growthStreet(trait, false);
        var centred = administrativeStart(city, trait, street);
        if (centred != null && blocks(city.id).isEmpty()) {
            result.add(centred);
            for (var d : Direction.values()) {
                var point = new Point(hall.getX() + 9 * d.dx, hall.getY(), hall.getZ() + 9 * d.dz);
                result.add(new StartIntent(point, d, trait.spacing(), 8, true, true, true, false));
            }
            return result;
        }
        var frontier = frontiers.get(city.id);
        // Grid-anchored candidates come first once the city has a block. Walls land on grid lines,
        // so every neighbour shares its boundary road exactly and growth stays two-dimensional
        // instead of following the nearest open side into a snake.
        var gridCandidates = gridIntents(city, trait, demand);
        if (!gridCandidates.isEmpty()) result.addAll(gridCandidates);
        if (frontier != null) {
            var sides = frontier.batch(SIDES_PER_BEARING);
            sides.stream().map(SideIntent::new).forEach(result::add);
            // Returning here would discard the grid candidates already queued. They are only
            // bypassed once repeated batches prove they cannot be placed.
            if (!sides.isEmpty() && missedBatches.getOrDefault(city.id, 0) < 2) return result;
            // Only a blocked edge search considers extending a trunk into more distant land.
            for (var side : sides.stream().limit(4).toList()) {
                var road = graph().segment(side.road());
                if (road == null) continue;
                for (var point : road.points()) {
                    if (!unusedDirection(city.id, point, RoadGrowth.move(point, side.outward(), 1))) continue;
                    // A fixed width and turning hand is not enough: the wider span puts the far
                    // redline straight through the town hall, and the town hall is not something
                    // a city can relocate. Offer both hands and a narrower span so the caller can
                    // clear a protected structure without leaving the block ring.
                    int compact = Math.max(RoadGrowth.MIN_SIDE, trait.spacing() - 8);
                    for (int span : new int[]{trait.spacing(), compact}) {
                        for (boolean left : new boolean[]{false, true}) {
                            result.add(new StartIntent(point, side.outward(), span, 16, false, false, false, left));
                        }
                    }
                    result.add(new StartIntent(point, side.outward(), compact, 8, false, false, false, false));
                }
            }
            if (!result.isEmpty()) return result;
        }
        var around = new Rect(hall.getX() - 24, hall.getZ() - 24, 49, 49);
        var initial = new java.util.EnumMap<Direction, StartIntent>(Direction.class);
        for (var edge : legacyIn(city.id, around, 64)) {
            for (long end : new long[]{edge.from(), edge.to()}) {
                var point = graph().node(end).point();
                for (var d : Direction.values()) {
                    if (!unusedDirection(city.id, point, RoadGrowth.move(point, d, 1))) continue;
                    initial.putIfAbsent(d, new StartIntent(point, d, trait.spacing(), 8, true, false, true, false));
                }
            }
            if (initial.size() == Direction.values().length) break;
        }
        result.addAll(initial.values());
        int compact = Math.max(RoadGrowth.MIN_SIDE, trait.spacing() - 8);
        for (var d : Direction.values()) {
            var point = new Point(hall.getX() + 9 * d.dx, hall.getY(), hall.getZ() + 9 * d.dz);
            result.add(new StartIntent(point, d, trait.spacing(), 8, true, true, true, false));
            result.add(new StartIntent(point, d, compact, 8, true, true, true, true));
        }
        // A newly founded grid city anchors its first block on the hall instead of leaving it
        // outside. Once the city has a block, the centred ring is no longer the administrative
        // requirement, but it stays a candidate for cities that still have none.
        if (centred != null && blocks(city.id).isEmpty()) result.add(0, centred);
        return result;
    }

    /**
     * The initial administrative block for a grid city, centred on its hall.
     *
     * <p>The hall claim is a 3x3 footprint, so a ring centred on the hall keeps it inside the usable
     * interior with road access on every side. Only the ring's own geometry is produced here; the
     * shared candidate review still decides whether the terrain, territory and reservations allow it.
     *
     * @return the start intent, or {@code null} when the trait cannot form a centred ring
     */
    private StartIntent administrativeStart(CityData city, RoadGrid.Trait trait, RoadNetwork.Spec street) {
        var hall = city.townHallPos();
        int span = Math.max(RoadGrowth.MIN_SIDE, trait.spacing());
        if (span > RoadGrowth.MAX_SIDE) return null;
        int half = span / 2;
        // seed() grows the transverse side toward WEST when left=false, so the anchor must be the
        // north-east corner for the enclosed land to straddle the hall on both axes.
        var corner = new Point(hall.getX() + half, hall.getY(), hall.getZ() - half);
        return new StartIntent(corner, Direction.SOUTH, span, 0, false, false, true, false);
    }

    /**
     * The city's planning grid, created on first use from its administrative anchor.
     *
     * <p>Only the parameters are stored. Cells and spans are derived on demand, so a city of any
     * size costs the same to describe and no unused land is ever reserved.
     */
    citysim.PlanningGrid grid(CityData city) {
        var existing = grids.get(city.id);
        if (existing != null) return existing;
        var hall = city.townHallPos();
        // The civilization policy supplies the spacing for a new planning district. An existing grid
        // is never rebuilt when the policy changes, so historical districts keep their layout.
        int preferred = city.land.development.policy().gridSpacing();
        int spacing = Math.max(RoadGrowth.MIN_SIDE, Math.min(RoadGrowth.MAX_SIDE, preferred));
        var street = RoadGrid.growthStreet(trait(city.id), false);
        citysim.PlanningGrid created;
        if (blocks(city.id).isEmpty()) {
            // A new district derives its rectangular proportions and its long-axis orientation from
            // a deterministic city seed, so two cities never share the same block shape and the
            // same city always gets the same one.
            long seed = CityData.xzKey(hall.getX(), hall.getZ()) ^ city.id * 0x9E3779B97F4A7C15L;
            created = citysim.PlanningGrid.seeded(hall.getX(), hall.getZ(), spacing, street.reserveWidth(),
                    city.land.development.policy().gridAspectRatios(), seed);
            // A strict district develops inner layers first. Historical cities keep their own
            // layout, so only a newly founded city joins the strict planner.
            layeredGrids.put(city.id, new LayeredGridFrontier());
            registry.markDirty();
        } else {
            created = citysim.PlanningGrid.centeredOn(hall.getX(), hall.getZ(), spacing, spacing,
                    street.reserveWidth(), street.reserveWidth());
        }
        grids.put(city.id, created);
        return created;
    }

    private List<Intent> layeredIntents(CityData city, citysim.PlanningGrid grid, LayeredGridFrontier layered,
                                        CityDevelopment.Demand demand) {
        var candidates = new ArrayList<Intent>();
        int y = city.townHallPos().getY();
        for (var cell : layered.nextBatch(GRID_CANDIDATES)) {
            if (demand.minimumFrontage() > 0) {
                var fitting = grid.fittingSpans(cell, demand.minimumFrontage(), demand.minimumDepth(), 0);
                int max = city.land.development.policy().maximumAggregation();
                for (var span : fitting) {
                    if (span.single()) break;
                    if (span.cellsX() > max || span.cellsZ() > max
                            || span.cellsX() * grid.spacingX() > RoadGrowth.MAX_SIDE
                            || span.cellsZ() * grid.spacingZ() > RoadGrowth.MAX_SIDE
                            || span.cells().stream().anyMatch(layered::occupied)) continue;
                    candidates.add(new GridIntent(span.i(), span.j(), span.cellsX(), span.cellsZ(), y));
                    break;
                }
            }
            candidates.add(new GridIntent(cell.i(), cell.j(), 1, 1, y));
        }
        return candidates;
    }

    private citysim.PlanningGrid.Span gridSpan(Block block, citysim.PlanningGrid grid) {
        var ring = bounds(block.ring());
        var corner = grid.cellAt(ring.x(), ring.z());
        int width = (ring.width() - 1) / grid.spacingX(), depth = (ring.depth() - 1) / grid.spacingZ();
        if (width < 1 || depth < 1 || width > citysim.PlanningGrid.MAX_SPAN_CELLS
                || depth > citysim.PlanningGrid.MAX_SPAN_CELLS || grid.lineX(corner.i()) != ring.x()
                || grid.lineZ(corner.j()) != ring.z() || grid.lineX(corner.i() + width) != ring.maxX()
                || grid.lineZ(corner.j() + depth) != ring.maxZ()) return null;
        return new citysim.PlanningGrid.Span(corner.i(), corner.j(), width, depth);
    }

    /** Grid cells adjacent to committed blocks, nearest the hall first, offered as block candidates. */
    private List<Intent> gridIntents(CityData city, RoadGrid.Trait trait, CityDevelopment.Demand demand) {
        var planning = grid(city);
        // Historical blocks were laid out before the grid existed, so their interiors do not map
        // onto grid cells reliably. Only blocks that genuinely occupy a whole cell seed the
        // frontier; everything else keeps using the boundary-road candidates.
        var known = new LinkedHashSet<String>();
        for (long id : blocks(city.id)) {
            var block = blocks.get(id);
            if (block == null || block.interior().isEmpty()) continue;
            var rect = block.interior().get(0);
            var cell = planning.cellAt(rect.x() + rect.width() / 2, rect.z() + rect.depth() / 2);
            // Compare against the geometry of the cell this block actually occupies, not the
            // administrative cell: only a block that fills its own cell exactly can seed a
            // grid-aligned neighbour. Historical blocks laid out before the grid do not, and they
            // keep using the boundary-road candidates.
            if (!planning.geometry(new citysim.PlanningGrid.Span(cell.i(), cell.j(), 1, 1),
                    block.ring().get(0).y()).interior().equals(rect)) continue;
            known.add(cell.i() + "," + cell.j());
        }
        if (known.isEmpty()) return List.of();
        // A candidate must touch a committed block, which keeps growth contiguous and makes the
        // shared boundary road real instead of merely adjacent.
        var frontier = new LinkedHashSet<String>();
        var ordered = new ArrayList<int[]>();
        for (var key : known) {
            var parts = key.split(",");
            int i = Integer.parseInt(parts[0]), j = Integer.parseInt(parts[1]);
            for (int[] step : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                String next = (i + step[0]) + "," + (j + step[1]);
                if (known.contains(next) || !frontier.add(next)) continue;
                ordered.add(new int[]{i + step[0], j + step[1]});
            }
        }
        var hall = city.townHallPos();
        ordered.sort(java.util.Comparator
                .comparingInt((int[] cell) -> Math.abs(planning.lineX(cell[0]) - hall.getX())
                        + Math.abs(planning.lineZ(cell[1]) - hall.getZ()))
                .thenComparingInt(cell -> cell[0]).thenComparingInt(cell -> cell[1]));
        var result = new ArrayList<Intent>();
        int y = hall.getY();
        // A pending building that cannot fit one cell of clear land needs an aggregated block.
        // Undeveloped land becomes a larger block directly, without building the interior roads
        // that would have to be removed again later.
        int needX = demand == null ? 0 : Math.min(demand.minimumFrontage(), demand.minimumDepth());
        int needZ = demand == null ? 0 : Math.max(demand.minimumFrontage(), demand.minimumDepth());
        // Only the smallest aggregation that actually holds the pending footprint is offered.
        // Offering every shape that fits would let a larger block outscore a sufficient one and
        // waste land, so a standard building keeps getting a standard block.
        var shapes = needX > 0 && needZ > 0
                ? planning.fittingSpans(new citysim.PlanningGrid.Cell(0, 0), needX, needZ, 0)
                : List.<citysim.PlanningGrid.Span>of();
        if (shapes.isEmpty()) shapes = List.of(new citysim.PlanningGrid.Span(0, 0, 1, 1));
        // The policy bounds how far a single oversized demand may aggregate, so one large building
        // cannot swallow a whole district. The smallest sufficient shape is always within the bound.
        int limit = city.land.development.policy().maximumAggregation();
        var shape = shapes.get(0);
        if (shape.cellsX() > limit) shape = new citysim.PlanningGrid.Span(0, 0, limit, shape.cellsZ());
        if (shape.cellsZ() > limit) shape = new citysim.PlanningGrid.Span(0, 0, shape.cellsX(), limit);
        for (var cell : ordered) {
            if (!freeFor(city, planning, known, cell, shape)) continue;
            result.add(new GridIntent(cell[0], cell[1], shape.cellsX(), shape.cellsZ(), y));
        }
        return result;
    }

    /**
     * Whether an aggregated span starting at the given cell covers only land no block holds yet.
     * An aggregated block must never be proposed over committed development.
     */
    private boolean freeFor(CityData city, citysim.PlanningGrid planning, Set<String> known, int[] cell,
                            citysim.PlanningGrid.Span shape) {
        for (int dj = 0; dj < shape.cellsZ(); dj++) {
            for (int di = 0; di < shape.cellsX(); di++) {
                String key = (cell[0] + di) + "," + (cell[1] + dj);
                if (known.contains(key)) return false;
                if (di > 0 || dj > 0) {
                    // Only the first cell may touch existing blocks; an aggregated span grows outward
                    // into land that must still be free of committed blocks.
                    var probe = new citysim.PlanningGrid.Span(cell[0] + di, cell[1] + dj, 1, 1);
                    var rect = planning.geometry(probe, 0).interior();
                    if (!localBlocks(city.id, rect).isEmpty()) return false;
                }
            }
        }
        return true;
    }

    private List<RoadGrowth.Patch> resolve(Intent intent, Ground ground, CityData city, RoadGrid.Trait trait,
                                           Map<Long, LandSuitability.Evaluation> cache, Search search) {
        var street = RoadGrid.growthStreet(trait, false);
        if (intent instanceof StartIntent start) {
            var point = start.point();
            if (start.sampleHeight()) {
                var value = sample(ground, point.x() >> 4, point.z() >> 4, cache);
                String reason = terrainRejection(value);
                if (reason != null) {
                    search.reason = reason;
                    return List.of();
                }
                point = new Point(point.x(), (int) Math.round(value.profile().meanDryHeight()), point.z());
            }
            // The connector must not be wider than the street it branches from. A backbone-width
            // stem reaching from a block corner cuts the block it is supposed to expand.
            var stem = start.legacy() ? RoadNetwork.Spec.basic()
                    : narrower(RoadGrid.growthStreet(trait, true), street);
            var patch = RoadGrowth.seed(point, start.direction(), start.span(), start.span(), start.approach(),
                    start.first(), start.left(), street, stem);
            return patch == null ? List.of() : List.of(patch);
        }
        if (intent instanceof GridIntent cell) {
            return resolveGrid(cell, city, trait);
        }
        var side = ((SideIntent) intent).side();
        var border = graph().segment(side.road());
        if (border == null || !blocks.containsKey(side.block())) return List.of();
        var a = border.points().get(0);
        var b = border.points().get(1);
        var direction = side.outward();
        var far = RoadGrowth.move(b, direction, RoadGrowth.MAX_SIDE);
        var local = gridIn(city.id, expand(bounds(List.of(a, b, far)), 2));
        var depths = new LinkedHashSet<Integer>();
        var contacts = new HashMap<Integer, Integer>();
        boolean northSouth = direction.dx == 0;
        for (var segment : local) for (var point : segment.points()) {
            if (point.y() != a.y()) continue;
            int depth = (point.x() - a.x()) * direction.dx + (point.z() - a.z()) * direction.dz;
            if (depth < RoadGrowth.MIN_SIDE || depth > RoadGrowth.MAX_SIDE) continue;
            if ((northSouth ? point.x() == a.x() || point.x() == b.x() : point.z() == a.z() || point.z() == b.z()))
                contacts.merge(depth, 1, Integer::sum);
        }
        contacts.entrySet().stream().sorted(Map.Entry.<Integer, Integer>comparingByValue().reversed()
                .thenComparingInt(item -> Math.abs(trait.spacing() - item.getKey())).thenComparingInt(Map.Entry::getKey))
                .limit(2).forEach(item -> depths.add(item.getKey()));
        depths.add(trait.spacing());
        if (contacts.isEmpty()) depths.add(Math.max(RoadGrowth.MIN_SIDE, trait.spacing() - 8));
        var patches = new ArrayList<RoadGrowth.Patch>();
        for (int depth : depths) {
            var patch = RoadGrowth.rectangle(a, b, direction, depth, street, local);
            if (patch != null) patches.add(patch);
        }
        // Look for one useful parallel-road shortcut using the same bounded local graph.
        if (patches.stream().noneMatch(p -> p.form() == RoadGrowth.Form.INFILL)) {
            var link = localLink(city.id, border, direction, street, local);
            if (link != null) patches.add(link);
        }
        return patches;
    }

    /**
     * Turns a base grid cell into a block patch whose walls lie on grid lines.
     *
     * <p>The existing rectangle builder already reuses a boundary road when its geometry matches
     * exactly, which is precisely what grid alignment guarantees. Every terrain, territory,
     * reservation and protection check therefore stays in the shared review path.
     */
    private List<RoadGrowth.Patch> resolveGrid(GridIntent cell, CityData city, RoadGrid.Trait trait) {
        var planning = grid(city);
        var street = RoadGrid.growthStreet(trait, false);
        var span = new citysim.PlanningGrid.Span(cell.i(), cell.j(), cell.cellsX(), cell.cellsZ());
        var geometry = planning.geometry(span, cell.y());
        var local = gridIn(city.id, expand(bounds(geometry.ring()), 2));
        var a = geometry.ring().get(0);
        var b = geometry.ring().get(1);
        var depth = geometry.southLine() - geometry.northLine();
        if (depth < RoadGrowth.MIN_SIDE || depth > RoadGrowth.MAX_SIDE) return List.of();
        var patch = RoadGrowth.rectangle(a, b, Direction.SOUTH, depth, street, local);
        if (patch == null || layeredGrids.containsKey(city.id) && !blocks(city.id).isEmpty()
                && patch.reused().isEmpty()) return List.of();
        // The grid's own interior is authoritative: a reused boundary may already reserve a wider
        // corridor than this candidate's street, and the block must report the land it really has.
        var land = geometry.interior();
        return List.of(new RoadGrowth.Patch(patch.form(), patch.added(), patch.reused(), land, patch.linkSaving()));
    }

    private static String formName(RoadGrowth.Form form) {
        return switch (form) {
            case FIRST_BLOCK -> "首个街区";
            case EDGE -> "共享边界扩张";
            case INFILL -> "填补街区空缺";
            case LINK -> "连接相邻道路";
            case BACKBONE -> "骨干延伸并形成街区";
        };
    }

    private RoadGrowth.Patch localLink(int city, Segment border, Direction outward, RoadNetwork.Spec street,
                                       List<Segment> local) {
        RoadGrowth.Patch best = null;
        int probes = 0;
        for (long endpoint : new long[]{border.from(), border.to()}) {
            var a = graph().node(endpoint).point();
            if (!unusedDirection(city, a, RoadGrowth.move(a, outward, 1))) continue;
            var considered = new LinkedHashSet<Long>();
            for (var road : local) {
                if (road.id() == border.id() || road.points().size() != 2) continue;
                for (long target : new long[]{road.from(), road.to()}) {
                    var b = graph().node(target).point();
                    int depth = (b.x() - a.x()) * outward.dx + (b.z() - a.z()) * outward.dz;
                    if (depth < 12 || depth > RoadGrowth.MAX_SIDE || !b.equals(RoadGrowth.move(a, outward, depth))
                            || !unusedDirection(city, b, a) || !considered.add(target)) continue;
                    if (probes++ >= LINK_PROBES) return best;
                    int detour = localDistance(endpoint, target, a);
                    if (detour < depth + 12) continue;
                    double saved = detour - depth;
                    if (best == null || saved > best.linkSaving()) {
                        best = new RoadGrowth.Patch(RoadGrowth.Form.LINK, List.of(new RoadGrid.Edge(a, b, street)),
                                List.of(), null, saved);
                    }
                }
            }
        }
        return best;
    }

    private record Walk(long node, int distance) {}

    private int localDistance(long from, long to, Point centre) {
        var queue = new java.util.PriorityQueue<Walk>(Comparator.comparingInt(Walk::distance));
        var distance = new HashMap<Long, Integer>();
        distance.put(from, 0);
        queue.add(new Walk(from, 0));
        for (int checked = 0; !queue.isEmpty() && checked < 64; checked++) {
            var row = queue.remove();
            if (row.distance() != distance.get(row.node())) continue;
            if (row.node() == to) return row.distance();
            for (var edge : graph().atNode(row.node())) {
                if (edge.state() == RoadNetwork.State.CANCELLED || edge.points().size() != 2) continue;
                long neighbor = edge.from() == row.node() ? edge.to() : edge.from();
                var point = graph().node(neighbor).point();
                if (point.y() != centre.y() || RoadGrowth.length(centre, point) > 128) continue;
                int proposed = row.distance() + RoadGrowth.length(edge.points().get(0), edge.points().get(1));
                if (proposed >= distance.getOrDefault(neighbor, Integer.MAX_VALUE)) continue;
                distance.put(neighbor, proposed);
                queue.add(new Walk(neighbor, proposed));
            }
        }
        return -1;
    }

    private Review review(Ground ground, CityData city, RoadGrowth.Patch patch, RoadGrid.Trait trait,
                          Map<Long, LandSuitability.Evaluation> cache) {
        var claims = new ArrayList<Claim>();
        var footprints = new ArrayList<Rect>();
        for (var reused : patch.reused()) {
            if (!reused.equals(graph().segment(reused.id()))) return new Review("共享道路已经变更");
        }
        var lot = patch.land();
        if (lot != null && (!ground.inside().test(lot) || localBlocks(city.id, lot).stream()
                .anyMatch(block -> block.interior().stream().anyMatch(lot::intersects))
                || spaces().query(lot).stream().anyMatch(hit -> hit.claim().role() == SpatialIndex.Role.ROAD)))
            return new Review("候选街区与既有街区或走廊重叠");
        for (var edge : patch.added()) {
            var bounds = edge.footprint();
            if (!ground.inside().test(bounds)) return new Review("红线超出世界边界");
            if (!unusedDirection(city.id, edge.a(), edge.b()) || !unusedDirection(city.id, edge.b(), edge.a()))
                return new Review("路口已有同向路段");
            for (var block : localBlocks(city.id, bounds)) {
                if (block.interior().stream().anyMatch(bounds::intersects)) return new Review("红线侵入现有街区");
            }
            if (intersectsActiveGrading(bounds)) return new Review("红线与正在进行的地形整备冲突");
            footprints.add(bounds);
            claims.add(claim(city.id, edge));
        }
        var overlap = spaces().check(claims);
        if (!overlap.available()) return new Review(conflictReason(overlap));

        var grades = new LinkedHashMap<Long, LandSuitability.Evaluation>();
        var required = new LinkedHashMap<Long, Integer>();
        String blocked = null;
        boolean waiting = false;
        // Prime every profile in this bounded candidate, then let the existing queue finish the work.
        for (int i = 0; i < footprints.size() + (lot == null ? 0 : 1); i++) {
            var edge = i < footprints.size() ? patch.added().get(i) : null;
            var rect = edge != null ? footprints.get(i) : lot;
            for (int z = rect.z() >> 4; z <= rect.maxZ() >> 4; z++) for (int x = rect.x() >> 4; x <= rect.maxX() >> 4; x++) {
                var owner = registry.owner(x, z);
                // Another city's land and a national reserve can never be acquired, so they are
                // rejected here. Unowned land may be planned: a candidate is allowed to reach past
                // the border and stays uncommitted until reserve() legally acquires the territory.
                if (owner != null && owner != city) return new Review("候选范围进入其他城市领地");
                if (registry.nations().reserves(CityData.xzKey(x, z))) return new Review("候选范围进入国家保留区");
                required.putIfAbsent(CityData.xzKey(x, z), owner == null ? 0 : owner.id);
                var value = sample(ground, x, z, cache);
                // A missing evaluation is genuinely unknown. Partial coverage is the classifier's
                // concern and must not be re-tested as "zero unknowns" here: the city's own paving
                // and roofs are excluded from the fit, so demanding a perfect chunk deadlocks
                // expansion on any chunk a city has already touched.
                if (value == null || value.profile() == null) {
                    waiting = true;
                    continue;
                }
                // A cached UNKNOWN (insufficient coverage) is retryable survey data, never a
                // permanent prohibition: wait for more data instead of rejecting the candidate.
                if (value.classification() == LandSuitability.Classification.UNKNOWN) {
                    waiting = true;
                    continue;
                }
                var reason = terrainRejection(value);
                if (reason != null) blocked = reason;
                else if (!RoadGrid.allowedGround(value, edge, ground.seaLevel(), registry.rules().land()))
                    blocked = "道路纵坡、局部高差或设计高程不符";
                grades.put(CityData.xzKey(x, z), value);
            }
        }
        if (blocked != null) {
            storeReviewChunks(city.id, required);
            return new Review(blocked);
        }
        if (waiting) {
            storeReviewChunks(city.id, required);
            return new Review("等待候选区块地形缓存");
        }
        var territory = registry.planDevelopment(city, grades.keySet());
        if (territory.refusal() != null) return new Review(territory.refusal());
        if (!continuous(grades, registry.rules().land().maxEdgeDifference())) return new Review("区块边缘高差不连续");
        int free = lot == null ? 0 : freeLots(List.of(lot), MAX_FREE_LOTS);
        if (lot != null && free == 0) return new Review("街区内没有空闲地块");
        if (lot != null && layeredGrids.containsKey(city.id)) return new Review(null, grades, 0);
        long area = lot == null ? 0 : (long) lot.width() * lot.depth();
        if (lot != null) {
            var occupied = spaces().query(lot).stream().anyMatch(hit -> switch (hit.claim().role()) {
                case BUILDING, PLAYER_PROTECTED -> true;
                default -> false;
            });
            if (occupied) area = Math.min(area, free * 64L);
        }
        var terrain = summarize(grades);
        double gradeWork = grades.values().stream().mapToDouble(value -> value.profile().localRelief()).average().orElse(0);
        double share = patch.reused().stream().mapToInt(edge -> RoadGrowth.length(edge.points().get(0), edge.points().get(1))).sum();
        var contacts = new LinkedHashSet<Point>();
        double price = 0;
        for (var edge : patch.added()) {
            price += RoadGrowth.length(edge.a(), edge.b()) * (edge.spec().buildCost()
                    + 8 * edge.spec().maintenanceCost() + edge.spec().reserveWidth() * 0.18);
            if (graph().nodeAt(city.id, edge.a()) != null) contacts.add(edge.a());
            if (graph().nodeAt(city.id, edge.b()) != null) contacts.add(edge.b());
        }
        var start = patch.added().isEmpty() ? patch.reused().get(0).points().get(0) : patch.added().get(0).a();
        var hall = city.townHallPos();
        double distance = lot == null ? Math.hypot(start.x() - hall.getX(), start.z() - hall.getZ())
                : Math.hypot(lot.x() + lot.width() / 2.0 - hall.getX(), lot.z() + lot.depth() / 2.0 - hall.getZ());
        var weights = city.land.development.policy().streetWeights();
        double score = weights.area() * area / 1024.0 * (0.75 + trait.enclosure() / 200.0)
                + weights.reuse() * share / 32.0
                + weights.connectivity() * (Math.max(0, contacts.size() - 1) * 0.4 + patch.linkSaving() / 64.0)
                - weights.roads() * price / Math.max(48, area == 0 ? 72 : area / 8.0)
                - weights.earthwork() * (terrain.meanCost() + gradeWork * 0.25) * (0.5 + trait.terrainAdaptation() / 100.0)
                - weights.distance() * distance / Math.max(24, trait.spacing()) * (0.5 + trait.compactness() / 100.0);
        if (lot == null && score <= 0) return new Review("连接收益不足");
        return new Review(null, grades, score);
    }

    /**
     * Names the structure a redline actually hits. The town hall cannot be removed, so reporting
     * it separately from generic occupancy tells the player which side of the city is blocked by a
     * permanent landmark instead of by a competing reservation that could still be cancelled.
     */
    /**
     * Connector redline capped at the branch street's own redline. A wider connector would clip
     * the corner of the block it is branching from, which reads as "redline invades a block" and
     * silently blocks every edge extension.
     */
    private static RoadNetwork.Spec narrower(RoadNetwork.Spec connector, RoadNetwork.Spec street) {
        if (connector.reserveWidth() <= street.reserveWidth()) return connector;
        return new RoadNetwork.Spec(connector.id(), connector.level(), connector.paveWidth(),
                street.reserveWidth(), connector.maxGrade(), connector.minRadius(), connector.capacity(),
                connector.frontage(), connector.buildCost(), connector.maintenanceCost(), connector.era());
    }

    private static String conflictReason(SpatialIndex.Check check) {
        boolean hall = false, player = false, building = false, road = false;
        for (var conflict : check.conflicts()) {
            switch (conflict.existing().purpose()) {
                case "hall" -> hall = true;
                case "player-protection" -> player = true;
                case "building" -> building = true;
                case "grid-road", "road-chunk", "network-road" -> road = true;
                default -> { }
            }
        }
        if (hall) return "红线穿过市政厅保留区";
        if (player) return "红线占用玩家保护区";
        if (building) return "红线与既有建筑冲突";
        if (road) return "红线与既有道路冲突";
        return "红线与建筑、保护区或既有道路冲突";
    }

    private static String terrainRejection(LandSuitability.Evaluation value) {
        // A missing evaluation means the chunk has not been analysed yet. Partial coverage is
        // judged by LandSuitability's own minCompleteness; repeating a zero-unknown rule here
        // would reject any chunk that carries the city's own roads and buildings.
        if (value == null || value.profile() == null) return "等待候选区块地形缓存";
        if (value.profile().waterSamples() != 0 || value.profile().lavaSamples() != 0) return "候选地形含水域或岩浆";
        if (!value.ordinary()) return "候选地形禁止普通开发（" + value.reason() + "）";
        return null;
    }

    private boolean intersectsActiveGrading(Rect corridor) {
        var seen = new LinkedHashSet<Integer>();
        for (int z = (corridor.z() - 8) >> 4; z <= (corridor.maxZ() + 8) >> 4; z++) {
            for (int x = (corridor.x() - 8) >> 4; x <= (corridor.maxX() + 8) >> 4; x++) {
                var owner = registry.owner(x, z);
                if (owner != null && seen.add(owner.id) && owner.land.activeGradingOverlaps(corridor)) return true;
            }
        }
        return false;
    }

    private boolean unusedDirection(int city, Point point, Point toward) {
        var node = graph().nodeAt(city, point);
        if (node == null) return true;
        for (var edge : graph().atNode(node.id())) {
            var path = edge.points();
            var next = edge.from() == node.id() ? path.get(1) : path.get(path.size() - 2);
            if (Integer.signum(next.x() - point.x()) == Integer.signum(toward.x() - point.x())
                    && Integer.signum(next.z() - point.z()) == Integer.signum(toward.z() - point.z())) return false;
        }
        return true;
    }

    private boolean allowed(ServerWorld world, CityData city, RoadGrid.Edge edge, int x, int z,
                            Map<Long, LandSuitability.Evaluation> cache, Map<Long, LandSuitability.Evaluation> grades) {
        var owner = registry.owner(x, z);
        if (owner != null && owner != city) return false;
        var value = sample(world, x, z, cache);
        if (!RoadGrid.allowedGround(value, edge, world.getSeaLevel(), registry.rules().land())) return false;
        grades.put(CityData.xzKey(x, z), value);
        return true;
    }

    private static boolean continuous(Map<Long, LandSuitability.Evaluation> cells, int limit) {
        for (var item : cells.entrySet()) {
            int x = CityData.xOf(item.getKey()), z = CityData.zOf(item.getKey());
            var east = cells.get(CityData.xzKey(x + 1, z));
            var south = cells.get(CityData.xzKey(x, z + 1));
            if (!continuous(item.getValue(), east, citysim.TerrainProfile.Direction.EAST, limit)
                    || !continuous(item.getValue(), south, citysim.TerrainProfile.Direction.SOUTH, limit)) return false;
        }
        return true;
    }

    private static boolean continuous(LandSuitability.Evaluation value, LandSuitability.Evaluation next,
                                      citysim.TerrainProfile.Direction direction, int limit) {
        return next == null || citysim.DevelopmentRegion.edgesConnect(value.profile().edge(direction),
                next.profile().edge(direction.opposite()), limit);
    }

    private static Terrain summarize(Map<Long, LandSuitability.Evaluation> values) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, observed = 0;
        double cost = 0;
        for (var value : values.values()) {
            min = Math.min(min, (int) Math.floor(value.profile().minDryHeight()));
            max = Math.max(max, (int) Math.ceil(value.profile().maxDryHeight()));
            cost += value.cost();
            if (value.source() == LandSuitability.Source.OBSERVED) observed++;
        }
        return new Terrain(min, max, cost / Math.max(1, values.size()), observed, values.size() - observed);
    }

    private static Map<Long, LandSuitability.Evaluation> lotTerrain(List<Rect> lots, Map<Long, LandSuitability.Evaluation> samples) {
        var result = new java.util.TreeMap<Long, LandSuitability.Evaluation>();
        for (var lot : lots) {
            for (int z = lot.z() >> 4; z <= lot.maxZ() >> 4; z++) for (int x = lot.x() >> 4; x <= lot.maxX() >> 4; x++) {
                long key = CityData.xzKey(x, z);
                var value = samples.get(key);
                if (value != null) result.put(key, value);
            }
        }
        return result;
    }

    private LandSuitability.Evaluation sample(ServerWorld world, int x, int z, Map<Long, LandSuitability.Evaluation> cache) {
        return sample((cx, cz) -> CityMapTerrain.developmentLand(world, cx, cz, Priority.P1), x, z, cache);
    }

    private static LandSuitability.Evaluation sample(Ground ground, int x, int z, Map<Long, LandSuitability.Evaluation> cache) {
        return sample(ground.sample(), x, z, cache);
    }

    private static LandSuitability.Evaluation sample(java.util.function.BiFunction<Integer, Integer, LandSuitability.Evaluation> source,
                                                     int x, int z, Map<Long, LandSuitability.Evaluation> cache) {
        long chunk = CityData.xzKey(x, z);
        if (!cache.containsKey(chunk)) cache.put(chunk, source.apply(x, z));
        return cache.get(chunk);
    }

    private static boolean inside(ServerWorld world, Rect rect) {
        return world.getWorldBorder().contains(new BlockPos(rect.x(), 0, rect.z()))
                && world.getWorldBorder().contains(new BlockPos(rect.maxX(), 0, rect.maxZ()));
    }

    /** Signals a refused commit. The transaction rolls back and the reason reaches the caller. */
    private static final class Refused extends RuntimeException {
        Refused(String reason) { super(reason, null, false, false); }
    }

    CityRoadNetwork.Result reserve(int city, List<RoadGrid.Edge> edges, List<Segment> reused, List<Rect> lots,
                                          java.util.function.Function<List<Rect>, Terrain> terrain, String reason) {
        // Territory is a hard constraint for committed development. The complete land request is
        // validated before anything is published, so an illegal claim is refused without touching
        // the reservation index, the road graph or the territory.
        var owner = registry.byId(city);
        var required = new LinkedHashSet<Long>();
        for (var edge : edges) for (long key : chunkKeys(edge.footprint())) required.add(key);
        for (var lot : lots) for (long key : chunkKeys(lot)) required.add(key);
        var plan = registry.planDevelopment(owner, required);
        if (plan.refusal() != null) return reject(plan.refusal());

        // The redline lease is reserved before the roads exist, so a competing reservation is
        // detected while the transaction can still be abandoned cleanly.
        var lease = 0L;
        if (!edges.isEmpty()) {
            var claims = edges.stream().map(edge -> claim(city, edge)).toList();
            var held = registry.spaces().reserve(claims, registry.worldCycle() + 1);
            if (held == null) return reject("红线预约冲突");
            lease = held.id();
            if (!registry.spaces().commit(lease)) {
                registry.spaces().cancel(lease);
                return reject("红线提交冲突");
            }
        }
        var added = new ArrayList<Segment>();
        var verified = new ArrayList<RoadFaces.Face>();
        var installed = new ArrayList<Long>();
        List<Long> acquired = List.of();
        try {
            for (var edge : edges) {
                var segment = graph().addOrthogonal(city, edge.a(), edge.b(), edge.spec());
                roadsByCity.computeIfAbsent(city, ignored -> new LinkedHashSet<>()).add(segment.id());
                roadByKey.put(roadKey(city, edge.a(), edge.b()), segment.id());
                added.add(segment);
                registry.roadWorks().register(owner, segment);
            }
            var local = new ArrayList<>(added);
            local.addAll(reused);
            var faces = lots.isEmpty() ? List.<RoadFaces.Face>of() : RoadFaces.detect(local);
            if (faces.size() != lots.size()) throw new Refused("无法验证规划街区围合");
            for (var face : faces) {
                var land = face.interior().stream().flatMap(rect -> lots.stream()
                        .map(lot -> intersection(rect, lot)).filter(java.util.Objects::nonNull)).toList();
                int area = land.stream().mapToInt(rect -> rect.width() * rect.depth()).sum();
                if (area < RoadFaces.MIN_AREA) throw new Refused("经过地形验收的街区面积不足");
                verified.add(new RoadFaces.Face(face.ring(), face.roads(), land, area));
            }
            // The enclosed face can reach further out than its redlines, so its chunks join the
            // same request before any land is published.
            for (var face : verified) required.addAll(chunkKeys(bounds(face.ring())));
            plan = registry.planDevelopment(owner, required);
            if (plan.refusal() != null) throw new Refused(plan.refusal());
            var measured = verified.stream().map(face -> terrain.apply(face.interior())).toList();
            acquired = plan.cells();
            registry.addDevelopmentCells(owner, acquired);
            for (int i = 0; i < verified.size(); i++) {
                long id = nextBlock++;
                installed.add(id);
                install(city, verified.get(i), measured.get(i), id);
            }
        } catch (Refused refusal) {
            rollback(city, owner, edges, added, installed, acquired, lease);
            return reject(refusal.getMessage());
        } catch (RuntimeException failure) {
            rollback(city, owner, edges, added, installed, acquired, lease);
            throw failure;
        }
        registry.markDirty();
        long id = added.isEmpty() ? reused.get(0).id() : added.get(0).id();
        return new CityRoadNetwork.Result(true, id, reason + " · 红线已预约");
    }

    /**
     * Undoes a failed commit in the reverse order of the commit.
     *
     * <p>Blocks leave first, then the land they needed, then the roads and their spatial claims.
     * A rolled back development therefore leaves no half-published state behind.
     */
    private void rollback(int city, CityData owner, List<RoadGrid.Edge> edges, List<Segment> added,
                          List<Long> installed, List<Long> cells, long lease) {
        for (long id : installed) removeBlock(city, id, -1);
        registry.releaseDevelopmentCells(owner, cells);
        for (var edge : added) withdraw(edge, null);
        if (lease != 0) for (var edge : edges) registry.spaces().release(roadKey(city, edge.a(), edge.b()));
    }

    private void removeBlock(int city, long id, long withdrawnRoad) {
        var block = blocks.remove(id);
        if (block == null) return;
        blocksByCity.get(city).remove(id);
        blockOrder.get(city).remove(id);
        blockAreas.merge(city, -(long) block.area(), Long::sum);
        registry.spaces().release(blockKey(city, block.id()));
        var frontier = frontiers.get(city);
        if (frontier != null) frontier.remove(block, withdrawnRoad);
        var layered = layeredGrids.get(city);
        if (layered != null) {
            var span = gridSpan(block, grids.get(city));
            if (span != null) layered.remove(span);
        }
    }

    private static Rect intersection(Rect a, Rect b) {
        if (!a.intersects(b)) return null;
        int x = Math.max(a.x(), b.x()), z = Math.max(a.z(), b.z());
        return new Rect(x, z, Math.min(a.maxX(), b.maxX()) - x + 1, Math.min(a.maxZ(), b.maxZ()) - z + 1);
    }

    private static List<Long> chunkKeys(Rect rect) {
        var keys = new ArrayList<Long>();
        for (int z = rect.z() >> 4; z <= rect.maxZ() >> 4; z++) {
            for (int x = rect.x() >> 4; x <= rect.maxX() >> 4; x++) keys.add(CityData.xzKey(x, z));
        }
        return keys;
    }

    private void install(int city, RoadFaces.Face face, Terrain terrain, long id) {
        var block = new Block(id, city, face.ring(), face.roads(), face.interior(), face.area(), terrain, "AWAITING_PREPARATION");
        // A committed block must lie inside its own territory. Reserve() already acquired the
        // corridor chunks; this guards the enclosed face, whose bounds can reach further out.
        for (long key : chunkKeys(bounds(block.ring()))) {
            if (registry.owner(CityData.xOf(key), CityData.zOf(key)) != registry.byId(city)) {
                throw new IllegalStateException("Street block outside city territory");
            }
        }
        var key = blockKey(city, id);
        if (!registry.spaces().occupy(new Claim(key, SpatialIndex.Role.ZONE, bounds(block.ring())))) {
            throw new IllegalStateException("Unable to index street block");
        }
        blocks.put(id, block);
        blocksByCity.computeIfAbsent(city, ignored -> new LinkedHashSet<>()).add(id);
        blockOrder.computeIfAbsent(city, ignored -> new java.util.TreeSet<>()).add(id);
        blockAreas.merge(city, (long) block.area(), Long::sum);
        indexFrontier(block);
    }

    private void indexFrontier(Block block) {
        var city = registry.byId(block.city());
        if (city == null || !city.isFounded()) return;
        var hall = city.townHallPos();
        frontiers.computeIfAbsent(block.city(), ignored -> new CityStreetFrontier())
                .add(block, new Point(hall.getX(), hall.getY(), hall.getZ()), graph());
        var layered = layeredGrids.get(block.city());
        if (layered != null) {
            var span = gridSpan(block, grids.get(block.city()));
            if (span != null) layered.add(span);
        }
    }

    private void withdraw(Segment edge, ServerWorld world) {
        if (edge.state() == RoadNetwork.State.DELIVERED) graph().withdrawUnbuilt(edge.owner(), edge.id());
        else graph().removePlanned(edge.owner(), edge.id());
        registry.roadWorks().cancel(world, registry.byId(edge.owner()), edge.id());
        var roads = roadsByCity.get(edge.owner());
        if (roads != null) roads.remove(edge.id());
        var key = roadKey(edge.owner(), edge.points().get(0), edge.points().get(1));
        roadByKey.remove(key);
        registry.spaces().release(key);
    }

    public CityRoadNetwork.Result cancel(ServerWorld world, int city, long id) {
        return cancel(city, id, lots -> surveyBlock(world, city, lots), changed -> {
            if (pendingBlocks.size() < 32) pendingBlocks.add(new PendingBlocks(city, changed, world.getTime() + 80, 1));
        }, world);
    }

    CityRoadNetwork.Result cancel(int city, long id, java.util.function.Function<List<Rect>, Terrain> survey) {
        return cancel(city, id, survey, ignored -> {}, null);
    }

    private CityRoadNetwork.Result cancel(int city, long id, java.util.function.Function<List<Rect>, Terrain> survey,
                                         java.util.function.Consumer<Rect> retry, ServerWorld world) {
        if (!roads(city).contains(id)) return reject("未找到该城市的规划道路");
        var edge = graph().segment(id);
        if (edge == null || edge.state() == RoadNetwork.State.CANCELLED) return reject("未找到该城市的规划道路");
        if (edge.state() == RoadNetwork.State.DELIVERED
                && registry.roadWorks().builtOrStarted(registry.byId(city), id))
            return reject("道路已开始或完成实体施工，不能直接取消");
        Rect changed = redline(edge, edge.spec().reserveWidth());
        var affected = localBlocks(city, changed);
        if (affected.stream().anyMatch(b -> registry.byId(city).land.development.used(b.id()) > 0))
            return reject("道路服务于已预约地块，须先取消地块或保留现有通道");
        withdraw(edge, world);
        for (var block : affected) removeBlock(city, block.id(), id);
        if (!affected.isEmpty() && rebuild(city, changed, affected, survey)) retry.accept(changed);
        resetSearch(city);
        registry.markDirty();
        return new CityRoadNetwork.Result(true, id, "道路红线已释放，相邻街区已更新");
    }

    private boolean rebuild(int city, Rect changed, List<Block> prior, java.util.function.Function<List<Rect>, Terrain> survey) {
        Rect local = expand(changed, BLOCK_MARGIN);
        var neighbors = gridIn(city, local);
        var existing = localBlocks(city, changed).stream().map(Block::ring).collect(java.util.stream.Collectors.toSet());
        boolean waiting = false;
        for (var face : RoadFaces.detect(neighbors)) {
            if (!bounds(face.ring()).intersects(changed) || existing.contains(face.ring())) continue;
            var unchanged = prior.stream().filter(b -> b.ring().equals(face.ring())).findFirst().orElse(null);
            var terrain = unchanged != null ? unchanged.terrain() : survey.apply(face.interior());
            if (terrain != null) install(city, face, terrain, unchanged == null ? nextBlock++ : unchanged.id());
            else waiting = true;
        }
        return waiting;
    }

    private Terrain surveyBlock(ServerWorld world, int city, List<Rect> lots) {
        var owner = registry.byId(city);
        if (owner == null) return null;
        var cells = new LinkedHashMap<Long, LandSuitability.Evaluation>();
        for (var lot : lots) if (!knownLand(world, owner, lot, cells, cells)) return null;
        return continuous(cells, registry.rules().land().maxEdgeDifference()) ? summarize(cells) : null;
    }

    private boolean knownLand(ServerWorld world, CityData city, Rect lot, Map<Long, LandSuitability.Evaluation> cache,
                              Map<Long, LandSuitability.Evaluation> cells) {
        for (int z = lot.z() >> 4; z <= lot.maxZ() >> 4; z++) for (int x = lot.x() >> 4; x <= lot.maxX() >> 4; x++) {
            if (!allowed(world, city, null, x, z, cache, cells)) return false;
        }
        return true;
    }

    public CityRoadNetwork.Result upgrade(int city, long id, RoadGrid.Level target) {
        if (!roads(city).contains(id)) return reject("未找到该城市的规划道路");
        var edge = graph().segment(id);
        var next = RoadGrid.upgraded(edge.spec(), target);
        if (next == null) return reject("目标道路超出红线，需要拓宽或改造");
        if (next.level() <= edge.spec().level()) return reject("目标道路等级必须更高");
        if (!next.frontage() && edge.spec().frontage()) return reject("升级会切断临街入口");
        for (long end : new long[]{edge.from(), edge.to()}) {
            Point point = graph().node(end).point();
            for (var peer : graph().atNode(end)) {
                var terminal = peer.from() == end ? peer.points().get(0) : peer.points().get(peer.points().size() - 1);
                if (terminal.y() != point.y() || (peer.legacy() && next.paveWidth() > 1))
                    return reject("既有路口的设计高程或通行空间不足");
            }
        }
        var owner = registry.byId(city);
        if (edge.state() == RoadNetwork.State.DELIVERED) {
            if (!registry.roadWorks().requestUpgrade(owner, edge, target))
                return reject("升级工程已在进行或目标等级无效");
            registry.markDirty();
            return new CityRoadNetwork.Result(true, id, "升级工程已入队，红线、街区与既有实体保持原样");
        }
        if (edge.state() != RoadNetwork.State.PLANNED) return reject("该道路状态不能升级");
        var order = owner == null ? null : owner.harness().city.roadOrder(id);
        if (order != null && order.delivered) return reject("道路已投入，等待逻辑交付后再升级断面");
        if (!graph().upgradePlanned(city, id, next)) return reject("无法升级道路");
        registry.roadWorks().reprice(owner, graph().segment(id));
        registry.markDirty();
        return new CityRoadNetwork.Result(true, id, "内部断面已升级，红线和街区边界保持原样");
    }

    private List<Block> localBlocks(int city, Rect rect) {
        var result = new ArrayList<Block>();
        for (var hit : spaces().query(rect)) {
            var key = hit.claim().key();
            if (key.city() != city || !key.purpose().equals(BLOCK)) continue;
            var block = blocks.get(Long.parseLong(key.ref()));
            if (block != null) result.add(block);
        }
        return result;
    }

    private List<Segment> gridIn(int city, Rect rect) {
        var keys = new LinkedHashSet<SpatialIndex.Key>();
        for (var hit : spaces().query(rect)) if (hit.claim().key().city() == city && hit.claim().key().purpose().equals(ROAD))
            keys.add(hit.claim().key());
        return keys.stream().map(roadByKey::get).filter(java.util.Objects::nonNull).map(graph()::segment)
                .filter(java.util.Objects::nonNull).sorted(Comparator.comparingLong(Segment::id)).toList();
    }

    private List<Segment> legacyIn(int city, Rect rect, int limit) {
        var result = new ArrayList<Segment>();
        for (var hit : spaces().query(rect)) {
            var key = hit.claim().key();
            if (key.city() != city || !key.purpose().equals("road-chunk")) continue;
            for (var segment : graph().legacyGroup(city, Long.parseLong(key.ref()))) {
                if (result.size() >= limit) return result;
                result.add(segment);
            }
        }
        return result;
    }

    /** Redlines of physically completed grid roads, used to keep their pavement out of legacy scans. */
    public List<Rect> builtRedlines(int city, Rect bounds) {
        return gridIn(city, bounds).stream().filter(segment -> segment.sync() == RoadNetwork.Sync.BUILT)
                .map(segment -> redline(segment, segment.spec().reserveWidth())).toList();
    }

    public List<Street> streets(Rect view) {
        return spaces().query(view).stream().map(h -> roadByKey.get(h.claim().key()))
                .filter(java.util.Objects::nonNull).limit(MAX_ROADS_IN_VIEW).map(graph()::segment)
                .filter(java.util.Objects::nonNull).map(this::street).toList();
    }

    public List<BlockDrawing> drawings(Rect view) {
        var result = new ArrayList<BlockDrawing>();
        for (var hit : spaces().query(view)) {
            var key = hit.claim().key();
            if (!key.purpose().equals(BLOCK)) continue;
            var block = blocks.get(Long.parseLong(key.ref()));
            if (block != null) result.add(new BlockDrawing(block.id(), block.city(), block.ring(), block.interior(), block.area(), block.state()));
            if (result.size() == 256) break;
        }
        return List.copyOf(result);
    }

    public List<CityRoadNetwork.End> ends(Rect view, List<Street> streets) {
        var result = new LinkedHashSet<CityRoadNetwork.End>();
        for (var street : streets) {
            for (var point : street.points()) {
                var node = graph().nodeAt(street.city(), point);
                if (!view.contains(point.x(), point.z()) || graph().atNode(node.id()).size() != 1) continue;
                result.add(new CityRoadNetwork.End(point.x(), point.y(), point.z(), street.city()));
            }
        }
        return List.copyOf(result);
    }

    public RoadDetail road(long id) {
        var edge = graph().segment(id);
        if (edge == null || edge.state() == RoadNetwork.State.CANCELLED) return null;
        var related = edge.legacy() ? List.<Long>of() : localBlocks(edge.owner(), redline(edge, edge.spec().reserveWidth()))
                .stream().filter(b -> b.roads().contains(id)).map(Block::id).toList();
        var city = registry.byId(edge.owner());
        var order = city == null ? null : city.harness().city.roadOrder(id);
        var works = registry.roadWorks();
        return new RoadDetail(street(edge), RoadGrid.section(edge.spec()),
                edge.state() == RoadNetwork.State.DELIVERED ? edge.spec().capacity() : 0, related, trait(edge.owner()),
                works.phase(city, edge), works.progress(city, edge), works.blocked(id),
                order == null ? 0 : order.requiredHours, order == null ? 0 : order.paidHours,
                order == null ? 0 : order.timber, order == null ? 0 : order.stone, works.canUpgrade(id));
    }

    public BlockDetail block(long id) {
        var block = blocks.get(id);
        if (block == null) return null;
        int plots = block.interior().stream().mapToInt(r -> (r.width() / 8) * (r.depth() / 8)).sum();
        return new BlockDetail(block, plots, plots - freeLots(block.interior(), plots), trait(block.city()),
                developmentDrawings(bounds(block.ring()), id));
    }

    public Block getBlock(long id) { return blocks.get(id); }

    public long reservedLand(int city) { return blockAreas.getOrDefault(city, 0L); }

    List<CityDevelopment.Drawing> developmentDrawings(Rect view, long block) {
        var result = new ArrayList<CityDevelopment.Drawing>();
        var seen = new LinkedHashSet<SpatialIndex.Key>();
        for (var hit : spaces().query(view)) {
            var key = hit.claim().key();
            if (!key.purpose().equals("building") || !seen.add(key)) continue;
            var city = registry.byId(key.city());
            if (city == null) continue;
            var site = city.land.development.site(Integer.parseInt(key.ref()));
            if (site == null || CityDevelopment.PREPARED.equals(site.state()) || block > 0 && site.block() != block) continue;
            var row = city.land.development.drawing(city.id, site);
            if (!row.state().equals("DELIVERED") && city.land.hasActiveConstruction() && city.land.development.site(site.id()) != null
                    && city.land.constructionMatches(site.id()) && city.land.siteStatus().contains("暂停")) {
                row = new CityDevelopment.Drawing(row.id(), row.city(), row.block(), row.rect(), row.grade(), row.zone(),
                        "BLOCKED", row.cut(), row.fill(), row.earthwork(), city.land.siteStatus(), row.blueprint(), row.rotation());
            }
            result.add(row);
            if (result.size() >= 256) break;
        }
        return List.copyOf(result);
    }

    List<Block> blockBatch(int city, int count) {
        var ids = blockOrder.get(city);
        if (ids == null || ids.isEmpty()) return List.of();
        // Global block IDs avoid walking the complete city for each bounded local slice.
        long first = ids.first(), last = ids.last();
        long offset = Math.floorMod((long) count * CityDevelopment.BLOCK_BATCH, last - first + 1);
        var rows = new ArrayList<Block>();
        for (long id : ids.headSet(last - offset, true).descendingSet()) {
            rows.add(blocks.get(id));
            if (rows.size() >= CityDevelopment.BLOCK_BATCH) return rows;
        }
        for (long id : ids.tailSet(last - offset, false).descendingSet()) {
            rows.add(blocks.get(id));
            if (rows.size() >= CityDevelopment.BLOCK_BATCH) break;
        }
        return rows;
    }

    List<Street> frontage(Block block) {
        return block.roads().stream().map(graph()::segment).filter(java.util.Objects::nonNull)
                .map(this::street).toList();
    }

    private int freeLots(List<Rect> rects, int limit) {
        int available = 0;
        for (var rect : rects) {
            for (int z = rect.z(); z + 7 <= rect.maxZ(); z += 8) for (int x = rect.x(); x + 7 <= rect.maxX(); x += 8) {
                if (spaces().query(new Rect(x, z, 8, 8)).stream().noneMatch(h -> switch (h.claim().role()) {
                    case BUILDING, ROAD, PLAYER_PROTECTED -> true;
                    default -> false;
                }) && ++available >= limit) return available;
            }
        }
        return available;
    }

    private static Rect bounds(List<Point> points) {
        int x = points.stream().mapToInt(Point::x).min().orElseThrow(), z = points.stream().mapToInt(Point::z).min().orElseThrow();
        return new Rect(x, z, points.stream().mapToInt(Point::x).max().orElseThrow() - x + 1,
                points.stream().mapToInt(Point::z).max().orElseThrow() - z + 1);
    }

    private static Rect expand(Rect rect, int n) {
        return new Rect(rect.x() - n, rect.z() - n, rect.width() + n * 2, rect.depth() + n * 2);
    }

    private static Rect redline(Segment edge, int width) {
        var points = edge.points();
        var rect = bounds(points);
        return new Rect(rect.x() - (width - 1) / 2, rect.z() - (width - 1) / 2,
                rect.width() + width - 1, rect.depth() + width - 1);
    }

    private Street street(Segment edge) {
        boolean straight = edge.points().size() == 2;
        var city = registry.byId(edge.owner());
        return new Street(edge.id(), edge.owner(), edge.points(), edge.spec().paveWidth(), edge.spec().reserveWidth(),
                RoadGrid.section(edge.spec()).lanes(), edge.spec().id(), edge.state().name(),
                straight ? redline(edge, edge.spec().paveWidth()) : null, straight ? redline(edge, edge.spec().reserveWidth()) : null,
                registry.roadWorks().phase(city, edge));
    }

    private final Map<SpatialIndex.Key, Long> roadByKey = new HashMap<>();

    private static SpatialIndex.Key roadKey(int city, Point a, Point b) {
        if (a.x() > b.x() || a.x() == b.x() && a.z() > b.z()) { var swap = a; a = b; b = swap; }
        return new SpatialIndex.Key(city, a.x() + "/" + a.y() + "/" + a.z() + "/" + b.x() + "/" + b.z(), ROAD);
    }

    private static SpatialIndex.Key blockKey(int city, long id) {
        return new SpatialIndex.Key(city, Long.toString(id), BLOCK);
    }

    private static Claim claim(int city, RoadGrid.Edge edge) {
        return new Claim(roadKey(city, edge.a(), edge.b()), SpatialIndex.Role.ROAD,
                SpatialIndex.Corridor.redline(List.of(waypoint(edge.a()), waypoint(edge.b())), edge.spec().reserveWidth()),
                SpatialIndex.Vertical.ALL, List.of(junction(city, edge.a()), junction(city, edge.b())));
    }

    private static SpatialIndex.Waypoint waypoint(Point p) { return new SpatialIndex.Waypoint(p.x(), p.y(), p.z()); }

    private static SpatialIndex.Junction junction(int city, Point p) {
        return new SpatialIndex.Junction("local-road/" + city + "/" + new BlockPos(p.x(), p.y(), p.z()).asLong(),
                new Rect(p.x() - 31, p.z() - 31, 64, 64), p.y());
    }

    private CityRoadNetwork.Result defer(Ground ground, CityData city, long ticks, String reason) {
        retryAt.put(city.id, ground.tick() + ticks);
        return reject(reason);
    }

    private static CityRoadNetwork.Result reject(String reason) { return new CityRoadNetwork.Result(false, 0, reason); }

    Save snapshot() {
        return new Save(nextBlock, roadsByCity.values().stream().flatMap(Set::stream).sorted().toList(), List.copyOf(blocks.values()),
                traits.entrySet().stream().map(e -> new Settings(e.getKey(), e.getValue())).toList(), List.copyOf(testCities),
                grids.entrySet().stream().map(e -> new GridSetting(e.getKey(), e.getValue().originX(), e.getValue().originZ(),
                        e.getValue().spacingX(), e.getValue().spacingZ(), e.getValue().redlineX(), e.getValue().redlineZ(),
                        layeredGrids.containsKey(e.getKey()))).toList());
    }

    void restore(Save saved) {
        if (saved == null) return;
        nextBlock = saved.nextBlock();
        testCities.addAll(saved.testCities());
        for (var settings : saved.settings()) traits.put(settings.city(), settings.trait());
        for (var grid : saved.grids()) {
            grids.put(grid.city(), new citysim.PlanningGrid(grid.originX(), grid.originZ(), grid.spacingX(),
                    grid.spacingZ(), grid.redlineX(), grid.redlineZ()));
            if (grid.strict()) layeredGrids.put(grid.city(), new LayeredGridFrontier());
        }
        for (long id : saved.roads()) {
            var segment = graph().segment(id);
            if (segment == null || segment.legacy() || segment.state() == RoadNetwork.State.CANCELLED || segment.points().size() != 2)
                throw new IllegalArgumentException("无效的城市规划道路");
            var key = roadKey(segment.owner(), segment.points().get(0), segment.points().get(1));
            roadByKey.put(key, id);
            roadsByCity.computeIfAbsent(segment.owner(), ignored -> new LinkedHashSet<>()).add(id);
        }
        for (var block : saved.blocks()) {
            if (block.id() < 1 || block.id() >= nextBlock || block.roads().stream().anyMatch(id -> !roads(block.city()).contains(id)))
                throw new IllegalArgumentException("无效的城市街区");
            blocks.put(block.id(), block);
            blocksByCity.computeIfAbsent(block.city(), ignored -> new LinkedHashSet<>()).add(block.id());
            blockOrder.computeIfAbsent(block.city(), ignored -> new java.util.TreeSet<>()).add(block.id());
            blockAreas.merge(block.city(), (long) block.area(), Long::sum);
            indexFrontier(block);
        }
    }
}
