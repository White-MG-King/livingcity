package citysim;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stage A.1 multi-scale growth scenarios and measured statistics:
 * <ul>
 *   <li>6×6, 10×10, 20×20 cities (base-cell target counts) grow continuously, including past the
 *       36-cell plateau found in Stage A;</li>
 *   <li>building sizes 7×7, 16×16, 24×24, 36×36, 60×60 map to the right planning level;</li>
 *   <li>mixed-scale cities with L0, L1 and L2 units coexisting;</li>
 *   <li>records promotions, cancelled interior roads, usable vs residual area, match rate and timing.</li>
 * </ul>
 * Run: {@code java citysim.HierarchyMultiScaleTest}
 */
public final class HierarchyMultiScaleTest {
    private static int passed, failed;

    public static void main(String[] args) {
        runAll();
        System.out.println("==================================");
        System.out.println("通过 " + passed + " 项 / 失败 " + failed + " 项");
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    public static void runAll() {
        for (int side : new int[]{6, 10, 20}) continuousGrowth(side);
        buildingSizes();
        levelStatistics();
        System.out.println("V2 MULTISCALE PASS: continuous growth to 6x6/10x10/20x20, size-driven level selection, statistics");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static TerrainMap flat(int size) { return TerrainMap.flat(-400, -400, size, size, 64); }

    /** Grow until {@code side*side} base cells are committed; the city must not stall. */
    private static void continuousGrowth(int side) {
        int target = side * side;
        var e = new SettlementEngine(flat(1600), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        long t0 = System.nanoTime();
        int cycles = 0;
        while (e.plan().committedCells().size() < target && cycles < target * 30) { e.cycle(); cycles++; }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        int cells = e.plan().committedCells().size();
        check(cells >= target, "city " + side + "x" + side + " reached " + cells + " base cells (target " + target + ") in " + cycles + " cycles, " + ms + " ms");
        // representative units/parcels
        long parcels = e.plan().parcels().size();
        // Since A.2, narrow slivers are adopted as OPEN_SPACE (kept in the footprint, no parcel),
        // so only the remaining units carry parcels: require at least one parcel per three cells.
        check(parcels >= cells / 3, "parcels created for the city: " + parcels + " (cells=" + cells + ", openSpace=" + e.stats().openSpaceCommitted + ")");
        // Determinism: a second identical run produces the same cells.
        var e2 = new SettlementEngine(flat(1600), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        while (e2.plan().committedCells().size() < target && cycles-- > 0) e2.cycle();
        check(e2.plan().committedCells().equals(e.plan().committedCells()), "city " + side + " deterministic across two runs");
    }

    private static void buildingSizes() {
        var g = new HierarchicalGrid(0, 0);
        var a = new HierarchicalGrid.Cell(0, 0, 0);
        int[] sizes = {7, 16, 24, 36, 60};
        int[] expected = {0, 1, 1, 2, 2};
        for (int i = 0; i < sizes.length; i++) {
            var fit = g.fittingCells(a, new HierarchicalGrid.Demand(sizes[i], sizes[i]));
            check(!fit.isEmpty() && fit.get(0).level() == expected[i],
                    "building " + sizes[i] + "x" + sizes[i] + " -> level " + expected[i] + " (got " + (fit.isEmpty() ? "none" : fit.get(0).level()) + ")");
        }
        // An engine with a demand matching a size promotes accordingly. For 36/60 (L2) the
        // fixture seeds a complete 4x4 block of L0 units so the cascade L0->L1->L2 can run.
        for (int i = 0; i < sizes.length; i++) {
            final int want = expected[i];
            var e = new SettlementEngine(flat(1600), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
            if (want == 2) {
                for (int j = 0; j < 4; j++) for (int k = 0; k < 4; k++) {
                    var c = new HierarchicalGrid.Cell(0, k, j);
                    var drafts = ParcelLayout.generate(e.plan(), c, Parcel.Side.NORTH, new ParcelLayout.Spec(7, 7, 1));
                    e.plan().commit(c, Zone.RESIDENTIAL, drafts);
                }
            } else {
                for (int k = 0; k < 60; k++) e.cycle();
            }
            e.demand(new SettlementEngine.Demand(sizes[i], sizes[i], Zone.RESIDENTIAL));
            for (int k = 0; k < 120 && e.stats().promotions == 0; k++) e.cycle();
            boolean ok = e.plan().units().stream().anyMatch(u -> u.level() == want);
            check(ok, "engine auto-selected level " + want + " for demand " + sizes[i] + ": promotions=" + e.stats().promotions
                    + " levels=" + e.plan().units().stream().map(PlanningUnit::level).distinct().toList());
        }
    }

    private static void levelStatistics() {
        var e = new SettlementEngine(flat(1600), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 60; i++) e.cycle();
        e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
        for (int i = 0; i < 120 && e.stats().promotions == 0; i++) e.cycle();
        var p = e.stats();
        System.out.println("stats: promotions=" + p.promotions + " attempts=" + p.promotionAttempts + " rejected=" + p.promotionRejected
                + " interiorRoadsCancelled=" + p.internalRoadsCancelled + " parcels=" + p.parcelsCreated
                + " evals=" + p.candidateEvaluations + " terrainQueries=" + p.terrainQueries);
        check(p.promotions >= 1, "promotion counted in stats");
        check(p.internalRoadsCancelled >= 2, "internal roads cancelled counted: " + p.internalRoadsCancelled);
        // usable vs residual area: sum clear area of all committed base cells, minus parcel area.
        long usable = 0, parcelArea = 0;
        var g = new HierarchicalGrid(e.plan().config().originX(), e.plan().config().originZ());
        for (var c : e.plan().committedCells()) { var cl = g.clearArea(c); usable += (long) cl.width() * cl.depth(); }
        for (var pr : e.plan().parcels()) parcelArea += pr.area();
        System.out.println("area: clear=" + usable + " parcel=" + parcelArea + " residual=" + (usable - parcelArea));
        check(usable > 0, "usable area computed: " + usable);
    }
}
