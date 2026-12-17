package citysim;

import java.util.Locale;

/**
 * Stage A.3 / A3-4: reproducible performance study of the prototype planner (pure logical).
 * Warm, repeated runs at several city sizes; per-cycle latency, candidate scans, memory
 * allocation estimates, and the scaling exponent. No Minecraft; not in-game MSPT.
 */
public final class PerformanceStudy {
    public record Size(int side, int warmCycles, int measuredCycles) {}

    public static void main(String[] args) {
        System.out.println("side,warm_ms,measured_ms,warm_avg_ms,cold_avg_ms,cycles,evals_per_cycle,terrain_q_per_cycle,mem_hit_per_cycle,alloc_per_cycle_kb");
        for (int side : new int[]{20, 36, 50, 70, 100}) {
            var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
            int target = side * side;
            // warm: run to target on this instance
            long w0 = System.nanoTime();
            for (int i = 0; i < target; i++) e.cycle();
            long warmMs = (System.nanoTime() - w0) / 1_000_000;
            var st = e.stats();
            long evalsBefore = st.candidateEvaluations, terrBefore = st.terrainQueries, memBefore = st.memoryHits;
            var rt = Runtime.getRuntime();
            long usedBefore = rt.totalMemory() - rt.freeMemory();
            long m0 = System.nanoTime();
            int measured = Math.min(300, target);
            for (int i = 0; i < measured; i++) e.cycle();
            long measuredNs = System.nanoTime() - m0;
            long usedAfter = rt.totalMemory() - rt.freeMemory();
            long alloc = usedAfter - usedBefore;
            System.out.printf(Locale.ROOT, "%d,%d,%d,%.4f,%.4f,%d,%.2f,%.1f,%.2f,%.1f%n",
                    side, warmMs, measuredNs / 1_000_000, (double) warmMs / target, (double) measuredNs / 1e6 / measured, measured,
                    (st.candidateEvaluations - evalsBefore) / (double) measured, (st.terrainQueries - terrBefore) / (double) measured,
                    (st.memoryHits - memBefore) / (double) measured, alloc / 1024.0 / measured);
        }
        // Scaling exponent from 2500 to 10000 cells, re-measured from scratch (after JIT warmup
        // via one full 100x100 run first).
        // Warm JVM/JIT before the scaling measurement: run a 60x60 city twice.
        timeFor(60); timeFor(60);
        for (int round = 0; round < 3; round++) {
            long t25 = timeFor(50), t100 = timeFor(100);
            System.out.printf(Locale.ROOT, "time 50x50=%d ms 100x100=%d ms ratio=%.2f exponent=%.2f%n", t25, t100, (double) t100 / t25,
                    Math.log((double) t100 / t25) / Math.log(4.0));
        }
    }

    private static long timeFor(int side) {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        long t0 = System.nanoTime();
        int target = side * side;
        for (int i = 0; i < target; i++) e.cycle();
        return (System.nanoTime() - t0) / 1_000_000;
    }
}
