package citysim;

/**
 * Stage A.1 benchmark: cost of growth with and without hierarchical promotion, and the cost of
 * the promotion itself. Pure logical, no Minecraft.
 *
 * <p>Reported:
 * <ul>
 *   <li>for each target city size (cells), wall time, candidate evaluations, terrain queries;</li>
 *   <li>promotion transaction cost (time for one {@code Promotion.promote} and parcels regen);</li>
 *   <li>post-promotion state: units by level, cancelled interior roads, parcels.</li>
 * </ul>
 */
public final class HierarchyPromotionBenchmark {
    public static void main(String[] args) {
        System.out.println("=== v2 hierarchical promotion benchmark (pure logical) ===");
        System.out.println("scenario,target_cells,base_cells,units,promotions,interior_roads_cancelled,parcels,cycles_ms_total,cycles_ms_avg,terrain_queries,evals,promote_ms");
        for (int target : new int[]{20, 36, 60, 100, 200, 400}) {
            runBaseline(target);
        }
        runWithDemandAfterGrowth(60, 24);
        runWithDemandAfterGrowth(100, 24);
        runSeededCascade(36);
        runSeededCascade(60);
        System.out.println("done");
    }

    private static void runBaseline(int target) {
        var e = new SettlementEngine(TerrainMap.flat(-400, -400, 1600, 1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        long t0 = System.nanoTime();
        int cycles = 0;
        while (e.plan().committedCells().size() < target && cycles < target * 30) { e.cycle(); cycles++; }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        var s = e.stats();
        System.out.printf("baseline(no demand),%d,%d,%d,%d,%d,%d,%d,%.3f,%d,%d,%d%n", target, e.plan().committedCells().size(),
                e.plan().unitCount(), s.promotions, s.internalRoadsCancelled, e.plan().parcels().size(), ms,
                cycles == 0 ? 0.0 : (double) ms / cycles, s.terrainQueries, s.candidateEvaluations, 0);
    }

    private static void runWithDemandAfterGrowth(int grown, int building) {
        var e = new SettlementEngine(TerrainMap.flat(-400, -400, 1600, 1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < grown; i++) e.cycle();
        e.demand(new SettlementEngine.Demand(building, building, Zone.RESIDENTIAL));
        long t0 = System.nanoTime();
        int cycles = 0;
        while (e.stats().promotions == 0 && cycles < 200) { e.cycle(); cycles++; }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        var s = e.stats();
        System.out.printf("demand%dafter%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%d,%d,%d%n", building, grown, grown, e.plan().committedCells().size(),
                e.plan().unitCount(), s.promotions, s.internalRoadsCancelled, e.plan().parcels().size(), ms,
                cycles == 0 ? 0.0 : (double) ms / cycles, s.terrainQueries, s.candidateEvaluations, ms);
    }

    /** Seeded full 4x4 L0 fixture, demand 36 or 60: measures the cascade cost (5 promotions incl. 4 L1s). */
    private static void runSeededCascade(int building) {
        var e = new SettlementEngine(TerrainMap.flat(-400, -400, 1600, 1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int j = 0; j < 4; j++) for (int k = 0; k < 4; k++) {
            var c = new HierarchicalGrid.Cell(0, k, j);
            var drafts = ParcelLayout.generate(e.plan(), c, Parcel.Side.NORTH, new ParcelLayout.Spec(7, 7, 1));
            e.plan().commit(c, Zone.RESIDENTIAL, drafts);
        }
        e.demand(new SettlementEngine.Demand(building, building, Zone.RESIDENTIAL));
        long t0 = System.nanoTime();
        e.cycle();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        var s = e.stats();
        System.out.printf("seeded4x4,demand%d,%d,%d,%d,%d,%d,%d,%.3f,%.3f,%d,%d,%d%n", building, e.plan().committedCells().size(),
                e.plan().unitCount(), s.promotions, s.internalRoadsCancelled, e.plan().parcels().size(), ms, (double) ms, ms / (double) Math.max(1, s.commits),
                s.terrainQueries, s.candidateEvaluations, ms);
    }
}
