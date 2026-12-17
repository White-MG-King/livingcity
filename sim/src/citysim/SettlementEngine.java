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
        public long openSpaceCommitted;
    }

    private final TerrainMap terrain;
    private final Territory territory;
    private final Rules rules;
    private final CityPlan plan;
    private final Promotion promotion;
    private final Stats stats = new Stats();

    /** Player-protected (or otherwise blocked) base cells: candidates here are refused, never committed. */
    private final java.util.HashSet<HierarchicalGrid.Cell> blocked = new java.util.HashSet<>();

    /**
     * Optional formal spatial index queried for {@link SpatialIndex.Role#PLAYER_PROTECTED} claims
     * (Stage A.3 A3-7). {@code null} means the legacy {@link #block} set only. Any claim whose
     * rectangular footprint (in world blocks) intersects a candidate's footprint refuses it.
     */
    private SpatialIndex spatialIndex;

    private long terrainEpoch = 1, ownershipEpoch = 1, rulesEpoch = 1, protectionEpoch = 1;
    private final Map<String, Memory> memory = new LinkedHashMap<>();

    private record Memory(long terrainEpoch, long ownershipEpoch, long rulesEpoch, long protectionEpoch, String reason, boolean deferrable) {}

    /** The building demand currently driving the planner, or null for default growth. */
    private Demand demand;

    /** Marks a base cell as protected (player structure, landmark); no development may touch it. */
    public void block(HierarchicalGrid.Cell base) { blocked.add(base); }

    public java.util.Set<HierarchicalGrid.Cell> blockedCells() { return java.util.Set.copyOf(blocked); }

    /** Attaches (or detaches with null) a formal spatial index consulted for player protection. */
    public void protectionIndex(SpatialIndex index) { this.spatialIndex = index; protectionEpoch++; }

    public SpatialIndex protectionIndex() { return spatialIndex; }

    /** Call after the index's PROTECTED claims changed (no per-claim version in SpatialIndex). */
    public void protectionChanged() { protectionEpoch++; memory.clear(); }

    public SettlementEngine(TerrainMap terrain, Territory territory, Rules rules) {
        this(terrain, territory, rules, SpatialConfig.founding(0, 0, 0));
    }

    /**
     * Engine with an explicit spatial configuration (e.g. a non-default {@code RoadSpec} for
     * the A.3 width experiments). All other behaviour is identical to the default constructor.
     */
    public SettlementEngine(TerrainMap terrain, Territory territory, Rules rules, SpatialConfig config) {
        this.terrain = Objects.requireNonNull(terrain);
        this.territory = Objects.requireNonNull(territory);
        this.rules = Objects.requireNonNull(rules);
        this.plan = new CityPlan(Objects.requireNonNull(config));
        this.promotion = new Promotion(new Promotion.Materialisation());
    }

    public CityPlan plan() { return plan; }

    /** Builds a plan with an explicit RoadSpec without constructing an engine (experiments). */
    public static CityPlan planWith(SpatialConfig config) { return new CityPlan(config); }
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
    // Frontier (Stage A.2: connected, scored, promotion-aware)
    // ------------------------------------------------------------------------------------------

    /**
     * A frontier candidate: an undeveloped L0 cell sharing an edge with committed development.
     *
     * @param cell        the candidate cell
     * @param sharedEdges how many of its 4 sides touch committed base cells
     * @param ring        ring it came from (1 = side-adjacent; larger only for bounded skip over
     *                    permanently unusable sliver rows)
     * @param score       shape/promotion score (higher first)
     */
    public record Candidate(HierarchicalGrid.Cell cell, int sharedEdges, int ring, double score) {}

    /**
     * The connected frontier: undeveloped L0 cells that share a side with a committed base cell
     * (so development can only proceed from the city's effective boundary outward — no jumping
     * over usable land). Candidates are ordered by a light score:
     * <ul>
     *   <li>shared edges (adjacency to the city);</li>
     *   <li>completing a nearly-full 2×2 promotion window (promotion-guided growth);</li>
     *   <li>being inside the city's bounding rectangle and filling a gap (shape quality);</li>
     *   <li>lower squared distance to the administrative origin;</li>
     *   <li>deterministic coordinates as tie-break.</li>
     * </ul>
     */
    public List<Candidate> frontier() { return frontier(1); }

    /**
     * Frontier at exactly {@code ring} (1 = side-adjacent; ring 2+ = Chebyshev distance from the
     * occupied set, used only when the immediate ring consists solely of cells that can never
     * hold a parcel — the wide-road slivers — so that such slivers never stop a city).
     */
    public List<Candidate> frontier(int ring) {
        var occupied = occupiedBase();
        var origin = new HierarchicalGrid.Cell(0, 0, 0);
        if (occupied.isEmpty()) {
            if (ring != 1) return List.of();
            if (protectedByIndex(origin)) return frontier(ring, origin); // search outward from the blocked origin
            return List.of(new Candidate(origin, 0, 0, 0));
        }
        var out = new ArrayList<Candidate>();
        if (ring == 1) {
            var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
            for (var c : occupied) for (var n : HierarchicalGrid.neighbors(c)) {
                if (occupied.contains(n) || !seen.add(n)) continue;
                if (blocked.contains(n) || protectedByIndex(n)) continue;
                out.add(score(occupied, n, 1));
            }
        } else {
            var reached = new java.util.HashSet<HierarchicalGrid.Cell>(occupied);
            var current = new ArrayList<HierarchicalGrid.Cell>(occupied);
            for (int r = 1; r <= ring; r++) {
                var next = new ArrayList<HierarchicalGrid.Cell>();
                for (var c : current) for (var n : HierarchicalGrid.neighbors(c)) {
                    if (!reached.add(n)) continue;
                    next.add(n);
                    if (r == ring && !occupied.contains(n) && !blocked.contains(n) && !protectedByIndex(n)) out.add(score(occupied, n, ring));
                }
                current = next;
            }
        }
        out.sort(ORDER);
        return List.copyOf(out);
    }

    /**
     * Ring frontier starting from a protected origin (only when the origin cannot be developed
     * because a PLAYER_PROTECTED claim covers it): the ring cells around the origin are offered
     * as normal when they are not themselves protected.
     */
    private List<Candidate> frontier(int ring, HierarchicalGrid.Cell seed) {
        var out = new ArrayList<Candidate>();
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        occupied.add(seed);
        if (ring == 1) {
            for (var n : HierarchicalGrid.neighbors(seed)) if (!protectedByIndex(n) && !blocked.contains(n)) out.add(score(occupied, n, 1));
        } else {
            var reached = new java.util.HashSet<HierarchicalGrid.Cell>(occupied);
            var current = new ArrayList<HierarchicalGrid.Cell>(occupied);
            for (int r = 1; r <= ring; r++) {
                var next = new ArrayList<HierarchicalGrid.Cell>();
                for (var c : current) for (var n : HierarchicalGrid.neighbors(c)) {
                    if (!reached.add(n)) continue;
                    next.add(n);
                    if (r == ring && !protectedByIndex(n) && !blocked.contains(n)) out.add(score(occupied, n, ring));
                }
                current = next;
            }
        }
        out.sort(ORDER);
        return List.copyOf(out);
    }

    /** Undeveloped cells further out are only offered when the immediate ring is unusable. */
    public static final int MAX_REACH = 4;

    private static final Comparator<Candidate> ORDER = Comparator.comparingDouble(Candidate::score).reversed()
            .thenComparingInt(Candidate::ring)
            .thenComparing(Comparator.comparingInt(Candidate::sharedEdges).reversed())
            .thenComparingInt(c -> c.cell().i()).thenComparingInt(c -> c.cell().j());

    private java.util.HashSet<HierarchicalGrid.Cell> occupiedBase() {
        if (occupiedCache != null && occupiedCacheRevision == plan.revision()) return occupiedCache;
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        int mi = Integer.MAX_VALUE, ma = Integer.MIN_VALUE, mj = Integer.MAX_VALUE, mJ = Integer.MIN_VALUE;
        for (var u : plan.units()) for (var c : CityPlan.baseCells(u.cell())) {
            occupied.add(c);
            mi = Math.min(mi, c.i()); ma = Math.max(ma, c.i()); mj = Math.min(mj, c.j()); mJ = Math.max(mJ, c.j());
        }
        occupiedCache = occupied; occupiedCacheRevision = plan.revision();
        bboxMinI = mi; bboxMaxI = ma; bboxMinJ = mj; bboxMaxJ = mJ;
        return occupied;
    }

    private java.util.HashSet<HierarchicalGrid.Cell> occupiedCache;
    private long occupiedCacheRevision = -1;
    private int bboxMinI, bboxMaxI, bboxMinJ, bboxMaxJ;

    /**
     * Light scoring function of one frontier candidate (higher is better):
     * <pre>
     *   score = 4*sharedEdges + 3*completesWindow + 2*insideBoundingBox + 1*gapFill - 0.25*distance
     * </pre>
     * Completing a window means the cell is one of the missing children of a 2×2 window that
     * already has 2–3 committed children. "Inside bounding box" and "gap fill" reward turning the
     * footprint into a fuller rectangle (reducing perimeter). Terrain suitability is applied in
     * evaluation (rejecting or deferring); this score only orders viable candidates.
     */
    private Candidate score(java.util.Set<HierarchicalGrid.Cell> occupied, HierarchicalGrid.Cell n, int ring) {
        int shared = 0;
        for (var m : HierarchicalGrid.neighbors(n)) if (occupied.contains(m)) shared++;
        // promotion window completion
        var parent = n.upTo(1);
        int inWindow = 0;
        for (var k : parent.children()) if (occupied.contains(k)) inWindow++;
        double completes = (inWindow >= 2 && inWindow <= 3) ? 1 : 0;
        // bounding box of occupied set (cached by occupiedBase())
        int minI = bboxMinI, maxI = bboxMaxI, minJ = bboxMinJ, maxJ = bboxMaxJ;
        int inside = (n.i() >= minI && n.i() <= maxI && n.j() >= minJ && n.j() <= maxJ) ? 1 : 0;
        // gap fill: a cell inside the bounding box that rests in a concavity (both opposite sides occupied)
        int gap = 0;
        if (inside == 1) {
            boolean ns = occupied.contains(new HierarchicalGrid.Cell(0, n.i(), n.j() - 1)) && occupied.contains(new HierarchicalGrid.Cell(0, n.i(), n.j() + 1));
            boolean ew = occupied.contains(new HierarchicalGrid.Cell(0, n.i() - 1, n.j())) && occupied.contains(new HierarchicalGrid.Cell(0, n.i() + 1, n.j()));
            if (ns || ew) gap = 1;
        }
        double dist = Math.sqrt((double) n.i() * n.i() + (double) n.j() * n.j());
        double s = 4.0 * shared + 3.0 * completes + 2.0 * inside + 1.0 * gap - 0.25 * dist - 0.5 * (ring - 1);
        return new Candidate(n, shared, ring, s);
    }

    /**
     * Frontier at a chosen level: undeveloped cells of {@code level} that touch committed
     * development (any of the cell's base cells is adjacent to an occupied base cell). Used when
     * the L0 frontier is exhausted, so a city that has promoted can keep expanding at coarser
     * scale rather than stopping at the L0 cap.
     */
    public List<Candidate> frontierAt(int level) {
        var occupied = occupiedBase();
        if (occupied.isEmpty()) return List.of();
        var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
        var out = new ArrayList<Candidate>();
        for (var c : occupied) {
            for (var n : HierarchicalGrid.neighbors(c)) {
                if (occupied.contains(n)) continue;
                var cell = n.upTo(level);
                if (plan.occupied(cell) || !seen.add(cell)) continue;
                boolean free = true;
                for (var b : CityPlan.baseCells(cell)) if (occupied.contains(b) || blocked.contains(b)) { free = false; break; }
                if (free && protectedByIndex(cell)) continue;
                if (!free) continue;
                int shared = 0;
                for (var b : CityPlan.baseCells(cell)) for (var m : HierarchicalGrid.neighbors(b)) if (occupied.contains(m)) shared++;
                out.add(new Candidate(cell, shared, 1, shared));
            }
        }
        out.sort(Comparator.comparingInt(Candidate::sharedEdges).reversed()
                .thenComparingInt(c -> c.cell().i()).thenComparingInt(c -> c.cell().j()));
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------------------------------
    // Cycle
    // ------------------------------------------------------------------------------------------

    /**
     * Runs one planning cycle. Returns the unit committed (new, open-space sliver, or promoted),
     * or null when nothing could be done.
     */
    public PlanningUnit cycle() {
        // 1. Connected frontier: ring 1 only — side-adjacent to committed development.
        var ring1 = frontier(1);
        for (var candidate : ring1) {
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
        // 2. No ring-1 cell could take a parcel. If the ring-1 frontier is all permanently
        //    unusable slivers (clear area cannot hold any parcel), adopt them as OPEN_SPACE so the
        //    city's footprint stays continuous, then ring 1 opens again beyond them.
        if (!ring1.isEmpty() && allUnusable(ring1)) {
            for (var sliver : ring1) {
                // Only geometric slivers (clear area too small for any parcel) may be adopted as
                // open space; terrain-invalid cells (cliff/water) are never "adopted".
                if (parcelFits(sliver.cell())) continue;
                if (!sliverClearance(sliver.cell())) continue;
                var unit = plan.commit(sliver.cell(), Zone.OPEN_SPACE, List.of());
                stats.openSpaceCommitted++;
                stats.accepted++;
                stats.commits++;
                rejectedStaleCleanup(unit);
                return unit;
            }
        }
        // 3. Ring-1 cells exist but none accepted (terrain/protection/pending). Only if ring-1
        //    contains no cell that could ever hold a parcel may we reach further out (bounded).
        if (ring1.isEmpty() || allUnusable(ring1)) {
            for (int reach = 2; reach <= MAX_REACH; reach++) {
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
            }
        }
        // 4. Promotion for a demand.
        if (demand != null) {
            var promoted = promoteForDemand(demand);
            if (promoted != null) return promoted;
        }
        // 5. Expand at coarser level when L0 can no longer be developed.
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

    /** True when every candidate's clear area is too small to hold the configured parcel spec. */
    /**
     * True when no candidate could ever be developed: either its clear area is too small for any
     * parcel, or its terrain is confirmed unsuitable (water/lava/steep). Missing observations are
     * treated as "potentially usable" (deferrable) so pending data never triggers a jump or an
     * open-space adoption.
     */
    private boolean allUnusable(List<Candidate> candidates) {
        for (var c : candidates) if (parcelUsable(c.cell())) return false;
        return true;
    }

    /** A candidate can hold a parcel now: clear area fits the spec and terrain is buildable. */
    private boolean parcelUsable(HierarchicalGrid.Cell cell) {
        if (!parcelFits(cell)) return false;
        var clear = plan.clearArea(cell);
        int lim = rules.foundation().maxLocalSlope();
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            var s = terrain.at(x, z);
            if (s == null) return true; // unknown: defer, do not treat as unusable
            if (s.surface() != TerrainSample.Surface.DRY) return false;
            var w = terrain.at(x - 1, z); if (w != null && w.y() != null && Math.abs(s.y() - w.y()) > lim) return false;
            var n = terrain.at(x, z - 1); if (n != null && n.y() != null && Math.abs(s.y() - n.y()) > lim) return false;
        }
        return true;
    }

    private boolean parcelFits(HierarchicalGrid.Cell cell) {
        if (!plan.hasClearArea(cell)) return false;
        var clear = plan.clearArea(cell);
        var spec = rules.parcels();
        // A parcel could also face any side; check the clear rectangle against the spec.
        return clear.width() >= spec.frontage() && clear.depth() >= spec.depth();
    }

    /** Terrain must be fully observed, dry and within slope limits before a sliver can become open space. */
    private boolean sliverClearance(HierarchicalGrid.Cell cell) {
        var grid = grid();
        if (!plan.hasClearArea(cell)) {
            // No buildable land at all (the cell is entirely road corridor). Adopting it claims
            // nothing buildable, but the cell must still lie on sane terrain: check its rectangle.
            int lim = rules.foundation().maxLocalSlope();
            int x0 = grid.west(cell), z0 = grid.north(cell), side = cell.size();
            for (int z = z0; z < z0 + side; z++) for (int x = x0; x < x0 + side; x++) {
                var s = terrain.at(x, z);
                if (s == null || s.surface() != TerrainSample.Surface.DRY || s.y() == null) return false;
                var w = terrain.at(x - 1, z); if (w != null && w.y() != null && Math.abs(s.y() - w.y()) > lim) return false;
                var n = terrain.at(x, z - 1); if (n != null && n.y() != null && Math.abs(s.y() - n.y()) > lim) return false;
            }
            return true;
        }
        var clear = plan.clearArea(cell);
        int lim = rules.foundation().maxLocalSlope();
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            var s = terrain.at(x, z);
            if (s == null || s.surface() != TerrainSample.Surface.DRY || s.y() == null) return false;
            var w = terrain.at(x - 1, z); if (w != null && w.y() != null && Math.abs(s.y() - w.y()) > lim) return false;
            var n = terrain.at(x, z - 1); if (n != null && n.y() != null && Math.abs(s.y() - n.y()) > lim) return false;
        }
        return true;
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
        if (!plan.hasClearArea(cell)) return false;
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
            boolean sameWorld = remembered.rulesEpoch == rulesEpoch && remembered.ownershipEpoch == ownershipEpoch
                    && remembered.protectionEpoch == protectionEpoch;
            if (!remembered.deferrable && sameWorld) { stats.memoryHits++; stats.rejected++; return null; }
            if (remembered.deferrable && sameWorld && remembered.terrainEpoch == terrainEpoch) { stats.memoryHits++; stats.deferred++; return null; }
            memory.remove(key);
        }
        var clear = plan.clearArea(cell);
        if (!plan.hasClearArea(cell) || clear.width() <= 0 || clear.depth() <= 0) { defer(cell, "街区净空为零", false); return null; }
        // Player-protected / blocked cells: a candidate touching any of them is refused.
        if (!blocked.isEmpty()) {
            for (var b : CityPlan.baseCells(cell)) if (blocked.contains(b)) { defer(cell, "候选范围含玩家保护区", false); return null; }
        }
        if (protectedByIndex(cell)) { defer(cell, "候选范围含玩家保护区", false); return null; }
        int minChunkX = Math.floorDiv(grid().west(cell), 16), maxChunkX = Math.floorDiv(grid().east(cell), 16);
        int minChunkZ = Math.floorDiv(grid().north(cell), 16), maxChunkZ = Math.floorDiv(grid().south(cell), 16);
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            if (territory.ownedByOther(cx, cz, 1)) { defer(cell, "候选范围进入其他城市领地", false); return null; }
        }
        if (cell.level() == 0 ? occupiedBase().contains(cell) : plan.occupied(cell)) { defer(cell, "街区已存在", false); return null; }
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
            // Compare with the west/north neighbour even when that column lies just outside the
            // clear area: a cliff face at the clear boundary must reject the candidate.
            var w = terrain.at(x - 1, z);
            if (w != null && w.y() != null && Math.abs(y - w.y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
            var n = terrain.at(x, z - 1);
            if (n != null && n.y() != null && Math.abs(y - n.y()) > maxLocalSlope) { defer(cell, "局部坡度过陡", false); return null; }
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

    /**
     * True when the formal spatial index holds a PLAYER_PROTECTED claim whose footprint overlaps
     * the candidate cell's rectangle (in world blocks). Query uses the SpatialIndex Rect API on a
     * 16-block bucket grid; the planner still discovers protected cells via its own logic.
     */
    private boolean protectedByIndex(HierarchicalGrid.Cell cell) {
        if (spatialIndex == null) return false;
        var g = grid();
        var rect = new SpatialIndex.Rect(g.west(cell), g.north(cell), cell.size(), cell.size());
        for (var hit : spatialIndex.query(rect)) if (hit.claim().role() == SpatialIndex.Role.PLAYER_PROTECTED) return true;
        return false;
    }

    /** Road elevation: terrain at the centre of the clear area, fallback 64. */
    private int roadElevation(HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        int cx = c.x() + c.width() / 2, cz = c.z() + c.depth() / 2;
        var s = terrain.at(cx, cz);
        return s != null && s.y() != null ? s.y() : 64;
    }

    private void defer(HierarchicalGrid.Cell cell, String reason, boolean deferrable) {
        memory.put(key(cell), new Memory(terrainEpoch, ownershipEpoch, rulesEpoch, protectionEpoch, reason, deferrable));
        if (deferrable) stats.deferred++; else stats.rejected++;
    }

    private static String key(HierarchicalGrid.Cell cell) { return cell.level() + ":" + cell.i() + ":" + cell.j(); }
}
