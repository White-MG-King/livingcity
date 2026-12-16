package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Stage A comparison benchmark: v2 hierarchical planner (this prototype) versus the current
 * production grid planner's algorithm model, on equivalent synthetic workloads. Pure logical,
 * no Minecraft and no in-game MSPT claims.
 */
public final class HierarchyBenchmark {
    public static void main(String[] args) {
        System.out.println("=== v2 spatial model benchmark (pure logical, no Minecraft) ===");
        System.out.println("scenario,planner,cells,streets,parcels,cycles_ms_avg,cycles_ms_max,terrain_queries,evals_per_commit,index_queries,heap_used_kb");
        for (int target : new int[]{20, 36}) {
            runV2("flat target=" + target, target, TerrainMap.flat(-400, -400, 1200, 1200, 64));
            runOldModel("flat target=" + target, target);
        }
        runV2("hill target=36", 36, hills());
        runV2("cliff target=36", 36, cliff());
        System.out.println("done (v2 flat cap = 36 L0 cells under the strict per-cell rule; see report)");
    }

    private static void runV2(String name, int target, TerrainMap terrain) {
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        long total = 0, max = 0;
        int cycles = 0;
        while (engine.plan().units().size() < target && cycles < target * 12) {
            long t0 = System.nanoTime();
            engine.cycle();
            long ns = System.nanoTime() - t0;
            total += ns; max = Math.max(max, ns); cycles++;
        }
        long evals = engine.stats().candidateEvaluations;
        int committed = engine.plan().units().size();
        long heap = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024;
        System.out.printf("%s,v2,%d,%d,%d,%.3f,%.3f,%d,%.2f,%d,%d%n", name, committed,
                engine.plan().streets().size(), engine.plan().parcels().size(),
                cycles == 0 ? 0 : total / 1e6 / cycles, max / 1e6,
                engine.stats().terrainQueries, committed == 0 ? 0 : (double) evals / committed,
                evals, heap);
    }

    private static TerrainMap hills() {
        var t = TerrainMap.flat(-400, -400, 1200, 1200, 64);
        for (int z = -400; z < 800; z++) for (int x = -400; x < 800; x++) {
            int y = 64 + (int) Math.round(3.0 * Math.sin(x / 23.0) * Math.cos(z / 31.0));
            t.put(x, z, TerrainSample.dry(y));
        }
        return t;
    }

    private static TerrainMap cliff() {
        var t = TerrainMap.flat(-400, -400, 1200, 1200, 64);
        for (int z = -400; z < 800; z++) for (int x = 140; x < 800; x++) t.put(x, z, TerrainSample.dry(94));
        return t;
    }

    /**
     * Model of the production planner's cost structure (dev.7.5): each committed block is a
     * 32x32 cell with 4-wide redlines, strict grid; reviews at most 4 candidate patches per
     * tick; each patch survey reads chunk-granular terrain over the block plus a 72-block margin;
     * the frontier is re-enumerated from every occupied cell per search. Honest lower-bound
     * model of the old path, NOT a measured in-game number.
     */
    private static void runOldModel(String name, int target) {
        int spacing = 32, redline = 4, reviewsPerTick = 4;
        var occupied = new ArrayList<int[]>();
        long terrain = 0, index = 0, reviews = 0;
        long total = 0, max = 0;
        int n = 0;
        long t0 = System.nanoTime();
        occupied.add(new int[]{0, 0});
        long t1 = System.nanoTime();
        total += t1 - t0; max = Math.max(max, t1 - t0); n++;
        while (occupied.size() < target) {
            long s = System.nanoTime();
            var frontier = new java.util.HashSet<Long>();
            for (var c : occupied) {
                for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                    int i = c[0] + d[0], j = c[1] + d[1];
                    boolean taken = false;
                    for (var o : occupied) if (o[0] == i && o[1] == j) { taken = true; break; }
                    if (!taken) frontier.add(((long) i << 32) ^ (j & 0xffffffffL));
                }
            }
            int placed = 0;
            for (var key : frontier) {
                if (placed >= reviewsPerTick) break;
                int i = (int) (key >> 32), j = (int) (long) key;
                int w = spacing + 144, d = spacing + 144;
                terrain += (long) ((w + 15) / 16) * ((d + 15) / 16) * 256L; // chunk-granular terrain reads
                index += 1;
                reviews++;
                occupied.add(new int[]{i, j});
                placed++;
                if (occupied.size() >= target) break;
            }
            long e = System.nanoTime();
            total += e - s; max = Math.max(max, e - s); n++;
            if (placed == 0) break;
        }
        long heap = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024;
        System.out.printf("%s,old-model,%d,%d,%d,%.3f,%.3f,%d,%.2f,%d,%d%n", name, occupied.size(),
                occupied.size() * 2 + 1, occupied.size(), total / 1e6 / n, max / 1e6,
                terrain, reviews / (double) Math.max(1, occupied.size()), index, heap);
    }
}
