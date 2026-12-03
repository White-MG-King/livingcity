package citysim;

import java.util.List;
import java.util.Set;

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
        for (var direction : RoadNetwork.Direction.values()) {
            var draft = RoadGrid.draft(ANCHOR, direction, trait, trait.spacing(), true);
            check(draft != null && draft.edges().size() == 9 && draft.lots().size() == 2, "Two-block grid");
            var graph = new RoadNetwork();
            var roads = insert(graph, draft);
            var faces = RoadFaces.detect(roads);
            check(faces.size() == 2, "Only the two smallest faces should count");
            check(faces.stream().allMatch(f -> f.interior().size() == 1)
                    && Set.copyOf(faces.stream().flatMap(f -> f.interior().stream()).toList()).equals(Set.copyOf(draft.lots())),
                    "Redline and enclosed geometry disagree after rotation");
            var outlet = graph.nodeAt(1, draft.outlet());
            check(graph.atNode(outlet.id()).size() == 1, "Missing expansion outlet");
            check(!graph.connected(roads.get(0).from(), outlet.id()), "Planned roads were added to traffic");
        }
        for (var level : RoadGrid.Level.values()) {
            var spec = RoadGrid.spec(level);
            var section = RoadGrid.section(spec);
            check(section.totalWidth() == spec.reserveWidth() && section.pavedWidth() == spec.paveWidth(), "Section sums");
        }
        var wider = new RoadGrid.Trait(trait.style(), 40, 97, 50, 25, 1, 75, 100, 60);
        var overprovisioned = RoadGrid.draft(ANCHOR, RoadNetwork.Direction.EAST, wider, 40, false).edges().get(0).spec();
        var upgrade = RoadGrid.upgraded(overprovisioned, RoadGrid.Level.LOCAL);
        check(upgrade != null && upgrade.reserveWidth() == overprovisioned.reserveWidth() && upgrade.paveWidth() > overprovisioned.paveWidth(), "Internal upgrade");
        check(RoadGrid.upgraded(overprovisioned, RoadGrid.Level.COLLECTOR) == null, "Out-of-line upgrade");
        var radial = new RoadGrid.Trait(RoadGrid.Style.RADIAL, 40, 97, 50, 25, 1, 75, 100, 60);
        check(RoadGrid.draft(ANCHOR, RoadNetwork.Direction.EAST, radial, 40, false).edges().isEmpty(), "Unimplemented style was used");
        var strategic = new RoadGrid.Trait(trait.style(), 24, 5, 50, 100, 2, 75, 100, 60);
        check(RoadGrid.draft(ANCHOR, RoadNetwork.Direction.EAST, strategic, 24, false) == null, "Redline left an unusable block");

        var edge = new RoadGrid.Edge(ANCHOR, new RoadNetwork.Point(-20, 64, 63), RoadGrid.spec(RoadGrid.Level.ALLEY));
        var flat = new TerrainProfile(0, 0, 256, 0, 0, 0, 64, 64, 64, 0, java.util.Map.of());
        var steep = new TerrainProfile(.65, 0, 256, 0, 0, 0, 64, 56, 72, 4, java.util.Map.of());
        var incomplete = new TerrainProfile(0, 0, 255, 0, 0, 1, 64, 64, 64, 0, java.util.Map.of());
        var water = new TerrainProfile(0, 0, 240, 16, 0, 0, 64, 64, 64, 0, java.util.Map.of());
        check(allowed(flat, "plains", edge), "Flat terrain rejected");
        check(!allowed(flat, "jagged_peaks", edge), "Snowy mountain admitted");
        check(!allowed(steep, "plains", edge), "Excessive road grade admitted");
        check(!allowed(incomplete, "plains", edge) && !allowed(water, "plains", edge), "Unknown cells or water admitted");
        check(!RoadGrid.allowedGround(null, edge, 63, LandSuitability.Settings.defaults()), "Unknown terrain treated as land");
        System.out.println("ROAD GRID PASS: four rotations, elementary blocks, preserved outlets, widths and upgrades, terrain restrictions, no traffic before delivery");
    }

    private static boolean allowed(TerrainProfile land, String biome, RoadGrid.Edge edge) {
        var settings = LandSuitability.Settings.defaults();
        var value = LandSuitability.evaluate(land, LandSuitability.Source.SEED, biome, 1, 63, LandSuitability.Usage.ORDINARY, settings);
        return RoadGrid.allowedGround(value, edge, 63, settings);
    }

    private static List<RoadNetwork.Segment> insert(RoadNetwork graph, RoadGrid.Draft draft) {
        return draft.edges().stream().map(edge -> graph.addOrthogonal(1, edge.a(), edge.b(), edge.spec())).toList();
    }

    private static void benchmark() {
        // Warm the same fixed 9-segment and 36-segment fixtures before timing the half-edge query.
        var trait = RoadGrid.Trait.standard();
        var graph = new RoadNetwork();
        var roads = new java.util.ArrayList<RoadNetwork.Segment>();
        for (int i = 0; i < 4; i++) {
            var start = new RoadNetwork.Point(120 * i, 64, 0);
            roads.addAll(insert(graph, RoadGrid.draft(start, RoadNetwork.Direction.NORTH, trait, 32, true)));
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
