package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Deterministic settlement engine of the v2 spatial model (Stage A.1: hierarchical cell
 * promotion and multi-scale growth).
 *
 * <p>One {@link #cycle()} runs one planning cycle over the frontier and commits at most one unit.
 * A cycle can do one of three things, in priority order:
 * <ol>
 *   <li><b>promote</b>: when a building demand cannot fit any frontier cell's clear area but fits
 *       a coarser cell made of four committed units, promote those four into one parent unit
 *       ({@link Promotion}) and regenerate parcels for the parent;</li>
 *   <li><b>settle</b>: commit an ordinary frontier candidate at its level (L0 by default);</li>
 *   <li>return null: nothing could be done this cycle.</li>
 * </ol>
 *
 * <p>The engine remains single-threaded, reads terrain only, and leaves a refused candidate
 * untouched. {@code ActiveDemand} drives building-size selection: when a demand is set, cells
 * are sized against it; when none is set, the engine falls back to the smallest parcel first.
 */
public final class SettlementEngine {
    /** Territory: chunk-keyed ownership plus a per-city cell cap. */
    public static final class Territory {
        private final HashMap<Long, Long> owner = new HashMap<>();
        private int limit = Integer.MAX_VALUE;
        public void limit(int cells) { this.limit = cells; }
        public long ownerOf(int chunkX, int chunkZ) { return owner.getOrDefault(key(chunkX, chunkZ), 0L); }
        public boolean ownedByOther(int chunkX, int chunkZ, long city) { long o = ownerOf(chunkX, chunkZ); return o != 0 && o != city; }
        public boolean canAdd(long city, int chunks) { return count(city) + chunks <= limit; }
        public int count(long city) { int n = 0; for (long v : owner.values()) if (v == city) n++; return n; }
        public void claim(long city, int chunkX, int chunkZ) { owner.put(key(chunkX, chunkZ), city); }
        private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    }

    /** Engine-level configuration. */
    public record Rules(SteppedFoundation.Limits foundation, ParcelLayout.Spec parcels) {
        public static Rules defaults() {
            return new Rules(new SteppedFoundation.Limits(6, 4, 3, 4), new ParcelLayout.Spec(7, 7, 1));
        }
    }

    /**
     * A building demand in blocks: width x depth (footprint). The spatial planner uses it to pick
     * the level of new or promoted cells and to check whether a parcel can hold the building.
     */
    public record Demand(int width, int depth, Zone zone) {
        public Demand {
            if (width < 1 || depth < 1) throw new IllegalArgumentException("demand must be positive");
            if (zone == null) zone = Zone.RESIDENTIAL;
        }
        public int minSide() { return Math.min(width, depth); }
        public int maxSide() { return Math.max(width, depth); }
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
        public long promotions;
        public long promotionAttempts;
        public long promotionRejected;
        public long internalRoadsCancelled;
        public long parcelsCreated;
        public long matchSuccess;
        public long matchFailure;
        public long coarseDevelopments;
    }

    private final TerrainMap terrain;
    private final Territory territory;
    private final Rules rules;
    private final CityPlan plan;
    private final Promotion promotion;
    private final Stats stats = new Stats();

    private long terrainEpoch = 1, ownershipEpoch = 1, rulesEpoch = 1;
    private final Map<String, Memory> memory = new LinkedHashMap<>();

    private record Memory(long terrainEpoch, long ownershipEpoch, long rulesEpoch, String reason, boolean deferrable) {}

    /** The building demand currently driving the planner, or null for default growth. */
    private Demand demand;

    public SettlementEngine(TerrainMap terrain, Territory territory, Rules rules) {
        this.terrain = Objects.requireNonNull(terrain);
        this.territory = Objects.requireNonNull(territory);
        this.rules = Objects.requireNonNull(rules);
        this.plan = new CityPlan(SpatialConfig.founding(0, 0, 0));
        this.promotion = new Promotion(new Promotion.Materialisation());
    }

    public CityPlan plan() { return plan; }
    public Rules rules() { return rules; }
    public Territory territory() { return territory; }
    public TerrainMap terrain() { return terrain; }
    public Stats stats() { return stats; }
    public Promotion promotion() { return promotion; }
    public Demand demand() { return demand; }
    public void demand(Demand d) { this.demand = d; }

    public void terrainChanged(int x, int z) { terrainEpoch++; }
    public void ownershipChanged() { ownershipEpoch++; }
    public void rulesChanged() { rulesEpoch++; }

    // ------------------------------------------------------------------------------------------
    // Frontier
    // ------------------------------------------------------------------------------------------

    /** A frontier candidate: an undeveloped L0 cell adjacent to committed development. */
    public record Candidate(HierarchicalGrid.Cell cell, int sharedEdges, int ring) {}

    /**
     * Frontier derived on demand from committed base cells (a promoted unit's whole base square is
     * occupied). Undeveloped four-neighbours of committed cells, ordered inner ring first, then
     * most shared edges, then coordinates. Before the first commit the administrative cell (0,0)
     * is the candidate.
     *
     * <p>When every adjacent cell is unusable (the wide-road "narrow residual slivers" of the
     * lattice), the frontier reaches one ring further, up to {@link #MAX_REACH} rings, so a city
     * does not stop merely because its border cells are too thin to build on. The reach is
     * bounded and deterministic.
     */
    public List<Candidate> frontier() { return frontier(1); }

    /**
     * Frontier at exactly {@code ring} (1 = side-adjacent; ring 2 = cells at Chebyshev distance 2
     * from the occupied set, etc.). Ordering is by shared edges, then coordinates.
     */
    public List<Candidate> frontier(int ring) {
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) for (var c : CityPlan.baseCells(u.cell())) occupied.add(c);
        if (occupied.isEmpty()) return ring == 1 ? List.of(new Candidate(new HierarchicalGrid.Cell(0, 0, 0), 0, 0)) : List.of();
        var reached = new java.util.HashSet<HierarchicalGrid.Cell>(occupied);
        var current = new ArrayList<HierarchicalGrid.Cell>(occupied);
        var out = new ArrayList<Candidate>();
        for (int r = 1; r <= ring; r++) {
            var next = new ArrayList<HierarchicalGrid.Cell>();
            for (var c : current) {
                for (var n : HierarchicalGrid.neighbors(c)) {
                    if (!reached.add(n)) continue;
                    next.add(n);
                    if (r == ring && !occupied.contains(n)) out.add(candidateAt(n, occupied));
                }
            }
            current = next;
        }
        out.sort(ORDER);
        return List.copyOf(out);
    }

    /** Undeveloped cells further out are only offered when the immediate ring is unusable. */
    public static final int MAX_REACH = 4;
    private static final Comparator<Candidate> ORDER = Comparator.comparingInt(Candidate::ring)
            .thenComparing(Comparator.comparingInt(Candidate::sharedEdges).reversed())
            .thenComparingInt(c -> c.cell().i()).thenComparingInt(c -> c.cell().j());

    private static Candidate candidateAt(HierarchicalGrid.Cell n, java.util.Set<HierarchicalGrid.Cell> occupied) {
        int shared = 0;
        for (var m : HierarchicalGrid.neighbors(n)) if (occupied.contains(m)) shared++;
        return new Candidate(n, shared, Math.max(Math.abs(n.i()), Math.abs(n.j())));
    }

    /**
     * Frontier at a chosen level: undeveloped cells of {@code level} that touch committed
     * development (any of the cell's base cells is adjacent to an occupied base cell). Used after
     * the L0 frontier is exhausted, so a city that has promoted can keep expanding at coarser
     * scale rather than stopping at the L0 cap.
     */
    public List<Candidate> frontierAt(int level) {
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) for (var c : CityPlan.baseCells(u.cell())) occupied.add(c);
        if (occupied.isEmpty()) return List.of();
        var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
        var out = new ArrayList<Candidate>();
        for (var c : occupied) {
            for (var n : HierarchicalGrid.neighbors(c)) {
                if (occupied.contains(n)) continue;
                var cell = n.upTo(level);
                if (plan.occupied(cell) || !seen.add(cell)) continue;
                // must not contain any committed base cell
                boolean free = true;
                for (var b : CityPlan.baseCells(cell)) if (occupied.contains(b)) { free = false; break; }
                if (!free) continue;
                int shared = 0;
                for (var b : CityPlan.baseCells(cell)) for (var m : HierarchicalGrid.neighbors(b)) if (occupied.contains(m)) shared++;
                out.add(new Candidate(cell, shared, Math.max(Math.abs(cell.i()), Math.abs(cell.j()))));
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
     * Runs one planning cycle: settle a frontier candidate (L0 first, then coarser frontier
     * cells when L0 is exhausted), or promote blocks of committed units and expand at their
     * scale. Returns the unit committed (new or promoted), or null when nothing could be done.
     */
    public PlanningUnit cycle() {
        // 1. Ordinary growth over the L0 frontier. Ring 1 first; when every adjacent cell is an
        //    unusable sliver, reach further out in bounded rings (never whole-city search).
        for (int reach = 1; reach <= MAX_REACH; reach++) {
            boolean any = false;
            for (var candidate : frontier(reach)) {
                stats.candidateEvaluations++;
                var verdict = evaluate(candidate.cell(), demand);
                if (verdict == null) continue;
                var unit = plan.commit(candidate.cell(), verdict.zone, verdict.drafts);
                stats.accepted++;
                stats.commits++;
                stats.parcelsCreated += verdict.drafts.size();
                rejectedStaleCleanup(unit);
                return unit;
            }
            // If ring 1 produced candidates but none was accepted, try the next ring.
        }
        // 2. Frontier exhausted at L0: try promotions for a demand.
        if (demand != null) {
            var promoted = promoteForDemand(demand);
            if (promoted != null) return promoted;
        }
        // 3. Expand at coarser level: cells larger than L0 adjacent to committed development.
        for (int level = 1; level <= HierarchicalGrid.MAX_LEVEL; level++) {
            for (var candidate : frontierAt(level)) {
                stats.candidateEvaluations++;
                var verdict = evaluate(candidate.cell(), demand);
                if (verdict == null) continue;
                var unit = plan.commit(candidate.cell(), verdict.zone, verdict.drafts);
                stats.accepted++;
                stats.commits++;
                stats.parcelsCreated += verdict.drafts.size();
                stats.coarseDevelopments++;
                rejectedStaleCleanup(unit);
                return unit;
            }
        }
        return null;
    }

    /** Drops remembered verdicts for cells that have since been committed. */
    private void rejectedStaleCleanup(PlanningUnit unit) {
        for (var c : CityPlan.baseCells(unit.cell())) memory.remove(key(c));
    }

    // ------------------------------------------------------------------------------------------
    // Promotion for a demand
    // ------------------------------------------------------------------------------------------

    /**
     * Tries to satisfy {@code demand} by promoting a 2x2 block of committed units. The block is
     * searched over every parent cell at the level above the committed units, in deterministic
     * order (inner ring first, then coordinates). The first parent that passes {@link Promotion#
     * check} and whose clear area can hold the demand is promoted; parcels are regenerated for
     * the parent. Returns the promoted unit or null.
     */
    public PlanningUnit promoteForDemand(Demand demand) {
        stats.promotionAttempts++;
        // (a) An existing promoted parent with no parcels yet and enough room: fill it.
        for (var u : plan.units()) {
            if (u.level() < 1 || !u.parcels().isEmpty()) continue;
            if (!demandFitsCell(u.cell(), demand)) continue;
            var drafts = chooseParcelDrafts(u.cell(), demand);
            if (drafts.isEmpty()) continue;
            var attached = plan.attachParcels(u.id(), drafts);
            stats.parcelsCreated += attached.size();
            stats.accepted++;
            return plan.unit(u.id());
        }
        // (b) Promote a 2x2 block of committed units into the next level (L0->L1, L1->L2, ...).
        //     When a demand needs a coarser level than any current unit can provide, first
        //     cascade: promote four finer children to build the parents a higher level needs.
        for (int level = 1; level <= HierarchicalGrid.MAX_LEVEL; level++) {
            var promoted = promoteLevel(level, demand);
            if (promoted != null) return promoted;
        }
        return null;
    }

    /** Tries to promote one parent at {@code stackLevel} (1 = L0->L1 parent) that fits the demand. */
    private PlanningUnit promoteLevel(int stackLevel, Demand demand) {
        // Candidate parents are derived from the coarsest existing units below this level: an
        // L2 parent's four L1 children may not exist yet (they are created by cascading), so the
        // candidates come from L0 units mapped up to the parent level.
        for (var parent : candidateParents(stackLevel, demand)) {
            if (!demandFitsCell(parent, demand)) continue;
            var status = promotion.check(plan, parent);
            if (status == Promotion.Status.NOT_FOUR_CHILDREN && stackLevel > 1) {
                // Cascade: build the required L1 children by promoting their L0 grandchildren.
                if (!promoteChildrenTo(stackLevel - 1, parent, demand)) { stats.promotionRejected++; continue; }
                status = promotion.check(plan, parent);
            }
            if (status != Promotion.Status.PROMOTED) { stats.promotionRejected++; continue; }
            return commitPromotion(parent, demand);
        }
        return null;
    }

    /** All parent cells at {@code stackLevel} that could exist, derived from finer committed units. */
    private List<HierarchicalGrid.Cell> candidateParents(int stackLevel, Demand demand) {
        var out = new java.util.LinkedHashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) {
            if (u.level() < stackLevel) out.add(u.cell().upTo(stackLevel));
        }
        var list = new ArrayList<>(out);
        list.sort(Comparator.<HierarchicalGrid.Cell>comparingInt(c -> Math.max(Math.abs(c.i()), Math.abs(c.j())))
                .thenComparingInt(HierarchicalGrid.Cell::i).thenComparingInt(HierarchicalGrid.Cell::j));
        return list;
    }

    /** Ensures the four children of {@code parent} exist as committed units at childLevel (cascading). */
    private boolean promoteChildrenTo(int childLevel, HierarchicalGrid.Cell parent, Demand demand) {
        for (var child : parent.children()) {
            if (unitAt(child) != null) continue;                     // exact unit already exists
            // If a coarser unit already covers this child, the four-children premise is broken.
            if (!allExactChildren(child)) return false;
            if (promotion.check(plan, child) != Promotion.Status.PROMOTED) return false;
            var r = promotion.promote(plan, child, demand.zone());
            if (!r.promoted()) return false;
            stats.promotions++;
            stats.internalRoadsCancelled += r.cancelledInternalStreets().size();
            plan.discardParcelsOf(r.promotedUnitId());
        }
        return true;
    }

    /** True when the cell's four children (one level down) are all exact committed units. */
    private boolean allExactChildren(HierarchicalGrid.Cell cell) {
        if (cell.level() == 0) return unitAt(cell) != null;
        for (var k : cell.children()) if (unitAt(k) == null) return false;
        return true;
    }

    private PlanningUnit unitAt(HierarchicalGrid.Cell cell) {
        for (var u : plan.units()) if (u.cell().equals(cell)) return u;
        return null;
    }

    private PlanningUnit commitPromotion(HierarchicalGrid.Cell parent, Demand demand) {
        var result = promotion.promote(plan, parent, demand.zone());
        if (!result.promoted()) { stats.promotionRejected++; return null; }
        stats.promotions++;
        stats.internalRoadsCancelled += result.cancelledInternalStreets().size();
        var drafts = chooseParcelDrafts(parent, demand);
        var attached = plan.attachParcels(result.promotedUnitId(), drafts);
        stats.parcelsCreated += attached.size();
        stats.accepted++;
        stats.commits++;
        return plan.unit(result.promotedUnitId());
    }

    /** The lowest level present among committed units (a parent must be at least one level above). */
    private int lowestPromotableLevel() {
        int level = Integer.MAX_VALUE;
        for (var u : plan.units()) level = Math.min(level, u.level());
        if (level == Integer.MAX_VALUE) return 0;
        return Math.min(level, HierarchicalGrid.MAX_LEVEL - 1);
    }

    /** All parent cells at {@code level} whose four children are committed units. */
    private List<HierarchicalGrid.Cell> parentsAtLevel(int level) {
        var out = new ArrayList<HierarchicalGrid.Cell>();
        var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) {
            if (u.cell().level() != level) continue;
            var parent = u.cell().upTo(level + 1);
            if (seen.add(parent)) out.add(parent);
        }
        out.sort(Comparator.<HierarchicalGrid.Cell>comparingInt(c -> Math.max(Math.abs(c.i()), Math.abs(c.j())))
                .thenComparingInt(HierarchicalGrid.Cell::i).thenComparingInt(HierarchicalGrid.Cell::j));
        return out;
    }

    private boolean demandFitsCell(HierarchicalGrid.Cell cell, Demand demand) {
        var clear = plan.clearArea(cell);
        if (!grid().hasClearArea(cell)) return false;
        // Required net footprint is the demand; the parcel generator adds setbacks separately.
        return clear.width() >= demand.width() && clear.depth() >= demand.depth();
    }

    // ------------------------------------------------------------------------------------------
    // Parcel generation for a demand
    // ------------------------------------------------------------------------------------------

    private List<CityPlan.ParcelDraft> chooseParcelDrafts(HierarchicalGrid.Cell cell, Demand demand) {
        // Pick the side that can produce the most frontage-valid parcels whose footprint holds
        // the demand. Parcel spec is the max of the configured default and the demand.
        int frontage = Math.max(rules.parcels().frontage(), demand.width());
        int depth = Math.max(rules.parcels().depth(), demand.depth());
        var spec = new ParcelLayout.Spec(frontage, depth, rules.parcels().setback());
        List<CityPlan.ParcelDraft> best = List.of();
        for (var side : Parcel.Side.values()) {
            var drafts = ParcelLayout.generate(plan, cell, side, spec);
            if (drafts.size() > best.size()) best = drafts;
        }
        return best;
    }

    private record Verdict(Zone zone, List<CityPlan.ParcelDraft> drafts) {}

    /**
     * Evaluates one cell without mutating anything except statistics and the rejection memory.
     * When {@code demand} is non-null (non-zero width), the cell is sized against it; otherwise
     * default parcel rules apply.
     */
    private Verdict evaluate(HierarchicalGrid.Cell cell, Demand demand) {
        String key = key(cell);
        var remembered = memory.get(key);
        if (remembered != null) {
            boolean sameWorld = remembered.rulesEpoch == rulesEpoch && remembered.ownershipEpoch == ownershipEpoch;
            if (!remembered.deferrable && sameWorld) { stats.memoryHits++; stats.rejected++; return null; }
            if (remembered.deferrable && sameWorld && remembered.terrainEpoch == terrainEpoch) { stats.memoryHits++; stats.deferred++; return null; }
            memory.remove(key);
        }
        var clear = plan.clearArea(cell);
        if (!grid().hasClearArea(cell) || clear.width() <= 0 || clear.depth() <= 0) { defer(cell, "街区净空为零", false); return null; }
        int minChunkX = Math.floorDiv(grid().west(cell), 16), maxChunkX = Math.floorDiv(grid().east(cell), 16);
        int minChunkZ = Math.floorDiv(grid().north(cell), 16), maxChunkZ = Math.floorDiv(grid().south(cell), 16);
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            if (territory.ownedByOther(cx, cz, 1)) { defer(cell, "候选范围进入其他城市领地", false); return null; }
        }
        if (plan.occupied(cell)) { defer(cell, "街区已存在", false); return null; }
        // terrain: missing defers only this candidate; confirmed bad rejects it.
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
        int maxLocalSlope = rules.foundation().maxLocalSlope();
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            int y = terrain.at(x, z).y();
            if (x > clear.x() && Math.abs(y - terrain.at(x - 1, z).y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
            if (z > clear.z() && Math.abs(y - terrain.at(x, z - 1).y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
        }
        Zone zone = demand != null && demand.zone() != null ? demand.zone() : Zone.RESIDENTIAL;
        List<CityPlan.ParcelDraft> chosen = null;
        if (demand != null && demand.width() > 0) {
            chosen = chooseParcelDrafts(cell, demand);
            if (chosen.isEmpty()) { defer(cell, "净空放不下建筑需求", false); return null; }
        } else {
            for (var side : Parcel.Side.values()) {
                var drafts = ParcelLayout.generate(plan, cell, side, rules.parcels());
                var frontRow = new ArrayList<CityPlan.ParcelDraft>();
                for (var d : drafts) {
                    var street = plan.projectedStreet(cell, side);
                    if (street == null || CityPlan.contact(street, d.rect()) < 1) continue;
                    if (!ParcelLayout.insideClearArea(plan, cell, d.rect())) continue;
                    frontRow.add(d);
                }
                if (!frontRow.isEmpty()) { chosen = frontRow; break; }
            }
            if (chosen == null) { defer(cell, "没有可用临街地块", false); return null; }
        }
        // foundation check: at least one parcel must be buildable within limits.
        var targetY = roadElevation(cell);
        boolean anyFoundation = false;
        for (var d : chosen) {
            stats.foundationTests++;
            if (SteppedFoundation.plan(d.rect(), d.rect(), targetY, terrain::at, rules.foundation()).accepted()) { anyFoundation = true; break; }
        }
        if (!anyFoundation) { defer(cell, "基础超出挖填上限", false); return null; }
        return new Verdict(zone, chosen);
    }

    private HierarchicalGrid grid() { return plan.grid(); }

    /** Road elevation: terrain at the centre of the clear area, fallback 64. */
    private int roadElevation(HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        int cx = c.x() + c.width() / 2, cz = c.z() + c.depth() / 2;
        var s = terrain.at(cx, cz);
        return s != null && s.y() != null ? s.y() : 64;
    }

    private void defer(HierarchicalGrid.Cell cell, String reason, boolean deferrable) {
        memory.put(key(cell), new Memory(terrainEpoch, ownershipEpoch, rulesEpoch, reason, deferrable));
        if (deferrable) stats.deferred++; else stats.rejected++;
    }

    private static String key(HierarchicalGrid.Cell cell) { return cell.level() + ":" + cell.i() + ":" + cell.j(); }
}
