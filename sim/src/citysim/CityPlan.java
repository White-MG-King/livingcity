package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * In-memory logical state of one city in the v2 spatial model (Stage A.1 prototype, with
 * hierarchical cell promotion).
 *
 * <p>Persistent state: the {@link SpatialConfig} and the committed units. A unit is either
 * - a base unit at L0, owning its single base cell and its parcels; or
 * - a promoted unit at some level L>0, the result of {@link Promotion#promote}: it owns the
 *   4^L base cells of its cell, its internal L0 units are removed from the table, and its
 *   interior roads (any street line strictly inside the frontier of the promoted block) are
 *   no longer generated.
 *
 * <p>Road geometry is derived on demand from the set of committed units' *boundary* lines:
 * the boundary of a unit is its cell's outer walls. A promoted parent's boundary lines are
 * exactly the outer walls of the 2x2 child block, so promotion simply drops the four child
 * cells' wall contributions and adds the parent's; the two middle lines (which used to be
 * L0 walls, level 2) are no longer in the network at all — not cancelled, not downgraded,
 * simply no longer generated, because the network is derived, never stored.
 */
public final class CityPlan {
    private static final class Unit {
        final long id;
        final Zone zone;
        final HierarchicalGrid.Cell cell; // the unit's own level cell; cells below are implied
        final boolean rebuilt;
        final List<Parcel> parcels = new ArrayList<>();

        Unit(long id, Zone zone, HierarchicalGrid.Cell cell, boolean rebuilt) {
            this.id = id; this.zone = zone; this.cell = cell; this.rebuilt = rebuilt;
        }
    }

    private final SpatialConfig config;
    private final HierarchicalGrid grid;
    private final ArrayList<Unit> units = new ArrayList<>();
    private final Map<Long, Parcel> parcelById = new HashMap<>();
    private long nextUnitId = 1, nextParcelId = 1;
    private long revision;

    public CityPlan(SpatialConfig config) {
        this.config = Objects.requireNonNull(config);
        this.grid = new HierarchicalGrid(config.originX(), config.originZ());
    }

    public SpatialConfig config() { return config; }
    public HierarchicalGrid grid() { return grid; }
    public long revision() { return revision; }
    public int unitCount() { return units.size(); }

    public List<PlanningUnit> units() {
        var out = new ArrayList<PlanningUnit>();
        for (var u : units) out.add(view(u));
        return List.copyOf(out);
    }

    private static PlanningUnit view(Unit u) {
        return new PlanningUnit(u.id, u.zone, u.cell, List.copyOf(u.parcels), u.rebuilt);
    }

    public PlanningUnit unit(long id) {
        for (var u : units) if (u.id == id) return view(u);
        return null;
    }

    public List<Parcel> parcels() {
        var out = new ArrayList<Parcel>();
        for (var u : units) out.addAll(u.parcels);
        return List.copyOf(out);
    }

    /**
     * Base-level cells covered by committed development: for a promoted parent, the 4^L cells of
     * its rectangle. Sorted, and one entry per base cell (no duplicates thanks to the
     * non-overlap invariant of {@link #occupied}).
     */
    public List<HierarchicalGrid.Cell> committedCells() {
        var out = new ArrayList<HierarchicalGrid.Cell>();
        for (var u : units) {
            if (u.cell.level() == 0) out.add(u.cell);
            else out.addAll(baseCells(u.cell));
        }
        out.sort(Comparator.comparingInt(HierarchicalGrid.Cell::i).thenComparingInt(HierarchicalGrid.Cell::j));
        return out;
    }

    /** The L0 cells covered by a cell of any level: 1 at L0, 4 at L1, 16 at L2. */
    public static List<HierarchicalGrid.Cell> baseCells(HierarchicalGrid.Cell cell) {
        if (cell.level() == 0) return List.of(cell);
        int span = 1 << cell.level();
        var out = new ArrayList<HierarchicalGrid.Cell>(span * span);
        for (int dj = 0; dj < span; dj++) for (int di = 0; di < span; di++) out.add(new HierarchicalGrid.Cell(0, cell.i() * span + di, cell.j() * span + dj));
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------------------------------
    // Derived street network
    // ------------------------------------------------------------------------------------------

    private List<Street> cachedStreets;
    private long cachedRevision = -1;
    private Map<Long, Street> cachedById;

    private void ensureDerived() {
        if (cachedStreets != null && cachedRevision == revision) return;
        // Collect wall intervals per line from every unit's own boundary lines only. Intervals
        // are merged only when they overlap or touch: a promoted parent's interior cancels the
        // line there, so the street on that line is split into separate segments on either side
        // (a line may have several segments with a gap in the middle).
        var vertical = new TreeMap<Long, java.util.List<int[]>>();
        var horizontal = new TreeMap<Long, java.util.List<int[]>>();
        for (var unit : units) {
            var c = unit.cell;
            int z0 = grid.north(c), z1 = grid.south(c), x0 = grid.west(c), x1 = grid.east(c);
            collect(vertical, c.lowLineX(), z0, z1);
            collect(vertical, c.highLineX(), z0, z1);
            collect(horizontal, c.lowLineZ(), x0, x1);
            collect(horizontal, c.highLineZ(), x0, x1);
        }
        var out = new ArrayList<Street>();
        for (var e : vertical.entrySet()) for (var seg : merge(e.getValue())) out.add(build(true, e.getKey(), seg[0], seg[1], seg[2]));
        for (var e : horizontal.entrySet()) for (var seg : merge(e.getValue())) out.add(build(false, e.getKey(), seg[0], seg[1], seg[2]));
        out.sort(Comparator.comparingLong(Street::id));
        var byId = new HashMap<Long, Street>();
        for (var s : out) byId.put(s.id(), s);
        cachedStreets = List.copyOf(out);
        cachedById = byId;
        cachedRevision = revision;
    }

    private static void collect(Map<Long, java.util.List<int[]>> into, long line, int lo, int hi) {
        into.computeIfAbsent(line, k -> new ArrayList<>()).add(new int[]{lo, hi});
    }

    /** Merges overlapping/touching intervals and returns {from, to, index} rows in ascending order. */
    private static java.util.List<int[]> merge(java.util.List<int[]> input) {
        input.sort(Comparator.comparingInt(a -> a[0]));
        var out = new ArrayList<int[]>();
        int lo = input.get(0)[0], hi = input.get(0)[1];
        for (int i = 1; i < input.size(); i++) {
            int[] s = input.get(i);
            if (s[0] <= hi) hi = Math.max(hi, s[1]);
            else { out.add(new int[]{lo, hi, out.size()}); lo = s[0]; hi = s[1]; }
        }
        out.add(new int[]{lo, hi, out.size()});
        return out;
    }

    private Street build(boolean vertical, long line, int from, int to, int index) {
        int level = HierarchicalGrid.roadLevel(line);
        // Street reserved corridor follows the plan's RoadSpec (experiment parameter); the
        // built width is the era width of the level. The reserved corridor here is the street
        // redline the parcel must face; the cell's clear area uses the same reserved widths.
        int reserved = config.roadSpec().reserved(level), built = config.roadSpec().built(level);
        int before = (reserved - 1) / 2, bBefore = (built - 1) / 2;
        long id = index == 0 ? streetId(vertical, line) : streetId(vertical, line) + ((long) index << 48);
        if (vertical) {
            int x = grid.lineX(line);
            return new Street(id, true, line, level, from, to,
                    new SpatialIndex.Rect(x - before, from, reserved, to - from),
                    new SpatialIndex.Rect(x - bBefore, from, built, to - from), reserved, built);
        }
        int z = grid.lineZ(line);
        return new Street(id, false, line, level, from, to,
                new SpatialIndex.Rect(from, z - before, to - from, reserved),
                new SpatialIndex.Rect(from, z - bBefore, to - from, built), reserved, built);
    }

    /** Stable street identity: vertical lines end in 1, horizontal in 0. */
    public static long streetId(boolean vertical, long line) { return (line << 1) | (vertical ? 1L : 0L); }

    /** The street network implied by committed development; derived, never stored. */
    public List<Street> streets() { ensureDerived(); return cachedStreets; }

    /** The first (lowest-coordinate) segment on a line, or null when the line has no street. */
    public Street streetOn(boolean vertical, long line) {
        ensureDerived();
        for (var s : cachedStreets) if (s.vertical() == vertical && s.line() == line) return s;
        return null;
    }

    /** All street segments on a line, in ascending span order. */
    public List<Street> streetsOn(boolean vertical, long line) {
        ensureDerived();
        var out = new ArrayList<Street>();
        for (var s : cachedStreets) if (s.vertical() == vertical && s.line() == line) out.add(s);
        return List.copyOf(out);
    }

    /**
     * The reserved corridor of one wall of a cell, clipped to the cell's own span: west/east
     * (vertical) or north/south (horizontal). Its inner edge lies at the clear area.
     */
    public SpatialIndex.Rect wallCorridor(HierarchicalGrid.Cell cell, boolean vertical, boolean low) {
        long line = vertical ? (low ? cell.lowLineX() : cell.highLineX()) : (low ? cell.lowLineZ() : cell.highLineZ());
        int width = config.roadSpec().reserved(HierarchicalGrid.roadLevel(line));
        return vertical ? grid.verticalCorridor(line, grid.north(cell), grid.south(cell), width)
                : grid.horizontalCorridor(line, grid.west(cell), grid.east(cell), width);
    }

    /** Reserved widths of a line's corridor, per the plan's own {@link SpatialConfig.RoadSpec}. */
    public int reservedWidth(long line) { return config.roadSpec().reserved(HierarchicalGrid.roadLevel(line)); }

    /** The street of a wall of a cell, available even before the cell is committed (read-only projection). */
    /**
     * The street a candidate cell's wall would get if committed. Its reserved corridor uses this
     * plan's {@code RoadSpec} (the same width as {@link #wallCorridor}), while the built width is
     * the era width. Not dependent on {@link #streets()} because wall street segments are split
     * where a promoted parent cancels a middle line.
     */
    public Street projectedStreet(HierarchicalGrid.Cell cell, Parcel.Side side) {
        long line = switch (side) {
            case WEST -> cell.lowLineX();
            case EAST -> cell.highLineX();
            case NORTH -> cell.lowLineZ();
            case SOUTH -> cell.highLineZ();
        };
        boolean vertical = side == Parcel.Side.WEST || side == Parcel.Side.EAST;
        int from = vertical ? grid.north(cell) : grid.west(cell), to = vertical ? grid.south(cell) : grid.east(cell);
        int level = HierarchicalGrid.roadLevel(line);
        int reserved = config.roadSpec().reserved(level), built = config.roadSpec().built(level);
        int before = (reserved - 1) / 2, bBefore = (built - 1) / 2;
        if (vertical) {
            int x = grid.lineX(line);
            return new Street(CityPlan.streetId(true, line), true, line, level, from, to,
                    new SpatialIndex.Rect(x - before, from, reserved, to - from),
                    new SpatialIndex.Rect(x - bBefore, from, built, to - from), reserved, built);
        }
        int z = grid.lineZ(line);
        return new Street(CityPlan.streetId(false, line), false, line, level, from, to,
                new SpatialIndex.Rect(from, z - before, to - from, reserved),
                new SpatialIndex.Rect(from, z - bBefore, to - from, built), reserved, built);
    }

    // ------------------------------------------------------------------------------------------
    // Commit
    // ------------------------------------------------------------------------------------------

    /** A parcel to commit with its unit: rectangle, frontage side, street and frontage length. */
    public record ParcelDraft(SpatialIndex.Rect rect, Parcel.Side frontage, long roadId, int frontageLength) {}

    /**
     * Atomically commits one developed unit of any level. Callers must have accepted the
     * candidate already; the decisive guards are repeated here. Returns the inserted unit or
     * throws without mutating anything when a guard fails.
     */
    public PlanningUnit commit(HierarchicalGrid.Cell cell, Zone zone, List<ParcelDraft> drafts) {
        return commit(cell, zone, drafts, false);
    }

    PlanningUnit commit(HierarchicalGrid.Cell cell, Zone zone, List<ParcelDraft> drafts, boolean rebuilt) {
        Objects.requireNonNull(cell);
        Objects.requireNonNull(zone);
        if (zone == Zone.UNZONED) throw new IllegalArgumentException("developed unit needs a zone");
        if (occupied(cell)) throw new IllegalArgumentException("cell already developed: " + cell);
        long unitId = nextUnitId;
        var unit = new Unit(unitId, zone, cell, rebuilt);
        long pid = nextParcelId;
        for (var d : drafts) {
            if (d.rect() == null || d.frontage() == null || d.frontageLength() < 1)
                throw new IllegalArgumentException("invalid parcel draft");
            var parcel = new Parcel(pid++, unitId, zone, d.rect(), d.frontage(), d.roadId(), d.frontageLength());
            unit.parcels.add(parcel);
            parcelById.put(parcel.id(), parcel);
        }
        units.add(unit);
        nextUnitId++;
        nextParcelId = pid;
        revision++;
        cachedStreets = null;
        return view(unit);
    }

    /**
     * Attaches freshly generated parcels to an existing unit (a promoted unit starts with none).
     * Returns the created parcels. Parcel ids continue from the global sequence.
     */
    public List<Parcel> attachParcels(long unitId, List<ParcelDraft> drafts) {
        Unit unit = null;
        for (var u : units) if (u.id == unitId) { unit = u; break; }
        if (unit == null) throw new IllegalArgumentException("unknown unit " + unitId);
        var out = new ArrayList<Parcel>(drafts.size());
        for (var d : drafts) {
            var p = new Parcel(nextParcelId++, unitId, unit.zone, d.rect(), d.frontage(), d.roadId(), d.frontageLength());
            unit.parcels.add(p);
            parcelById.put(p.id(), p);
            out.add(p);
        }
        revision++;
        cachedStreets = null;
        return List.copyOf(out);
    }

    /**
     * Drops all parcels from a unit (used while cascading promotions: intermediate parents only
     * exist to be promoted further, and their parcels would block the parent promotion check).
     */
    void discardParcelsOf(long unitId) {
        for (var u : units) if (u.id == unitId) {
            for (var p : u.parcels) parcelById.remove(p.id());
            u.parcels.clear();
            revision++;
            cachedStreets = null;
            return;
        }
    }

    /** Load-time restore without re-validation; ids are taken as given. */
    public void restoreUnit(long unitId, Zone zone, HierarchicalGrid.Cell cell, List<Parcel> unitParcels, boolean rebuilt) {
        var unit = new Unit(unitId, zone, cell, rebuilt);
        unit.parcels.addAll(unitParcels);
        units.add(unit);
        for (var p : unitParcels) parcelById.put(p.id(), p);
        nextUnitId = Math.max(nextUnitId, unitId + 1);
        for (var p : unitParcels) nextParcelId = Math.max(nextParcelId, p.id() + 1);
        revision++;
        cachedStreets = null;
    }

    /** Remove a unit (used only by promotion, which replaces its children atomically). */
    Unit removeUnit(long unitId) {
        for (int i = 0; i < units.size(); i++) if (units.get(i).id == unitId) {
            return units.remove(i);
        }
        return null;
    }

    /** Re-add a previously removed unit (promotion rollback path). */
    void addBack(Unit unit) {
        units.add(unit);
        units.sort(Comparator.comparingLong(u -> u.id));
    }

    void bumpRevision() { revision++; cachedStreets = null; }

    /**
     * Atomic promotion swap: removes the four child units and inserts one parent unit in their
     * place. The caller (Promotion) has validated all preconditions. Parent parcels start empty;
     * the settlement engine regenerates them for the parent's clear area.
     */
    long promoteChildren(List<PlanningUnit> childUnits, HierarchicalGrid.Cell parent, Zone zone) {
        for (var cu : childUnits) {
            var removed = removeUnit(cu.id());
            if (removed == null) throw new IllegalStateException("promotion child vanished: " + cu.id());
            for (var p : removed.parcels) parcelById.remove(p.id());
        }
        long unitId = nextUnitId++;
        var unit = new Unit(unitId, zone, parent, true);
        units.add(unit);
        revision++;
        cachedStreets = null;
        return unitId;
    }

    /** A snapshot handle so Promotion can perform an atomic multi-unit swap. */
    List<Unit> rawUnits() { return units; }
    long nextUnitId() { return nextUnitId; }
    long nextParcelId() { return nextParcelId; }
    void restoreCounters(long nextUnit, long nextParcel) { this.nextUnitId = nextUnit; this.nextParcelId = nextParcel; }

    // ------------------------------------------------------------------------------------------
    // Geometry queries
    // ------------------------------------------------------------------------------------------

    /**
     * Clear buildable rectangle: strictly inside the four reserved wall corridors, with widths
     * from this plan's own {@link SpatialConfig.RoadSpec} (so experiments can pass a custom
     * spec). For the default spec this equals {@link HierarchicalGrid#clearArea}.
     */
    public SpatialIndex.Rect clearArea(HierarchicalGrid.Cell cell) {
        var westC = wallCorridor(cell, true, true);
        var eastC = wallCorridor(cell, true, false);
        var northC = wallCorridor(cell, false, true);
        var southC = wallCorridor(cell, false, false);
        int x = westC.maxX() + 1, z = northC.maxZ() + 1;
        int w = eastC.x() - x, d = southC.z() - z;
        if (w < 1 || d < 1) return new SpatialIndex.Rect(x, z, 1, 1);
        return new SpatialIndex.Rect(x, z, w, d);
    }

    /** True when the cell has any positive clear area at all under this plan's RoadSpec. */
    public boolean hasClearArea(HierarchicalGrid.Cell cell) {
        var westC = wallCorridor(cell, true, true);
        var eastC = wallCorridor(cell, true, false);
        return eastC.x() > westC.maxX() + 1 && wallCorridor(cell, false, false).z() > wallCorridor(cell, false, true).maxZ() + 1;
    }

    /** Whether any committed unit covers the given base cell. */
    public boolean baseOccupied(HierarchicalGrid.Cell base) {
        for (var u : units) for (var c : baseCells(u.cell)) if (c.equals(base)) return true;
        return false;
    }

    /** Whether any committed unit covers or overlaps {@code cell} at any level. */
    public boolean occupied(HierarchicalGrid.Cell cell) {
        for (var u : units) {
            var c = u.cell;
            if (c.level() == cell.level()) {
                if (c.equals(cell)) return true;
            } else if (c.level() < cell.level()) {
                // committed unit is finer: it occupies `cell` iff it lies inside it
                if (c.upTo(cell.level()).equals(cell)) return true;
            } else {
                // committed unit is coarser: it occupies `cell` iff cell lies inside it
                if (cell.upTo(c.level()).equals(c)) return true;
            }
        }
        return false;
    }

    /** The street on a given side of a cell, or null when that boundary is not yet in the network. */
    public Street streetForSide(HierarchicalGrid.Cell cell, Parcel.Side side) { return projectedStreet(cell, side); }

    /** Shared boundary length (blocks) between a rectangle and a street's reserved corridor. */
    public static int contact(Street street, SpatialIndex.Rect rect) {
        if (street.vertical()) {
            if (rect.maxX() + 1 != street.corridor().x() && rect.x() != street.corridor().maxX() + 1) return 0;
            return overlap(rect.z(), rect.maxZ(), street.from(), street.to() - 1);
        }
        if (rect.maxZ() + 1 != street.corridor().z() && rect.z() != street.corridor().maxZ() + 1) return 0;
        return overlap(rect.x(), rect.maxX(), street.from(), street.to() - 1);
    }

    private static int overlap(int aLo, int aHi, int bLo, int bHi) {
        return Math.max(0, Math.min(aHi, bHi) - Math.max(aLo, bLo) + 1);
    }
}
