package com.livingcity.data;

import citysim.LandSuitability;
import citysim.RoadNetwork;
import citysim.RoadNetwork.Candidate;
import citysim.RoadNetwork.Direction;
import citysim.RoadNetwork.Point;
import citysim.SpatialIndex;
import citysim.TerrainWorkQueue.Priority;
import com.livingcity.web.CityMapTerrain;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Server-thread adapter. CityLand retains ownership of actual paving and its resources. */
public final class CityRoadNetwork {
    public record Result(boolean accepted, long segmentId, String reason) {}
    public record Drawing(long id, int city, List<Point> points, int width, String state) {}
    public record End(int x, int y, int z, int city) {}
    public record View(List<Drawing> roads, List<End> ends) {}

    record Held(long segment, int city, long demand, long reservation, long expires) {}
    record Demand(int city, long id) {}
    record Save(RoadNetwork.Snapshot graph, List<Held> held, List<Demand> handled, RoadNetwork.Spec spec) {}
    private record Dirty(int city, long chunk) {}
    private record Attempt(long demand, List<Candidate> candidates, long retryAt) {}
    private record Link(Point a, Point b) {}

    private static final int LENGTH = 16;
    private static final int MAX_CANDIDATES = 4;
    private static final int MAX_ACTIVE = 64;
    private static final int HOLD_CYCLES = 24;
    private static final Comparator<Point> POINTS =
            Comparator.comparingInt(Point::x).thenComparingInt(Point::z).thenComparingInt(Point::y);

    private final CityRegistry registry;
    private RoadNetwork graph = new RoadNetwork();
    private RoadNetwork.Spec spec = RoadNetwork.Spec.basic();
    private final Map<Long, Held> held = new LinkedHashMap<>();
    private final Map<Integer, Long> handled = new HashMap<>();
    private final Map<Integer, Attempt> attempts = new HashMap<>();
    private final Set<Dirty> dirty = new LinkedHashSet<>();
    private int cursor;

    CityRoadNetwork(CityRegistry registry) { this.registry = registry; }

    public RoadNetwork.Spec spec() { return spec; }

    public void configure(RoadNetwork.Spec updated) {
        spec = java.util.Objects.requireNonNull(updated);
        registry.markDirty();
    }

    void roadChanged(CityData city, long key) {
        dirty.add(new Dirty(city.id, key));
        for (long neighbour : citysim.CityFrontier.neighbors(key)) dirty.add(new Dirty(city.id, neighbour));
    }

    void flushLegacy(int groups) {
        for (int i = 0; i < groups && !dirty.isEmpty(); i++) {
            var iterator = dirty.iterator();
            Dirty job = iterator.next();
            iterator.remove();
            CityData city = registry.byId(job.city());
            if (city == null) continue;
            var points = new ArrayList<Point>();
            for (BlockPos pos : city.land.roadPoints(job.chunk())) points.add(point(pos));
            var around = new HashSet<>(points);
            for (long neighbour : citysim.CityFrontier.neighbors(job.chunk())) {
                for (BlockPos pos : city.land.roadPoints(neighbour)) around.add(point(pos));
            }
            var contacts = new HashSet<Point>();
            for (var point : around) {
                var node = graph.nodeAt(city.id, point);
                if (node != null && graph.atNode(node.id()).stream().anyMatch(s -> s.state() == RoadNetwork.State.PLANNED)) {
                    contacts.add(point);
                }
            }
            if (graph.replaceLegacy(city.id, job.chunk(), legacyLines(points, around, contacts))) registry.markDirty();
        }
    }

    public void tick(ServerWorld world) {
        flushLegacy(2);
        for (Held plan : List.copyOf(held.values())) {
            CityData city = registry.byId(plan.city());
            if (plan.expires() <= registry.worldCycle() || city == null || city.land.roadDemand(city) != plan.demand()) {
                cancel(plan.city(), plan.segment());
            }
        }
        var cities = List.copyOf(registry.cities());
        if (cities.isEmpty()) return;
        CityData city = cities.get(Math.floorMod(cursor++, cities.size()));
        registry.gridPlanning().tick(world, city, CityMapTerrain.workDeadline(world.getServer(), 4));
    }

    public Result plan(ServerWorld world, CityData city) {
        if (!city.isFounded() || world != world.getServer().getOverworld()) return rejected("当前城市不能规划道路");
        long demand = city.land.roadDemand(city);
        if (demand < 0) return rejected("当前没有待建设需求");
        for (Held existing : held.values()) if (existing.city() == city.id) {
            return new Result(false, existing.segment(), "已有待物化道路");
        }
        if (held.size() >= MAX_ACTIVE) return rejected("道路预约达到上限");
        if (handled.getOrDefault(city.id, -1L) == demand) return rejected("已为本次建设需求分析道路");
        long now = world.getTime();
        var samples = new HashMap<Long, RoadNetwork.Ground>();
        RoadNetwork.Terrain terrain = (x, z) -> {
            long key = CityData.xzKey(x >> 4, z >> 4);
            if (!samples.containsKey(key)) samples.put(key, roadGround(world, city, x, z));
            var ground = samples.get(key);
            if (!world.getWorldBorder().contains(new BlockPos(x, 0, z))) return new RoadNetwork.Ground(0, false, 0, 0);
            return ground;
        };
        Attempt attempt = attempts.get(city.id);
        if (attempt == null || attempt.demand() != demand) {
            var candidates = candidates(city, terrain);
            if (candidates.isEmpty()) return rejected("等待已知地面或可延伸端点");
            attempt = new Attempt(demand, candidates, now);
            attempts.put(city.id, attempt);
        }
        if (now < attempt.retryAt()) return rejected("等待道路地形分析");
        var budget = new RoadNetwork.Budget(MAX_CANDIDATES, MAX_CANDIDATES * LENGTH, LENGTH, 80);
        var proposal = graph.propose(city.id, spec, attempt.candidates(), budget, terrain,
                plan -> registry.spaces().index().check(claim(plan, demand)).available());
        if (proposal.plan() == null) {
            if (proposal.reason() == RoadNetwork.Reason.UNKNOWN) attempts.put(city.id, new Attempt(demand, attempt.candidates(), now + 40));
            else finishAttempt(city.id, demand);
            return rejected(reason(proposal.reason()));
        }
        long expires = registry.worldCycle() + HOLD_CYCLES;
        var reservation = registry.spaces().reserve(List.of(claim(proposal.plan(), demand)), expires);
        if (reservation == null) {
            finishAttempt(city.id, demand);
            return rejected(reason(RoadNetwork.Reason.SPACE));
        }
        var segment = graph.addPlan(proposal.plan());
        if (segment == null) {
            registry.spaces().cancel(reservation.id());
            attempts.remove(city.id);
            return rejected("道路端点已变化");
        }
        held.put(segment.id(), new Held(segment.id(), city.id, demand, reservation.id(), expires));
        finishAttempt(city.id, demand);
        registry.markDirty();
        return new Result(true, segment.id(), "道路规划已预约，等待物化");
    }

    public Result cancel(int cityId, long segmentId) {
        Held plan = held.get(segmentId);
        if (plan == null || plan.city() != cityId || !graph.cancel(cityId, segmentId)) return rejected("未找到该城市的道路预约");
        held.remove(segmentId);
        registry.spaces().cancel(plan.reservation());
        registry.markDirty();
        return new Result(true, segmentId, "道路预约已取消");
    }

    private void finishAttempt(int city, long demand) {
        handled.put(city, demand);
        attempts.remove(city);
        registry.markDirty();
    }

    private List<Candidate> candidates(CityData city, RoadNetwork.Terrain terrain) {
        var hall = city.townHallPos();
        var ends = graph.extensionEnds(city.id);
        if (ends.isEmpty()) {
            var root = new ArrayList<Candidate>();
            for (Direction direction : Direction.values()) {
                final int x = hall.getX() + 2 * direction.dx, z = hall.getZ() + 2 * direction.dz;
                var sample = terrain.at(x, z);
                if (sample == null || !sample.roadAllowed() || Math.abs(sample.y() - (hall.getY() - 1)) > 2) continue;
                var access = graph.seedAccess(city.id, new Point(x, sample.y(), z));
                root.add(new Candidate(access.id(), direction, LENGTH));
            }
            if (!root.isEmpty()) registry.markDirty();
            return List.copyOf(root);
        }
        var end = ends.stream().max(Comparator.comparingLong(node -> Math.abs((long) hall.getX() - node.point().x())
                + Math.abs((long) hall.getZ() - node.point().z()))).orElseThrow();
        var result = new ArrayList<Candidate>();
        for (Direction direction : Direction.values()) result.add(new Candidate(end.id(), direction, LENGTH));
        return List.copyOf(result);
    }

    private RoadNetwork.Ground roadGround(ServerWorld world, CityData city, int x, int z) {
        int chunkX = x >> 4, chunkZ = z >> 4;
        var owner = registry.owner(chunkX, chunkZ);
        if (owner != null && owner != city) return new RoadNetwork.Ground(0, false, 0, 0);
        var observed = CityMapTerrain.developmentLand(world, chunkX, chunkZ, Priority.P1);
        if (observed == null || observed.profile() == null) return null;
        var profile = observed.profile();
        var road = LandSuitability.evaluate(profile, observed.source(), observed.biome(), observed.revision(),
                world.getSeaLevel(), LandSuitability.Usage.ROAD, registry.rules().land());
        // Only genuinely unanalysed chunks wait. Partial coverage is judged by minCompleteness in
        // the classifier, so a chunk the city has already built on must not block road growth.
        if (road.classification() == LandSuitability.Classification.UNKNOWN
                && observed.profile().unknownSamples() >= 256) return null;
        boolean allowed = road.reason() == LandSuitability.Reason.SPECIAL_USE && profile.waterSamples() == 0;
        if (!allowed) return new RoadNetwork.Ground(0, false, 0, 0);
        int minX = Math.floorDiv(chunkX, 8) * 8, minZ = Math.floorDiv(chunkZ, 8) * 8;
        var area = CityMapTerrain.developmentRegion(world, minX, minZ, 8, 8);
        var region = area == null ? null : area.regionAt(new citysim.DevelopmentRegion.Cell(chunkX, chunkZ));
        return new RoadNetwork.Ground((int) Math.round(profile.meanDryHeight()), true,
                region == null ? 0 : region.area(), profile.grade());
    }

    private static SpatialIndex.Claim claim(RoadNetwork.Plan plan, long demand) {
        var points = plan.points().stream().map(p -> new SpatialIndex.Waypoint(p.x(), p.y(), p.z())).toList();
        var junctions = new ArrayList<SpatialIndex.Junction>();
        junctions.add(junction(plan.owner(), plan.points().get(0), plan.spec().reserveWidth()));
        var end = plan.points().get(plan.points().size() - 1);
        if (plan.target() != null) junctions.add(junction(plan.owner(), end, plan.spec().reserveWidth()));
        var key = new SpatialIndex.Key(plan.owner(), Long.toString(demand), "network-road");
        return new SpatialIndex.Claim(key, SpatialIndex.Role.ROAD,
                new SpatialIndex.Corridor(points, (plan.spec().reserveWidth() - 1) / 2), SpatialIndex.Vertical.ALL, junctions);
    }

    private static SpatialIndex.Junction junction(int city, Point p, int reserveWidth) {
        int half = (reserveWidth - 1) / 2;
        return new SpatialIndex.Junction("local-road/" + city + "/" + new BlockPos(p.x(), p.y(), p.z()).asLong(),
                new SpatialIndex.Rect(p.x() - half, p.z() - half, reserveWidth, reserveWidth), p.y());
    }

    public View view(int x, int z, int width, int depth) {
        if (width < 1 || depth < 1 || width > 64 || depth > 64) throw new IllegalArgumentException("道路视野范围无效");
        var roads = new ArrayList<Drawing>();
        var ends = new LinkedHashSet<End>();
        var nearby = new SpatialIndex.Rect((x - 1) * 16, (z - 1) * 16, (width + 2) * 16, (depth + 2) * 16);
        for (var hit : registry.spaces().index().query(nearby)) {
            var key = hit.claim().key();
            if (!key.purpose().equals("road-chunk")) continue;
            for (var segment : graph.legacyGroup(key.city(), Long.parseLong(key.ref()))) {
                if (!inView(segment.points(), x, z, width, depth)) continue;
                roads.add(new Drawing(segment.id(), segment.owner(), segment.points(), segment.spec().paveWidth(), segment.state().name()));
                for (long id : new long[]{segment.from(), segment.to()}) {
                    Point p = graph.node(id).point();
                    if (inView(List.of(p), x, z, width, depth) && graph.atNode(id).size() == 1) ends.add(new End(p.x(), p.y(), p.z(), key.city()));
                }
                if (roads.size() == 2048) return new View(List.copyOf(roads), List.copyOf(ends));
            }
        }
        for (var lease : held.values()) {
            var segment = graph.segment(lease.segment());
            if (segment != null && inView(segment.points(), x, z, width, depth))
                roads.add(new Drawing(segment.id(), segment.owner(), segment.points(), segment.spec().paveWidth(), segment.state().name()));
        }
        return new View(List.copyOf(roads), List.copyOf(ends));
    }

    private static boolean inView(List<Point> points, int x, int z, int width, int depth) {
        Point before = points.get(0);
        for (Point point : points) {
            if (Math.min(before.x() >> 4, point.x() >> 4) < (long) x + width
                    && Math.max(before.x() >> 4, point.x() >> 4) >= x
                    && Math.min(before.z() >> 4, point.z() >> 4) < (long) z + depth
                    && Math.max(before.z() >> 4, point.z() >> 4) >= z) return true;
            before = point;
        }
        return false;
    }

    private static Result rejected(String reason) { return new Result(false, 0, reason); }

    private static String reason(RoadNetwork.Reason reason) {
        return switch (reason) {
            case NO_ENDPOINT, NO_CANDIDATES -> "未找到可延伸端点";
            case BUDGET -> "道路超过候选或工程预算";
            case UNKNOWN -> "等待道路地形分析";
            case ROAD_TERRAIN -> "道路地形不适用";
            case GRADE -> "道路纵坡或挖填超过上限";
            case SPACE -> "道路走廊与现有占用冲突";
            case AVAILABLE -> "可规划";
        };
    }

    NbtCompound write() {
        return RoadNetworkSave.write(new Save(graph.snapshot(), List.copyOf(held.values()),
                handled.entrySet().stream().map(e -> new Demand(e.getKey(), e.getValue())).toList(), spec));
    }

    void read(NbtCompound data) {
        var saved = RoadNetworkSave.read(data);
        if (saved != null) {
            graph = new RoadNetwork(saved.graph());
            spec = saved.spec();
            for (Held plan : saved.held()) {
                var segment = graph.segment(plan.segment());
                boolean reservation = registry.spaces().index().reservations().stream().anyMatch(r -> r.id() == plan.reservation());
                if (segment == null || segment.owner() != plan.city() || segment.state() != RoadNetwork.State.PLANNED) {
                    throw new IllegalArgumentException("Invalid saved road plan");
                }
                if (reservation && plan.expires() > registry.worldCycle()) held.put(plan.segment(), plan);
                else graph.cancel(plan.city(), plan.segment());
            }
            for (Demand demand : saved.handled()) handled.put(demand.city(), demand.id());
        }
        for (CityData city : registry.cities()) for (long key : city.land.roadChunks()) roadChanged(city, key);
        for (var edge : graph.segments()) if (edge.legacy()) dirty.add(new Dirty(edge.owner(), edge.legacyGroup()));
    }

    RoadNetwork graph() { return graph; }

    static List<List<Point>> legacyLines(List<Point> local, Set<Point> measured, Set<Point> forced) {
        Map<Point, Set<Point>> neighbours = new HashMap<>();
        for (Point p : local) for (Direction dir : Direction.values()) for (int dy = -1; dy <= 1; dy++) {
            Point other = new Point(p.x() + dir.dx, p.y() + dy, p.z() + dir.dz);
            if (!measured.contains(other)) continue;
            boolean sameChunk = p.x() >> 4 == other.x() >> 4 && p.z() >> 4 == other.z() >> 4;
            if (!sameChunk && POINTS.compare(p, other) > 0) continue;
            neighbours.computeIfAbsent(p, ignored -> new HashSet<>()).add(other);
            neighbours.computeIfAbsent(other, ignored -> new HashSet<>()).add(p);
        }
        var stops = new HashSet<>(forced);
        var result = new ArrayList<List<Point>>();
        for (var entry : neighbours.entrySet()) {
            Point p = entry.getKey();
            if (entry.getValue().size() != 2 || entry.getValue().stream()
                    .anyMatch(q -> p.x() >> 4 != q.x() >> 4 || p.z() >> 4 != q.z() >> 4)) stops.add(p);
        }
        Set<Link> walked = new HashSet<>();
        var ordered = neighbours.keySet().stream().sorted(POINTS).toList();
        for (Point p : ordered) if (stops.contains(p)) walk(p, neighbours, stops, walked, result);
        for (Point p : ordered) if (!stops.contains(p)) walk(p, neighbours, stops, walked, result);
        return List.copyOf(result);
    }

    private static void walk(Point start, Map<Point, Set<Point>> neighbours, Set<Point> stops, Set<Link> walked,
                             List<List<Point>> result) {
        for (Point neighbour : neighbours.get(start).stream().sorted(POINTS).toList()) {
            if (!walked.add(link(start, neighbour))) continue;
            var path = new ArrayList<Point>();
            path.add(start);
            Point previous = start, current = neighbour;
            while (true) {
                path.add(current);
                if (stops.contains(current) || current.equals(start)) break;
                var candidates = neighbours.get(current);
                Point next = null;
                for (Point candidate : candidates) if (!candidate.equals(previous)) { next = candidate; break; }
                if (next == null || !walked.add(link(current, next))) break;
                previous = current;
                current = next;
            }
            var compressed = new ArrayList<Point>();
            compressed.add(path.get(0));
            for (int i = 1; i + 1 < path.size(); i++) {
                Point a = path.get(i - 1), b = path.get(i), c = path.get(i + 1);
                if (2 * b.x() != a.x() + c.x() || 2 * b.y() != a.y() + c.y() || 2 * b.z() != a.z() + c.z()) compressed.add(b);
            }
            compressed.add(path.get(path.size() - 1));
            result.add(List.copyOf(compressed));
        }
    }

    private static Link link(Point a, Point b) { return POINTS.compare(a, b) <= 0 ? new Link(a, b) : new Link(b, a); }
    private static Point point(BlockPos p) { return new Point(p.getX(), p.getY(), p.getZ()); }
}
