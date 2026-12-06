package citysim;

import java.util.List;

/** Geometry and terrain checks shared by the server-side grid planner. */
public final class RoadGridTest {
    private static final RoadNetwork.Point ANCHOR = new RoadNetwork.Point(-47, 64, 63);

    private RoadGridTest() {}

    public static void main(String[] args) {
        run();
        if (args.length > 0 && args[0].equals("benchmark")) benchmark();
    }

    static void run() {
        var trait = RoadGrid.Trait.standard();
        var street = RoadGrid.growthStreet(trait, false);
        for (var direction : RoadNetwork.Direction.values()) {
            for (boolean left : new boolean[]{false, true}) {
                var patch = RoadGrowth.seed(ANCHOR, direction, 32, 32, 8, true, left, street, RoadNetwork.Spec.basic());
                var graph = new RoadNetwork();
                var roads = insert(graph, patch.added());
                var faces = RoadFaces.detect(roads);
                check(roads.size() == 5 && faces.size() == 1 && faces.get(0).interior().equals(List.of(patch.land())),
                        "One street-facing block has different geometry after rotation");
                check(graph.atNode(graph.nodeAt(1, ANCHOR).id()).size() == 1, "Missing access to the first block");
                check(!graph.connected(roads.get(0).from(), graph.nodeAt(1, ANCHOR).id()), "Planned roads were added to traffic");
            }
        }
        infill(street);
        for (var level : RoadGrid.Level.values()) {
            var spec = RoadGrid.spec(level);
            var section = RoadGrid.section(spec);
            check(section.totalWidth() == spec.reserveWidth() && section.pavedWidth() == spec.paveWidth(), "Section sums");
        }
        var wider = new RoadGrid.Trait(trait.style(), 40, 97, 50, 25, 1, 75, 100, 60);
        var overprovisioned = RoadGrid.growthStreet(wider, false);
        var upgrade = RoadGrid.upgraded(overprovisioned, RoadGrid.Level.LOCAL);
        check(upgrade != null && upgrade.reserveWidth() == overprovisioned.reserveWidth() && upgrade.paveWidth() > overprovisioned.paveWidth(), "Internal upgrade");
        check(RoadGrid.upgraded(overprovisioned, RoadGrid.Level.COLLECTOR) == null, "Out-of-line upgrade");
        var strategic = new RoadGrid.Trait(trait.style(), 24, 5, 50, 100, 2, 75, 100, 60);
        var wide = RoadGrid.growthStreet(strategic, true);
        check(RoadGrowth.seed(ANCHOR, RoadNetwork.Direction.EAST, 24, 24, 8, true, false, wide, wide) == null,
                "Redline left an unusable block");

        var edge = new RoadGrid.Edge(ANCHOR, new RoadNetwork.Point(-20, 64, 63), RoadGrid.spec(RoadGrid.Level.ALLEY));
        var flat = new TerrainProfile(0, 0, 256, 0, 0, 0, 64, 64, 64, 0, java.util.Map.of());
        var steep = new TerrainProfile(.65, 0, 256, 0, 0, 0, 64, 56, 72, 4, java.util.Map.of());
        // 255/256 = 99.6% coverage clears minCompleteness (0.875); only the classifier may reject it.
        var incomplete = new TerrainProfile(0, 0, 255, 0, 0, 1, 64, 64, 64, 0, java.util.Map.of());
        // 160/256 = 62.5% coverage is genuinely below minCompleteness and must stay rejected.
        var sparse = new TerrainProfile(0, 0, 160, 0, 0, 96, 64, 64, 64, 0, java.util.Map.of());
        var water = new TerrainProfile(0, 0, 240, 16, 0, 0, 64, 64, 64, 0, java.util.Map.of());
        var lake = new TerrainProfile(0, 0, 200, 56, 0, 0, 64, 64, 64, 0, java.util.Map.of());
        check(allowed(flat, "plains", edge), "Flat terrain rejected");
        check(!allowed(flat, "jagged_peaks", edge), "Snowy mountain admitted");
        check(!allowed(steep, "plains", edge), "Excessive road grade admitted");
        check(allowed(incomplete, "plains", edge), "A single unknown column blocked an otherwise complete chunk");
        check(!allowed(sparse, "plains", edge), "Insufficient coverage admitted");
        check(!allowed(water, "plains", edge) && !allowed(lake, "plains", edge), "Water admitted");
        check(!RoadGrid.allowedGround(null, edge, 63, LandSuitability.Settings.defaults()), "Unknown terrain treated as land");
        System.out.println("ROAD GRID PASS: rotated seed geometry, chained shared sides, duplicate prevention, terrain, width and grade constraints");
    }

    private static boolean allowed(TerrainProfile land, String biome, RoadGrid.Edge edge) {
        var settings = LandSuitability.Settings.defaults();
        var value = LandSuitability.evaluate(land, LandSuitability.Source.SEED, biome, 1, 63, LandSuitability.Usage.ORDINARY, settings);
        return RoadGrid.allowedGround(value, edge, 63, settings);
    }

    private static List<RoadNetwork.Segment> insert(RoadNetwork graph, List<RoadGrid.Edge> edges) {
        return edges.stream().map(edge -> graph.addOrthogonal(1, edge.a(), edge.b(), edge.spec())).toList();
    }

    private static void infill(RoadNetwork.Spec street) {
        var northWest = new RoadNetwork.Point(0, 64, 0);
        var centre = new RoadNetwork.Point(16, 64, 0);
        var northEast = new RoadNetwork.Point(32, 64, 0);
        var southWest = new RoadNetwork.Point(0, 64, 32);
        var southEast = new RoadNetwork.Point(32, 64, 32);
        var graph = new RoadNetwork();
        var existing = insert(graph, List.of(new RoadGrid.Edge(northWest, centre, street),
                new RoadGrid.Edge(centre, northEast, street), new RoadGrid.Edge(northWest, southWest, street),
                new RoadGrid.Edge(northEast, southEast, street)));
        var patch = RoadGrowth.rectangle(northWest, northEast, RoadNetwork.Direction.SOUTH, 32, street, existing);
        check(patch != null && patch.form() == RoadGrowth.Form.INFILL && patch.reused().equals(List.of(existing.get(0),
                existing.get(1), existing.get(3), existing.get(2))) && patch.added().size() == 1,
                "A gap with three existing sides should add exactly one road");
        var link = patch.added().get(0);
        check(link.a().equals(southWest) && link.b().equals(southEast), "The new road failed to link the two existing axes");
        var joined = new java.util.ArrayList<>(existing);
        joined.addAll(insert(graph, patch.added()));
        var faces = RoadFaces.detect(joined);
        check(faces.size() == 1 && faces.get(0).interior().equals(List.of(patch.land())), "Chained boundary did not form one face");
        var complete = RoadGrowth.rectangle(northWest, northEast, RoadNetwork.Direction.SOUTH, 32, street, joined);
        check(complete != null && complete.added().isEmpty() && complete.reused().size() == 5,
                "A complete existing boundary requested a duplicate road");
    }

    /** Historical nine-edge shape for testing saved roads, never passed to automatic planning. */
    public record LegacyPair(List<RoadGrid.Edge> edges, List<SpatialIndex.Rect> lots, RoadNetwork.Point outlet) {}
    public static LegacyPair historicPair(RoadNetwork.Point anchor, RoadGrid.Trait trait) {
        var east = RoadNetwork.Direction.EAST;
        var south = RoadNetwork.Direction.SOUTH;
        var north = RoadNetwork.Direction.NORTH;
        var middle = RoadGrowth.move(anchor, east, 8);
        var far = RoadGrowth.move(middle, east, trait.spacing());
        var northNear = RoadGrowth.move(middle, north, trait.spacing());
        var southNear = RoadGrowth.move(middle, south, trait.spacing());
        var northFar = RoadGrowth.move(far, north, trait.spacing());
        var southFar = RoadGrowth.move(far, south, trait.spacing());
        var outlet = RoadGrowth.move(far, east, 8);
        var street = RoadGrid.growthStreet(trait, false);
        var centreStreet = RoadGrid.growthStreet(trait, true);
        var roads = List.of(new RoadGrid.Edge(northNear, middle, street), new RoadGrid.Edge(middle, southNear, street),
                new RoadGrid.Edge(northFar, far, street), new RoadGrid.Edge(far, southFar, street),
                new RoadGrid.Edge(northNear, northFar, street), new RoadGrid.Edge(southNear, southFar, street),
                new RoadGrid.Edge(middle, far, centreStreet), new RoadGrid.Edge(anchor, middle, RoadNetwork.Spec.basic()),
                new RoadGrid.Edge(far, outlet, street));
        var faces = RoadFaces.detect(insert(new RoadNetwork(), roads));
        check(faces.size() == 2, "Historical fixture geometry changed");
        return new LegacyPair(roads, faces.stream().flatMap(face -> face.interior().stream()).toList(), outlet);
    }

    private static void benchmark() {
        // Warm the same fixed 9-segment and 36-segment fixtures before timing the half-edge query.
        var trait = RoadGrid.Trait.standard();
        var graph = new RoadNetwork();
        var roads = new java.util.ArrayList<RoadNetwork.Segment>();
        for (int i = 0; i < 4; i++) {
            var start = new RoadNetwork.Point(120 * i, 64, 0);
            roads.addAll(insert(graph, historicPair(start, trait).edges()));
        }
        for (int count : new int[]{9, 36}) {
            var local = List.copyOf(roads.subList(0, count));
            for (int i = 0; i < 600; i++) RoadFaces.detect(local);
            var thread = java.lang.management.ManagementFactory.getThreadMXBean();
            var stats = thread instanceof com.sun.management.ThreadMXBean extended && extended.isThreadAllocatedMemoryEnabled() ? extended : null;
            long id = Thread.currentThread().getId();
            long memory = stats == null ? -1 : stats.getThreadAllocatedBytes(id);
            int iterations = 2000, checksum = 0;
            long start = System.nanoTime();
            for (int i = 0; i < iterations; i++) checksum += RoadFaces.detect(local).size();
            long ns = System.nanoTime() - start;
            long bytes = stats == null ? -1 : (stats.getThreadAllocatedBytes(id) - memory) / iterations;
            check(checksum == iterations * count / 9 * 2, "Benchmark geometry changed");
            System.out.printf(java.util.Locale.ROOT, "ROAD FACES %d segments: %.3f ms/pass, %.0f passes/s, %d B/pass, faces=%d%n",
                    count, ns / (1_000_000.0 * iterations), iterations * 1e9 / ns, bytes, checksum / iterations);
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
