package com.livingcity.data;

import citysim.LandSuitability;
import citysim.RoadFaces;
import citysim.RoadGrid;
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
    private static final int MAX_ROADS_PER_CITY = 512;
    private static final int ANCHOR_LIMIT = 4;
    private static final int MAX_CANDIDATES = 8;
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
    public record BlockDetail(Block block, int surveyedLots, int occupiedLots, RoadGrid.Trait trait) {}
    public record Street(long id, int city, List<Point> points, int width, int reserveWidth, int travelWidth,
                         String level, String state, Rect paved, Rect redline) {}
    public record RoadDetail(Street road, RoadGrid.Section section, int capacity, List<Long> blocks, RoadGrid.Trait trait) {}
    record Settings(int city, RoadGrid.Trait trait) {}
    record Save(long nextBlock, List<Long> roads, List<Block> blocks, List<Settings> settings) {}
    private record Anchor(Point point, Direction direction, boolean legacy) {}
    private record Review(RoadGrid.Draft draft, Map<Long, LandSuitability.Evaluation> terrain, double score) {}
    private record CandidateId(Point point, Direction direction) {}
    private record PendingBlocks(int city, Rect changed, long retryAt, int tries) {}

    private final CityRegistry registry;
    private final Map<Integer, RoadGrid.Trait> traits = new LinkedHashMap<>();
    private final Map<Integer, LinkedHashSet<Long>> roadsByCity = new HashMap<>();
    private final Map<Integer, LinkedHashSet<Long>> blocksByCity = new HashMap<>();
    private final Map<Long, Block> blocks = new LinkedHashMap<>();
    private final Map<Integer, Long> retryAt = new HashMap<>();
    private final java.util.ArrayDeque<PendingBlocks> pendingBlocks = new java.util.ArrayDeque<>();
    private long nextBlock = 1;

    CityGridPlanning(CityRegistry registry) { this.registry = registry; }

    public RoadGrid.Trait trait(int city) { return traits.getOrDefault(city, RoadGrid.Trait.standard()); }
    public void configure(int city, RoadGrid.Trait trait) {
        if (registry.byId(city) == null) throw new IllegalArgumentException("未知城市");
        traits.put(city, java.util.Objects.requireNonNull(trait));
        retryAt.remove(city);
        registry.markDirty();
    }

    private RoadNetwork graph() { return registry.roadNetwork().graph(); }
    private SpatialIndex spaces() { return registry.spaces().index(); }
    private Set<Long> roads(int city) { return roadsByCity.getOrDefault(city, new LinkedHashSet<>()); }
    private Set<Long> blocks(int city) { return blocksByCity.getOrDefault(city, new LinkedHashSet<>()); }

    void tick(ServerWorld world, CityData city, long deadline) {
        var pending = pendingBlocks.peek();
        if (pending != null && pending.retryAt() <= world.getTime() && System.nanoTime() < deadline) {
            pendingBlocks.remove();
            if (rebuild(pending.city(), pending.changed(), List.of(), lots -> surveyBlock(world, pending.city(), lots))
                    && pending.tries() < 4) {
                pendingBlocks.add(new PendingBlocks(pending.city(), pending.changed(), world.getTime() + 80, pending.tries() + 1));
            }
        }
        if (world.getTime() < retryAt.getOrDefault(city.id, 0L) || System.nanoTime() >= deadline) return;
        plan(world, city, deadline);
    }

    public CityRoadNetwork.Result plan(ServerWorld world, CityData city, long deadline) {
        if (!city.isFounded() || city.land.hallMissing || world != world.getServer().getOverworld())
            return reject("当前城市不能规划道路");
        var trait = trait(city.id);
        if (trait.style() != RoadGrid.Style.ORTHOGONAL) return defer(world, city, 200, "该规划风格尚未实现");
        if (roads(city.id).size() + 9 > MAX_ROADS_PER_CITY)
            return defer(world, city, 1200, "城市规划路段达到上限");

        var ledger = city.harness().city;
        int missing = Math.max(0, ledger.population - ledger.totalBeds());
        int wanted = Math.min(MAX_FREE_LOTS, Math.max((missing + 3) / 4,
                ledger.activeProject != null && ledger.activeProject.targetId < 0 ? 1 : 0));
        if (wanted == 0) return defer(world, city, 100, "当前没有新增土地需求");
        int reserve = (wanted * trait.expansionReserve() + 199) / 200;
        int needed = Math.min(MAX_FREE_LOTS, wanted + reserve);
        int previous = 0;
        for (long id : blocks(city.id)) {
            if (System.nanoTime() >= deadline) return defer(world, city, 20, "等待规划预算");
            previous += freeLots(blocks.get(id).interior(), needed - previous);
            if (previous >= needed) return defer(world, city, 100, "已有足够待整备街区");
        }

        var cache = new HashMap<Long, LandSuitability.Evaluation>();
        var options = anchors(world, city, cache);
        Review best = null;
        int checked = 0;
        for (int spacing : new int[] { trait.spacing(), Math.max(24, trait.spacing() - 8) }) {
            for (var anchor : options) {
                if (checked++ >= MAX_CANDIDATES) break;
                if (System.nanoTime() >= deadline) break;
                var draft = RoadGrid.draft(anchor.point(), anchor.direction(), trait, spacing, anchor.legacy());
                if (draft == null) continue;
                var review = review(world, city, draft, trait, cache, deadline);
                if (review != null && (best == null || review.score() > best.score())) best = review;
            }
        }
        if (best == null) return defer(world, city, 80, "等待合适的连续地形、路口或空闲红线");
        var terrain = best.terrain();
        var accepted = reserveDistrict(city.id, best.draft(), lots -> summarize(lotTerrain(lots, terrain)));
        retryAt.put(city.id, world.getTime() + (accepted.accepted() ? 160 : 80));
        return accepted;
    }

    private List<Anchor> anchors(ServerWorld world, CityData city, Map<Long, LandSuitability.Evaluation> cache) {
        var hall = city.townHallPos();
        var result = new LinkedHashMap<CandidateId, Anchor>();
        var ids = List.copyOf(roads(city.id));
        for (int i = ids.size() - 1, checks = 0; i >= 0 && result.size() < ANCHOR_LIMIT && checks < 48; i--, checks++) {
            var edge = graph().segment(ids.get(i));
            if (edge == null || edge.spec().reserveWidth() == 1) continue;
            extend(result, edge, edge.from(), false);
            extend(result, edge, edge.to(), false);
        }
        if (!result.isEmpty()) return result.values().stream().limit(ANCHOR_LIMIT).toList();
        var around = new Rect(hall.getX() - 24, hall.getZ() - 24, 49, 49);
        for (var edge : legacyIn(city.id, around, 96)) {
            if (result.size() >= 2) break;
            extend(result, edge, edge.from(), true);
            extend(result, edge, edge.to(), true);
        }
        for (var direction : Direction.values()) {
            if (result.size() >= ANCHOR_LIMIT) break;
            int x = hall.getX() + 9 * direction.dx, z = hall.getZ() + 9 * direction.dz;
            var value = sample(world, x >> 4, z >> 4, cache);
            if (value == null || !value.ordinary() || value.profile().waterSamples() != 0) continue;
            var point = new Point(x, (int) Math.round(value.profile().meanDryHeight()), z);
            result.putIfAbsent(new CandidateId(point, direction), new Anchor(point, direction, true));
        }
        return List.copyOf(result.values());
    }

    private void extend(Map<CandidateId, Anchor> result, Segment edge, long end, boolean legacy) {
        if (graph().atNode(end).size() != 1) return;
        var point = graph().node(end).point();
        var points = edge.points();
        Point neighbor = end == edge.from() ? points.get(1) : points.get(points.size() - 2);
        int dx = Integer.signum(point.x() - neighbor.x()), dz = Integer.signum(point.z() - neighbor.z());
        for (var forward : Direction.values()) {
            if (dx != forward.dx || dz != forward.dz) continue;
            for (int turn : new int[]{0, 1, 3}) {
                var direction = Direction.values()[(forward.ordinal() + turn) % 4];
                result.putIfAbsent(new CandidateId(point, direction), new Anchor(point, direction, legacy));
            }
        }
    }

    private Review review(ServerWorld world, CityData city, RoadGrid.Draft draft, RoadGrid.Trait trait,
                          Map<Long, LandSuitability.Evaluation> cache, long deadline) {
        var claims = new ArrayList<Claim>();
        var grades = new LinkedHashMap<Long, LandSuitability.Evaluation>();
        for (var edge : draft.edges()) {
            if (System.nanoTime() >= deadline) return null;
            var bounds = RoadGrid.redline(edge.a(), edge.b(), edge.spec().reserveWidth());
            if (!inside(world, bounds)) return null;
            if (!unusedDirection(city.id, edge.a(), edge.b()) || !unusedDirection(city.id, edge.b(), edge.a())) return null;
            for (var block : localBlocks(city.id, bounds)) {
                if (block.interior().stream().anyMatch(bounds::intersects)) return null;
            }
            for (int z = bounds.z() >> 4; z <= bounds.maxZ() >> 4; z++) for (int x = bounds.x() >> 4; x <= bounds.maxX() >> 4; x++) {
                if (!allowed(world, city, edge, x, z, cache, grades)) return null;
            }
            if (intersectsActiveGrading(bounds)) return null;
            claims.add(claim(city.id, edge));
        }
        if (!spaces().check(claims).available()) return null;
        int free = 0;
        for (var lot : draft.lots()) {
            for (int z = lot.z() >> 4; z <= lot.maxZ() >> 4; z++) for (int x = lot.x() >> 4; x <= lot.maxX() >> 4; x++) {
                if (!allowed(world, city, null, x, z, cache, grades)) return null;
            }
            int available = freeLots(List.of(lot), MAX_FREE_LOTS);
            if (available == 0) return null;
            free += available;
        }
        if (!continuous(grades, registry.rules().land().maxEdgeDifference())) return null;
        var terrain = summarize(grades);
        double gross = draft.lots().stream().mapToLong(r -> (long) r.width() * r.depth()).sum();
        double footprint = draft.edges().stream().mapToLong(e -> {
            var area = RoadGrid.redline(e.a(), e.b(), e.spec().reserveWidth());
            return (long) area.width() * area.depth();
        }).sum();
        double score = free * (1 + trait.enclosure() / 100.0) + gross * trait.expansionReserve() / 50_000.0
                - footprint * trait.compactness() / 100_000.0 - terrain.meanCost() * (1 + trait.terrainAdaptation() / 10.0);
        return new Review(draft, Map.copyOf(grades), score);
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
        long chunk = CityData.xzKey(x, z);
        if (!cache.containsKey(chunk)) cache.put(chunk, CityMapTerrain.developmentLand(world, x, z, Priority.P1));
        return cache.get(chunk);
    }

    private static boolean inside(ServerWorld world, Rect rect) {
        return world.getWorldBorder().contains(new BlockPos(rect.x(), 0, rect.z()))
                && world.getWorldBorder().contains(new BlockPos(rect.maxX(), 0, rect.maxZ()));
    }

    CityRoadNetwork.Result reserveDistrict(int city, RoadGrid.Draft draft, Terrain terrain) {
        return reserveDistrict(city, draft, ignored -> terrain);
    }

    private CityRoadNetwork.Result reserveDistrict(int city, RoadGrid.Draft draft, java.util.function.Function<List<Rect>, Terrain> terrain) {
        if (draft.edges().isEmpty()) return reject("没有可预约路段");
        var claims = draft.edges().stream().map(edge -> claim(city, edge)).toList();
        var lease = registry.spaces().reserve(claims, registry.worldCycle() + 1);
        if (lease == null) return reject("红线预约冲突");
        if (!registry.spaces().commit(lease.id())) {
            registry.spaces().cancel(lease.id());
            return reject("红线提交冲突");
        }
        var added = new ArrayList<Segment>();
        for (var edge : draft.edges()) {
            var segment = graph().addOrthogonal(city, edge.a(), edge.b(), edge.spec());
            roadsByCity.computeIfAbsent(city, ignored -> new LinkedHashSet<>()).add(segment.id());
            roadByKey.put(roadKey(city, edge.a(), edge.b()), segment.id());
            added.add(segment);
        }
        var faces = RoadFaces.detect(added);
        if (faces.size() != draft.lots().size()) {
            for (var edge : added) withdraw(edge);
            return reject("无法验证规划街区围合");
        }
        for (var face : faces) install(city, face, terrain.apply(face.interior()), nextBlock++);
        registry.markDirty();
        return new CityRoadNetwork.Result(true, added.get(0).id(), "正交路网已预约，街区待整备");
    }

    private void install(int city, RoadFaces.Face face, Terrain terrain, long id) {
        var block = new Block(id, city, face.ring(), face.roads(), face.interior(), face.area(), terrain, "AWAITING_PREPARATION");
        var key = blockKey(city, id);
        if (!registry.spaces().occupy(new Claim(key, SpatialIndex.Role.ZONE, bounds(block.ring())))) {
            throw new IllegalStateException("Unable to index street block");
        }
        blocks.put(id, block);
        blocksByCity.computeIfAbsent(city, ignored -> new LinkedHashSet<>()).add(id);
    }

    private void withdraw(Segment edge) {
        graph().removePlanned(edge.owner(), edge.id());
        roadsByCity.get(edge.owner()).remove(edge.id());
        var key = roadKey(edge.owner(), edge.points().get(0), edge.points().get(1));
        roadByKey.remove(key);
        registry.spaces().release(key);
    }

    public CityRoadNetwork.Result cancel(ServerWorld world, int city, long id) {
        return cancel(city, id, lots -> surveyBlock(world, city, lots), changed -> {
            if (pendingBlocks.size() < 32) pendingBlocks.add(new PendingBlocks(city, changed, world.getTime() + 80, 1));
        });
    }

    CityRoadNetwork.Result cancel(int city, long id, java.util.function.Function<List<Rect>, Terrain> survey) {
        return cancel(city, id, survey, ignored -> {});
    }

    private CityRoadNetwork.Result cancel(int city, long id, java.util.function.Function<List<Rect>, Terrain> survey,
                                         java.util.function.Consumer<Rect> retry) {
        if (!roads(city).contains(id)) return reject("未找到该城市的规划道路");
        var edge = graph().segment(id);
        Rect changed = redline(edge, edge.spec().reserveWidth());
        var affected = localBlocks(city, changed);
        withdraw(edge);
        for (var block : affected) {
            blocks.remove(block.id());
            blocksByCity.get(city).remove(block.id());
            registry.spaces().release(blockKey(city, block.id()));
        }
        if (!affected.isEmpty() && rebuild(city, changed, affected, survey)) retry.accept(changed);
        retryAt.remove(city);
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
        if (!graph().upgradePlanned(city, id, next)) return reject("无法升级道路");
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

    public List<Street> streets(Rect view) {
        return spaces().query(view).stream().map(h -> roadByKey.get(h.claim().key()))
                .filter(java.util.Objects::nonNull).limit(MAX_ROADS_IN_VIEW).map(graph()::segment)
                .map(CityGridPlanning::street).toList();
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
        return new RoadDetail(street(edge), RoadGrid.section(edge.spec()),
                edge.state() == RoadNetwork.State.DELIVERED ? edge.spec().capacity() : 0, related, trait(edge.owner()));
    }

    public BlockDetail block(long id) {
        var block = blocks.get(id);
        if (block == null) return null;
        int plots = block.interior().stream().mapToInt(r -> (r.width() / 8) * (r.depth() / 8)).sum();
        return new BlockDetail(block, plots, plots - freeLots(block.interior(), plots), trait(block.city()));
    }

    public Block getBlock(long id) { return blocks.get(id); }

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

    private static Street street(Segment edge) {
        boolean straight = edge.points().size() == 2;
        return new Street(edge.id(), edge.owner(), edge.points(), edge.spec().paveWidth(), edge.spec().reserveWidth(),
                RoadGrid.section(edge.spec()).lanes(), edge.spec().id(), edge.state().name(),
                straight ? redline(edge, edge.spec().paveWidth()) : null, straight ? redline(edge, edge.spec().reserveWidth()) : null);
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

    private CityRoadNetwork.Result defer(ServerWorld world, CityData city, long ticks, String reason) {
        retryAt.put(city.id, world.getTime() + ticks);
        return reject(reason);
    }

    private static CityRoadNetwork.Result reject(String reason) { return new CityRoadNetwork.Result(false, 0, reason); }

    Save snapshot() {
        return new Save(nextBlock, roadsByCity.values().stream().flatMap(Set::stream).sorted().toList(), List.copyOf(blocks.values()),
                traits.entrySet().stream().map(e -> new Settings(e.getKey(), e.getValue())).toList());
    }

    void restore(Save saved) {
        if (saved == null) return;
        nextBlock = saved.nextBlock();
        for (var settings : saved.settings()) traits.put(settings.city(), settings.trait());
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
        }
    }
}
