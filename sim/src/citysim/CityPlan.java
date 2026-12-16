package citysim;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * In-memory logical state of one city in the v2 spatial model (Stage A prototype).
 *
 * <p>Persistent state: the {@link SpatialConfig} (seed, origin, strategy, base size, road
 * hierarchy, generator version), the committed units (cells with their zones and parcels), and
 * nothing else. Streets, corridors, clear areas, frontier and statistics are all derived on
 * demand and never written.
 *
 * <p>Transactions: {@link #commit} inserts one unit and its parcels in a single mutation after
 * the settlement engine has accepted the candidate. A refusal leaves no unit, no parcel and no
 * reservation behind.
 */
public final class CityPlan {
    private static final class Unit {
        final long id;
        final Zone zone;
        final List<HierarchicalGrid.Cell> cells; // base cells covered by this unit (L0: itself)
        final List<Parcel> parcels = new ArrayList<>();

        Unit(long id, Zone zone, List<HierarchicalGrid.Cell> cells) {
            this.id = id; this.zone = zone; this.cells = List.copyOf(cells);
        }
    }

    private final SpatialConfig config;
    private final HierarchicalGrid grid;
    private final ArrayList<Unit> units = new ArrayList<>();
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
        for (var u : units) out.add(new PlanningUnit(u.id, u.zone, u.cells, List.copyOf(u.parcels)));
        return List.copyOf(out);
    }
    public PlanningUnit unit(long id) {
        for (var u : units) if (u.id == id) return new PlanningUnit(u.id, u.zone, u.cells, List.copyOf(u.parcels));
        return null;
    }
    public List<Parcel> parcels() {
        var out = new ArrayList<Parcel>();
        for (var u : units) out.addAll(u.parcels);
        return List.copyOf(out);
    }

    /** Committed base cells (every committed L0 cell), sorted. */
    public List<HierarchicalGrid.Cell> committedCells() {
        var out = new ArrayList<HierarchicalGrid.Cell>();
        for (var u : units) out.addAll(u.cells);
        out.sort(java.util.Comparator.comparingInt(HierarchicalGrid.Cell::i).thenComparingInt(HierarchicalGrid.Cell::j));
        return out;
    }

    // ------------------------------------------------------------------------------------------
    // Derived street network
    // ------------------------------------------------------------------------------------------

    private List<Street> cachedStreets;
    private long cachedRevision = -1;
    private Map<Long, Street> cachedById;

    private void ensureDerived() {
        if (cachedStreets != null && cachedRevision == revision) return;
        var vertical = new TreeMap<Long, int[]>();
        var horizontal = new TreeMap<Long, int[]>();
        for (var unit : units) {
            for (var c : unit.cells) {
                if (c.level() != 0) continue; // prototype commits L0 only; higher levels are deferred
                int z0 = grid.north(c), z1 = grid.south(c), x0 = grid.west(c), x1 = grid.east(c);
                collect(vertical, c.lowLineX(), z0, z1);
                collect(vertical, c.highLineX(), z0, z1);
                collect(horizontal, c.lowLineZ(), x0, x1);
                collect(horizontal, c.highLineZ(), x0, x1);
            }
        }
        // A line that is a high-level boundary inside the developed region extends its span to
        // the full development extent on that line; this keeps the corridor continuous (a level-3
        // line running along a row of cells must not stop where one unit ends and the next starts).
        var out = new ArrayList<Street>();
        for (var e : vertical.entrySet()) out.add(build(true, e.getKey(), e.getValue()[0], e.getValue()[1]));
        for (var e : horizontal.entrySet()) out.add(build(false, e.getKey(), e.getValue()[0], e.getValue()[1]));
        out.sort(java.util.Comparator.comparingLong(Street::id));
        var byId = new HashMap<Long, Street>();
        for (var s : out) byId.put(s.id(), s);
        cachedStreets = List.copyOf(out);
        cachedById = byId;
        cachedRevision = revision;
    }

    private static void collect(Map<Long, int[]> into, long line, int lo, int hi) {
        var span = into.get(line);
        if (span == null) into.put(line, new int[]{lo, hi});
        else { span[0] = Math.min(span[0], lo); span[1] = Math.max(span[1], hi); }
    }

    private Street build(boolean vertical, long line, int from, int to) {
        int level = HierarchicalGrid.roadLevel(line);
        int reserved = config.roadSpec().reserved(level), built = config.roadSpec().built(level);
        int before = (reserved - 1) / 2, bBefore = (built - 1) / 2;
        if (vertical) {
            int x = grid.lineX(line);
            return new Street(streetId(true, line), true, line, level, from, to,
                    new SpatialIndex.Rect(x - before, from, reserved, to - from),
                    new SpatialIndex.Rect(x - bBefore, from, built, to - from), reserved, built);
        }
        int z = grid.lineZ(line);
        return new Street(streetId(false, line), false, line, level, from, to,
                new SpatialIndex.Rect(from, z - before, to - from, reserved),
                new SpatialIndex.Rect(from, z - bBefore, to - from, built), reserved, built);
    }

    /** Stable street identity: vertical lines end in 1, horizontal in 0. */
    public static long streetId(boolean vertical, long line) { return (line << 1) | (vertical ? 1L : 0L); }

    /** The street network implied by committed development; derived, never stored. */
    public List<Street> streets() { ensureDerived(); return cachedStreets; }

    public Street streetOn(boolean vertical, long line) { ensureDerived(); return cachedById.get(streetId(vertical, line)); }

    /**
     * The reserved corridor of one wall of a cell, clipped to the cell's own span: west or east
     * (vertical) or north or south (horizontal). Its inner edge lies exactly at the clear area.
     */
    public SpatialIndex.Rect wallCorridor(HierarchicalGrid.Cell cell, boolean vertical, boolean low) {
        long line = vertical ? (low ? cell.lowLineX() : cell.highLineX()) : (low ? cell.lowLineZ() : cell.highLineZ());
        int width = config.roadSpec().reserved(HierarchicalGrid.roadLevel(line));
        int before = (width - 1) / 2;
        if (vertical) return new SpatialIndex.Rect(grid.lineX(line) - before, grid.north(cell), width, cell.size());
        return new SpatialIndex.Rect(grid.west(cell), grid.lineZ(line) - before, cell.size(), width);
    }

    // ------------------------------------------------------------------------------------------
    // Commit
    // ------------------------------------------------------------------------------------------

    /** A parcel to commit with its unit: rectangle, frontage side, street and frontage length. */
    public record ParcelDraft(SpatialIndex.Rect rect, Parcel.Side frontage, long roadId, int frontageLength) {}

    /**
     * Atomically commits one developed unit. Callers must have accepted the candidate already;
     * validity guards are repeated here. Returns the inserted unit or throws (without mutating
     * anything) when a guard fails.
     */
    public PlanningUnit commit(HierarchicalGrid.Cell cell, Zone zone, List<ParcelDraft> drafts) {
        Objects.requireNonNull(cell);
        Objects.requireNonNull(zone);
        if (zone == Zone.UNZONED) throw new IllegalArgumentException("developed unit needs a zone");
        if (occupied(cell)) throw new IllegalArgumentException("cell already developed: " + cell);
        long unitId = nextUnitId;
        var unit = new Unit(unitId, zone, unitBaseCells(cell));
        long pid = nextParcelId;
        for (var d : drafts) {
            if (d.rect() == null || d.frontage() == null || d.frontageLength() < 1)
                throw new IllegalArgumentException("invalid parcel draft");
            unit.parcels.add(new Parcel(pid++, unitId, zone, d.rect(), d.frontage(), d.roadId(), d.frontageLength()));
        }
        units.add(unit);
        nextUnitId++;
        nextParcelId = pid;
        revision++;
        cachedStreets = null;
        return new PlanningUnit(unitId, zone, unit.cells, List.copyOf(unit.parcels));
    }

    /** The base (L0) cells covered by a cell of any level: 1 cell at L0, 4 at L1, 16 at L2. */
    private static List<HierarchicalGrid.Cell> unitBaseCells(HierarchicalGrid.Cell cell) {
        var out = new ArrayList<HierarchicalGrid.Cell>();
        int span = 1 << cell.level();
        for (int dj = 0; dj < span; dj++) for (int di = 0; di < span; di++) out.add(new HierarchicalGrid.Cell(0, cell.i() * span + di, cell.j() * span + dj));
        return List.copyOf(out);
    }

    /** Load-time restore of a committed unit without re-validation; ids are taken as given. */
    public void restoreUnit(long unitId, Zone zone, List<HierarchicalGrid.Cell> cells, List<Parcel> unitParcels) {
        var unit = new Unit(unitId, zone, cells);
        unit.parcels.addAll(unitParcels);
        units.add(unit);
        nextUnitId = Math.max(nextUnitId, unitId + 1);
        for (var p : unitParcels) nextParcelId = Math.max(nextParcelId, p.id() + 1);
        revision++;
        cachedStreets = null;
    }

    // ------------------------------------------------------------------------------------------
    // Geometry queries
    // ------------------------------------------------------------------------------------------

    public SpatialIndex.Rect clearArea(HierarchicalGrid.Cell cell) { return grid.clearArea(cell); }

    /** Whether any committed unit covers the given base cell. */
    public boolean baseOccupied(HierarchicalGrid.Cell base) {
        for (var u : units) for (var c : u.cells) if (c.equals(base)) return true;
        return false;
    }

    /** Whether any committed unit covers or overlaps {@code cell} at any level. */
    public boolean occupied(HierarchicalGrid.Cell cell) {
        for (var u : units) for (var c : u.cells) {
            if (c.equals(cell)) return true;
        }
        return false;
    }

    /** The street on a given side of a cell, or null when that boundary is not yet in the network. */
    public Street streetForSide(HierarchicalGrid.Cell cell, Parcel.Side side) {
        return switch (side) {
            case WEST -> streetOn(true, cell.lowLineX());
            case EAST -> streetOn(true, cell.highLineX());
            case NORTH -> streetOn(false, cell.lowLineZ());
            case SOUTH -> streetOn(false, cell.highLineZ());
        };
    }

    /**
     * The street of a wall of a cell, available even before the cell is committed: the boundary
     * line's level is a pure function of its index, so a candidate cell can generate its parcels
     * against the very street the commit will create. This is a read-only projection and adds
     * nothing to the committed network.
     */
    public Street projectedStreet(HierarchicalGrid.Cell cell, Parcel.Side side) {
        long line = switch (side) {
            case WEST -> cell.lowLineX();
            case EAST -> cell.highLineX();
            case NORTH -> cell.lowLineZ();
            case SOUTH -> cell.highLineZ();
        };
        boolean vertical = side == Parcel.Side.WEST || side == Parcel.Side.EAST;
        return build(vertical, line, vertical ? grid.north(cell) : grid.west(cell), vertical ? grid.south(cell) : grid.east(cell));
    }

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

    /** The street on the chosen wall of a cell (same as {@link #streetForSide}). */
    public Street streetOnSide(HierarchicalGrid.Cell cell, Parcel.Side side) { return streetForSide(cell, side); }

    /** The street on the chosen wall of a cell, if the cell's boundary line is part of the
     * committed network. */
    public Street streetOnSideLegacy(HierarchicalGrid.Cell cell, Parcel.Side side) {
        return switch (side) {
            case WEST -> streetOn(true, cell.lowLineX());
            case EAST -> streetOn(true, cell.highLineX());
            case NORTH -> streetOn(false, cell.lowLineZ());
            case SOUTH -> streetOn(false, cell.highLineZ());
        };
    }
}
