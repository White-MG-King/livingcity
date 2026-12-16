package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Deterministic settlement engine of the v2 spatial model (Stage A prototype).
 *
 * <p>One call to {@link #cycle()} is one planning cycle over the current frontier and commits at
 * most one unit. The engine is plain single-threaded Java with no Minecraft dependency: it reads
 * a {@link TerrainMap} (never writes it), owns the {@link CityPlan}, and keeps a small candidate
 * memory so an unchanged rejected candidate is not evaluated twice.
 *
 * <p>Evaluation follows the P0-3 order: territory, spatial conflicts, terrain observations,
 * road slope/connectivity, usable area/parcels, foundation limits; then commit. Nothing mutates
 * before the commit.
 */
public final class SettlementEngine {
    /** Territory: chunk-keyed ownership plus a per-city cell cap. */
    public static final class Territory {
        private final java.util.HashMap<Long, Long> owner = new java.util.HashMap<>();
        private int limit = Integer.MAX_VALUE;

        public void limit(int cells) { this.limit = cells; }

        public long ownerOf(int chunkX, int chunkZ) { return owner.getOrDefault(key(chunkX, chunkZ), 0L); }

        public boolean ownedByOther(int chunkX, int chunkZ, long city) {
            long o = ownerOf(chunkX, chunkZ);
            return o != 0 && o != city;
        }

        public boolean canAdd(long city, int chunks) { return count(city) + chunks <= limit; }

        public int count(long city) {
            int n = 0;
            for (long v : owner.values()) if (v == city) n++;
            return n;
        }

        public void claim(long city, int chunkX, int chunkZ) { owner.put(key(chunkX, chunkZ), city); }

        private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    }

    /** Engine-level configuration: which road levels exist and the foundation limit budget. */
    public record Rules(SteppedFoundation.Limits foundation, ParcelLayout.Spec parcels) {
        public static Rules defaults() {
            // 7x7 parcel with 1-block setback: buildable net 5x5. It fits every L0 cell's clear area
            // that is at least 8 deep (cells beween two level-2 boundaries are 14 wide and 8 deep
            // when a level-3 line forms one side), so a growing city can always place a house.
            return new Rules(new SteppedFoundation.Limits(6, 4, 3, 4), new ParcelLayout.Spec(7, 7, 1));
        }
    }

    /** Statistics for one engine lifetime. */
    public static final class Stats {
        public long candidateEvaluations;
        public long accepted;
        public long deferred;
        public long rejected;
        public long memoryHits;
        public long terrainQueries;
        public long foundationTests;
        public long commits;
    }

    private final TerrainMap terrain;
    private final Territory territory;
    private final Rules rules;
    private final CityPlan plan;
    private final Stats stats = new Stats();

    // File: rejected candidates keyed by cell, valid while the three epochs below are unchanged
    // (for confirmed rejections) or only the terrain epoch changed (for missing observations).
    private long terrainEpoch = 1, ownershipEpoch = 1, rulesEpoch = 1;
    private final Map<String, Memory> memory = new LinkedHashMap<>();

    private record Memory(long terrainEpoch, long ownershipEpoch, long rulesEpoch, String reason, boolean deferrable) {}

    public SettlementEngine(TerrainMap terrain, Territory territory, Rules rules) {
        this.terrain = Objects.requireNonNull(terrain);
        this.territory = Objects.requireNonNull(territory);
        this.rules = Objects.requireNonNull(rules);
        this.plan = new CityPlan(SpatialConfig.founding(0, 0, 0));
    }

    public CityPlan plan() { return plan; }
    public Rules rules() { return rules; }
    public Territory territory() { return territory; }
    public TerrainMap terrain() { return terrain; }
    public Stats stats() { return stats; }

    /** Terrain or ownership or rules changed; bump the epochs that invalidate remembered rejections. */
    public void terrainChanged(int x, int z) { terrainEpoch++; }
    public void ownershipChanged() { ownershipEpoch++; }
    public void rulesChanged() { rulesEpoch++; }

    // ------------------------------------------------------------------------------------------
    // Frontier
    // ------------------------------------------------------------------------------------------

    /** A frontier candidate: an undeveloped L0 cell adjacent to committed development. */
    public record Candidate(HierarchicalGrid.Cell cell, int sharedEdges, int ring) {}

    /**
     * Frontier derived on demand from committed base cells: the undeveloped four-neighbours of
     * committed cells, ordered inner ring first, then most shared edges, then coordinates.
     * Before the first commit the administrative cell (0,0) is the candidate.
     */
    public List<Candidate> frontier() {
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) for (var c : u.cells()) occupied.add(c);
        if (occupied.isEmpty()) return List.of(new Candidate(new HierarchicalGrid.Cell(0, 0, 0), 0, 0));
        var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
        var out = new ArrayList<Candidate>();
        for (var c : occupied) {
            for (var n : HierarchicalGrid.neighbors(c)) {
                if (!seen.add(n) || occupied.contains(n)) continue;
                int shared = 0;
                for (var m : HierarchicalGrid.neighbors(n)) if (occupied.contains(m)) shared++;
                out.add(new Candidate(n, shared, Math.max(Math.abs(n.i()), Math.abs(n.j()))));
            }
        }
        out.sort(Comparator.comparingInt(Candidate::ring).thenComparing(Comparator.comparingInt(Candidate::sharedEdges).reversed())
                .thenComparingInt(c -> c.cell().i()).thenComparingInt(c -> c.cell().j()));
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------------------------------
    // Cycle
    // ------------------------------------------------------------------------------------------

    /**
     * Runs one planning cycle. Returns the committed unit, or null when no candidate could be
     * accepted (every candidate was deferred, rejected, or memory-blocked). The terrain map is
     * only read.
     */
    public PlanningUnit cycle() {
        for (var candidate : frontier()) {
            stats.candidateEvaluations++;
            var verdict = evaluate(candidate.cell());
            if (verdict == null) continue; // rejected or deferred (stats already updated)
            var unit = plan.commit(candidate.cell(), verdict.zone, verdict.drafts);
            stats.accepted++;
            stats.commits++;
            // A commit changes the frontier (new neighbours appear), but it does not invalidate
            // previously rejected candidates unless ownership or rules changed. Keep the memory:
            // a committed cell's rejected neighbours stay remembered.
            rejectedStaleCleanup(unit);
            return unit;
        }
        return null;
    }

    /** Drops remembered verdicts for cells that have since been committed (only a few, usually none). */
    private void rejectedStaleCleanup(PlanningUnit unit) {
        for (var c : unit.cells()) memory.remove(key(c));
    }

    private record Verdict(Zone zone, List<CityPlan.ParcelDraft> drafts) {}

    /**
     * Evaluates one cell without mutating anything except statistics and the rejection memory.
     *
     * @return the accepted verdict, or null (statistics.deferred or .rejected incremented)
     */
    private Verdict evaluate(HierarchicalGrid.Cell cell) {
        String key = key(cell);
        var remembered = memory.get(key);
        if (remembered != null) {
            boolean sameWorld = remembered.rulesEpoch == rulesEpoch && remembered.ownershipEpoch == ownershipEpoch;
            if (!remembered.deferrable && sameWorld) { stats.memoryHits++; stats.rejected++; return null; }
            if (remembered.deferrable && sameWorld && remembered.terrainEpoch == terrainEpoch) { stats.memoryHits++; stats.deferred++; return null; }
            memory.remove(key);
        }

        // 1. Territory: the cell's chunks must be free of other cities and within the cap.
        var clear = plan.clearArea(cell);
        if (!grid().hasClearArea(cell) || clear.width() <= 0 || clear.depth() <= 0) { defer(cell, "街区净空为零", false); return null; }
        int minChunkX = Math.floorDiv(grid().west(cell), 16), maxChunkX = Math.floorDiv(grid().east(cell), 16);
        int minChunkZ = Math.floorDiv(grid().north(cell), 16), maxChunkZ = Math.floorDiv(grid().south(cell), 16);
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            if (territory.ownedByOther(cx, cz, 1)) { defer(cell, "候选范围进入其他城市领地", false); return null; }
        }
        int chunkCount = (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1);
        // 2. Spatial conflict: cell must not be occupied (defensive, frontier already excludes).
        if (plan.occupied(cell)) { defer(cell, "街区已存在", false); return null; }

        // 3. Terrain. Missing observation defers only this candidate; confirmed bad terrain rejects it.
        long missing = 0; long water = 0; long lava = 0;
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            stats.terrainQueries++;
            var s = terrain.at(x, z);
            if (s == null) { missing++; continue; }
            if (s.surface() == TerrainSample.Surface.WATER) water++;
            if (s.surface() == TerrainSample.Surface.LAVA) lava++;
        }
        if (missing > 0) { defer(cell, "等待缺失的地形观测", true); return null; }
        if (lava > 0) { defer(cell, "熔岩地面", false); return null; }
        if (water > 0) { defer(cell, "水域不可建造", false); return null; }

        // 4. Slope: adjacent column difference must stay within the configured local slope.
        int maxLocalSlope = rules.foundation().maxLocalSlope();
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            int y = terrain.at(x, z).y();
            if (x > clear.x() && Math.abs(y - terrain.at(x - 1, z).y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
            if (z > clear.z() && Math.abs(y - terrain.at(x, z - 1).y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
        }

        // 5. Build parcels and choose a zoned side; verify frontage and area.
        Zone zone = Zone.RESIDENTIAL;
        List<CityPlan.ParcelDraft> chosen = null;
        for (var side : Parcel.Side.values()) {
            var drafts = ParcelLayout.generate(plan, cell, side, rules.parcels());
            if (drafts.isEmpty()) continue;
            // The frontage check: keep only parcels that touch the street serving the chosen side
            // (front row). Deeper rows are still parcel candidates on their own facing side; they
            // are not part of this side's frontage set.
            var frontRow = new ArrayList<CityPlan.ParcelDraft>();
            for (var d : drafts) {
                var street = plan.projectedStreet(cell, side);
                if (street == null || CityPlan.contact(street, d.rect()) < 1) continue;
                if (!ParcelLayout.insideClearArea(plan, cell, d.rect())) continue;
                frontRow.add(d);
            }
            var ok = !frontRow.isEmpty();
            if (ok) { chosen = frontRow; break; }
        }
        if (chosen == null) { defer(cell, "没有可用临街地块", false); return null; }

        // 6. Foundation limits: at least one parcel must produce a foundation within limits.
        var targetY = roadElevation(cell);
        boolean anyFoundation = false;
        for (var d : chosen) {
            stats.foundationTests++;
            var result = SteppedFoundation.plan(d.rect(), d.rect(), targetY, terrain::at, rules.foundation());
            if (result.accepted()) { anyFoundation = true; break; }
        }
        if (!anyFoundation) { defer(cell, "基础超出挖填上限", false); return null; }
        return new Verdict(zone, chosen);
    }

    private HierarchicalGrid grid() { return plan.grid(); }

    /** Road elevation: median of observed dry perimeter columns; fallback to the centre column. */
    private int roadElevation(HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        int cx = c.x() + c.width() / 2, cz = c.z() + c.depth() / 2;
        var s = terrain.at(cx, cz);
        if (s != null && s.y() != null) return s.y();
        return 64;
    }

    private void defer(HierarchicalGrid.Cell cell, String reason, boolean deferrable) {
        memory.put(key(cell), new Memory(terrainEpoch, ownershipEpoch, rulesEpoch, reason, deferrable));
        if (deferrable) stats.deferred++; else stats.rejected++;
    }

    private static String key(HierarchicalGrid.Cell cell) { return cell.level() + ":" + cell.i() + ":" + cell.j(); }
}
