package citysim;

/**
 * Stage A.3 / A3-6 regression: the real-terrain sample (extracted from a generated world) is
 * replayed through {@link SettlementEngine} and the A3-1 audit. It pins the observed behaviour:
 * with the strict per-column slope check (maxLocalSlope 4) the real origin cell is rejected and
 * no cell within the 256x256 sample passes the clear-area check.
 *
 * <p>The fixture is a small CSV (x,z,y,surface) committed under {@code sim/src/citysim/data/}
 * so the test is self-contained; it is a top-block sample of the actual world (see
 * docs/v2-spatial-planning-stage-a3-real-terrain.md).
 */
public final class RealTerrainTest {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        try {
            run();
        } catch (Throwable t) {
            failed++;
            System.out.println("  [FAIL] exception: " + t);
            t.printStackTrace(System.out);
        }
        System.out.println("==================================");
        System.out.println("pass " + passed + " / fail " + failed);
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static TerrainMap load(java.nio.file.Path csv) throws Exception {
        var map = new TerrainMap(-5000, -5000, 10000, 10000);
        try (var r = java.nio.file.Files.newBufferedReader(csv, java.nio.charset.StandardCharsets.UTF_8)) {
            String line = r.readLine();
            while ((line = r.readLine()) != null) {
                if (line.isBlank()) continue;
                var p = line.split(",");
                if (p.length < 4 || p[2].isEmpty()) continue;
                int x = Integer.parseInt(p[0]), z = Integer.parseInt(p[1]), y = Integer.parseInt(p[2]);
                TerrainSample s = switch (p[3]) {
                    case "WATER" -> TerrainSample.water(y);
                    case "LAVA" -> TerrainSample.lava(y);
                    default -> TerrainSample.dry(y);
                };
                map.put(x, z, s);
            }
        }
        return map;
    }

    private static void run() throws Exception {
        var csv = java.nio.file.Path.of("sim/src/citysim/data/terrain-sample.csv");
        var terrain = load(csv);
        var rules = SettlementEngine.Rules.defaults();
        check(rules.foundation().maxLocalSlope() == 4, "default maxLocalSlope is 4");
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), rules);
        for (int i = 0; i < 5; i++) e.cycle();
        check(e.plan().committedCells().isEmpty(), "real terrain default origin: no cell commits within 5 cycles (strict slope rejects)");
        check(e.stats().rejected + e.stats().deferred >= 1, "origin candidate is not accepted (rejected=" + e.stats().rejected + " deferred=" + e.stats().deferred + ")");
        // The clear area of the origin cell has relief and violations under the default limit.
        var clear = e.plan().clearArea(new HierarchicalGrid.Cell(0, 0, 0));
        int steep = 0, maxDiff = 0;
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            var s = terrain.at(x, z);
            if (s == null) continue;
            var w = terrain.at(x - 1, z);
            if (w != null && w.y() != null) maxDiff = Math.max(maxDiff, Math.abs(s.y() - w.y()));
            var n = terrain.at(x, z - 1);
            if (n != null && n.y() != null) maxDiff = Math.max(maxDiff, Math.abs(s.y() - n.y()));
            if (w != null && w.y() != null && Math.abs(s.y() - w.y()) > 4) steep++;
            if (n != null && n.y() != null && Math.abs(s.y() - n.y()) > 4) steep++;
        }
        check(steep > 0, "origin clear area has columns steeper than maxLocalSlope 4 (steep=" + steep + ")");
        check(maxDiff > 4, "real terrain local relief exceeds slope limit (" + maxDiff + ")");
        // Relaxing the limit would change the verdict: that is a parameter decision, not made here.
        var relaxed = new SettlementEngine(terrain, new SettlementEngine.Territory(),
                new SettlementEngine.Rules(new SteppedFoundation.Limits(6, 4, 3, maxDiff + 64), rules.parcels()));
        for (int i = 0; i < 3; i++) relaxed.cycle();
        check(relaxed.stats().terrainQueries > 0, "a relaxed slope limit does query terrain (probe: queries=" + relaxed.stats().terrainQueries + ")");
    }
}
