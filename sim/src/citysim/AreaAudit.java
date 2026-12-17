package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Stage A.3 / A3-1: read-only, per-column land audit of a committed {@link CityPlan}.
 *
 * <p>Every column (1x1 square of world blocks) in a committed unit's square block is assigned to
 * exactly one bucket, first match wins:
 * <ol>
 *   <li>{@code ROAD_RESERVATIONS} - the column lies in the reserved corridor of any street wall of
 *       the unit (union of all four walls; corners and crossings counted once);</li>
 *   <li>{@code SETBACKS} - the column lies inside a parcel but within the parcel's setback ring;</li>
 *   <li>{@code TERRAIN_RESTRICTIONS} - the column is build land (inside a parcel's buildable
 *       envelope: parcel eroded by the setback) but is not observed dry and within the terrain
 *       grade limit;</li>
 *   <li>{@code NARROW_RESIDUAL_AREAS} - the column is clear area that is in no parcel (sliver
 *       not cut into parcels by the layout);</li>
 *   <li>{@code FOUNDATION_REJECTIONS} - the column is in a parcel's buildable envelope and the
 *       parcel's {@link SteppedFoundation} plan is refused (then the whole envelope is counted
 *       here; the terrain check has priority and is counted once);</li>
 *   <li>{@code FINAL_USABLE} - everything else: inside a buildable envelope, dry, within the
 *       slope limit, inside a parcel whose foundation is accepted.</li>
 * </ol>
 * The six buckets are disjoint and their sum equals the unit's gross (side*side). All four
 * corridor widths come from the plan's {@code SpatialConfig.roadSpec().reserved(level)} (never a
 * hard-coded table). No plan, terrain or rule is modified. OPEN_SPACE units are reported as a
 * separate zone cross-tab: their columns are classified by the same buckets (walls are road
 * reservations, the clear remainder is residual) and are NOT a bucket of their own.
 */
public final class AreaAudit {
    /** Land-loss funnel buckets; a column belongs to exactly one. */
    public enum Bucket { ROAD_RESERVATIONS, SETBACKS, TERRAIN_RESTRICTIONS, NARROW_RESIDUAL_AREAS, FOUNDATION_REJECTIONS, FINAL_USABLE }

    /** Per-row breakdown inside TERRAIN_RESTRICTIONS and FOUNDATION_REJECTIONS. */
    public enum Reason { NONE, MISSING, WET_LAVA, SLOPE, FOUNDATION }

    public record UnitArea(long unitId, int level, Zone zone, int gross, int side, int width, int depth,
                           EnumMap<Bucket, Long> buckets, long terrainMissing, long terrainWet,
                           long terrainSlope, long foundationRejected, long parcelsArea, int parcelCount,
                           int clearWidth, int clearDepth, boolean foundationAccepted) {
        public UnitArea {
            buckets = copy(buckets);
        }
        public long get(Bucket b) { return buckets.getOrDefault(b, 0L); }
        /** Sum of all six buckets. Must equal gross. */
        public long total() { long s = 0; for (long v : buckets.values()) s += v; return s; }
        public long usable() { return get(Bucket.FINAL_USABLE); }
        public double ratio() { return gross == 0 ? 0 : usable() / (double) gross; }
        public double fraction(Bucket b) { return gross == 0 ? 0 : get(b) / (double) gross; }
    }

    /** Global funnel: totals in gross-column units (1 gross = 1 world column). */
    public record Summary(int units, long gross, EnumMap<Bucket, Long> buckets, long terrainMissing,
                          long terrainWet, long terrainSlope, long foundationRejected, long openSpaceGross,
                          long openSpaceRoad, long openSpaceResidual, long violations,
                          EnumMap<Zone, EnumMap<Bucket, Long>> byZone,
                          Map<Integer, EnumMap<Bucket, Long>> byLevel,
                          List<UnitArea> unitAreas) {
        public Summary {
            buckets = copy(buckets);
        }
        public long get(Bucket b) { return buckets.getOrDefault(b, 0L); }
        public double fraction(Bucket b) { return gross == 0 ? 0 : get(b) / (double) gross; }
        public long total() { long s = 0; for (long v : buckets.values()) s += v; return s; }
        public double usableRatio() { return gross == 0 ? 0 : get(Bucket.FINAL_USABLE) / (double) gross; }
        public EnumMap<Bucket, Long> zone(Zone z) { return byZone.get(z); }
        public Map<Bucket, Long> level(int l) { return byLevel.get(l); }
    }

    private AreaAudit() {}

    private static EnumMap<Bucket, Long> copy(EnumMap<Bucket, Long> m) {
        var out = new EnumMap<Bucket, Long>(Bucket.class);
        for (var b : Bucket.values()) out.put(b, m.getOrDefault(b, 0L));
        return out;
    }

    /** Audits every committed unit of {@code plan}; terrain is read-only. */
    public static Summary summarize(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain) {
        Objects.requireNonNull(plan);
        Objects.requireNonNull(rules);
        Objects.requireNonNull(terrain);
        var total = new EnumMap<Bucket, Long>(Bucket.class);
        for (var b : Bucket.values()) total.put(b, 0L);
        var byZone = new EnumMap<Zone, EnumMap<Bucket, Long>>(Zone.class);
        var byLevel = new java.util.TreeMap<Integer, EnumMap<Bucket, Long>>();
        var areas = new ArrayList<UnitArea>();
        long gross = 0, tMissing = 0, tWet = 0, tSlope = 0, fRej = 0, osGross = 0, osRoad = 0, osResidual = 0, violations = 0;
        for (var u : plan.units()) {
            var a = auditUnit(plan, rules, terrain, u);
            areas.add(a);
            gross += a.gross();
            if (a.total() != a.gross()) violations++;
            for (var b : Bucket.values()) total.put(b, total.get(b) + a.get(b));
            tMissing += a.terrainMissing();
            tWet += a.terrainWet();
            tSlope += a.terrainSlope();
            fRej += a.foundationRejected();
            byZone.computeIfAbsent(u.zone(), z -> new EnumMap<>(Bucket.class));
            var zt = byZone.get(u.zone());
            for (var b : Bucket.values()) zt.put(b, zt.getOrDefault(b, 0L) + a.get(b));
            byLevel.computeIfAbsent(a.level(), l -> new EnumMap<>(Bucket.class));
            var lt = byLevel.get(a.level());
            for (var b : Bucket.values()) lt.put(b, lt.getOrDefault(b, 0L) + a.get(b));
            if (u.zone() == Zone.OPEN_SPACE) {
                osGross += a.gross();
                osRoad += a.get(Bucket.ROAD_RESERVATIONS);
                osResidual += a.get(Bucket.NARROW_RESIDUAL_AREAS) + a.get(Bucket.SETBACKS)
                        + a.get(Bucket.TERRAIN_RESTRICTIONS) + a.get(Bucket.FOUNDATION_REJECTIONS) + a.get(Bucket.FINAL_USABLE);
            }
        }
        return new Summary(plan.unitCount(), gross, total, tMissing, tWet, tSlope, fRej, osGross, osRoad, osResidual,
                violations, byZone, byLevel, List.copyOf(areas));
    }

    /** Audits one committed unit. */
    public static UnitArea auditUnit(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, PlanningUnit unit) {
        var grid = plan.grid();
        var cell = unit.cell();
        int side = cell.size();
        int w0 = grid.west(cell), e0 = grid.east(cell), n0 = grid.north(cell), s0 = grid.south(cell);
        var roads = new HashSet<String>();
        // 1. Union of the four wall corridors of this cell (reserved widths from the plan spec).
        var corridor = new SpatialIndex.Rect[4];
        corridor[0] = plan.wallCorridor(cell, true, true);
        corridor[1] = plan.wallCorridor(cell, true, false);
        corridor[2] = plan.wallCorridor(cell, false, true);
        corridor[3] = plan.wallCorridor(cell, false, false);
        int setback = rules.parcels().setback();
        var buckets = new EnumMap<Bucket, Long>(Bucket.class);
        for (var b : Bucket.values()) buckets.put(b, 0L);
        long tMissing = 0, tWet = 0, tSlope = 0, fRej = 0;
        var parcelRects = new ArrayList<SpatialIndex.Rect>();
        int parcelsArea = 0;
        boolean anyFoundationAccepted = false;
        var parcelAccepted = new HashMap<SpatialIndex.Rect, Boolean>();
        for (var p : unit.parcels()) {
            parcelRects.add(p.rect());
            parcelsArea += p.area();
            boolean ok = foundationAccepted(plan, rules, terrain, cell, p.rect());
            parcelAccepted.put(p.rect(), ok);
            if (ok) anyFoundationAccepted = true;
        }
        int clearW = plan.clearArea(cell).width(), clearD = plan.clearArea(cell).depth();
        for (int z = n0; z < n0 + side; z++) {
            for (int x = w0; x < w0 + side; x++) {
                // 1. road reservation: any of the four wall corridors (union; corner counted once)
                boolean road = false;
                for (var c : corridor) if (c.contains(x, z)) { road = true; break; }
                if (road) { buckets.put(Bucket.ROAD_RESERVATIONS, buckets.get(Bucket.ROAD_RESERVATIONS) + 1); continue; }
                // 2. parcel with setback / buildable envelope
                SpatialIndex.Rect parcel = null;
                for (var r : parcelRects) if (r.contains(x, z)) { parcel = r; break; }
                if (parcel == null) {
                    buckets.put(Bucket.NARROW_RESIDUAL_AREAS, buckets.get(Bucket.NARROW_RESIDUAL_AREAS) + 1);
                    continue;
                }
                int bx = parcel.x() + setback, bz = parcel.z() + setback;
                int bMaxX = parcel.maxX() - setback, bMaxZ = parcel.maxZ() - setback;
                if (x < bx || x > bMaxX || z < bz || z > bMaxZ) {
                    buckets.put(Bucket.SETBACKS, buckets.get(Bucket.SETBACKS) + 1);
                    continue;
                }
                // 3. terrain restriction on build land
                var reason = terrainReason(terrain, x, z, rules.foundation().maxLocalSlope());
                if (reason != Reason.NONE) {
                    buckets.put(Bucket.TERRAIN_RESTRICTIONS, buckets.get(Bucket.TERRAIN_RESTRICTIONS) + 1);
                    if (reason == Reason.MISSING) tMissing++;
                    else if (reason == Reason.WET_LAVA) tWet++;
                    else if (reason == Reason.SLOPE) tSlope++;
                    continue;
                }
                // 4. foundation refusal (whole envelope counted here, checked once per parcel)
                if (!parcelAccepted.getOrDefault(parcel, false)) {
                    buckets.put(Bucket.FOUNDATION_REJECTIONS, buckets.get(Bucket.FOUNDATION_REJECTIONS) + 1);
                    fRej++;
                    continue;
                }
                buckets.put(Bucket.FINAL_USABLE, buckets.get(Bucket.FINAL_USABLE) + 1);
            }
        }
        return new UnitArea(unit.id(), unit.level(), unit.zone(), side * side, side, clearW, clearD, buckets,
                tMissing, tWet, tSlope, fRej, parcelsArea, unit.parcels().size(), clearW, clearD,
                anyFoundationAccepted);
    }

    /** Single-column terrain verdict inside a buildable envelope (observed dry, grade within limit). */
    private static Reason terrainReason(TerrainMap terrain, int x, int z, int maxSlope) {
        var s = terrain.at(x, z);
        if (s == null || s.surface() == TerrainSample.Surface.UNKNOWN || s.y() == null) return Reason.MISSING;
        if (s.surface() != TerrainSample.Surface.DRY) return Reason.WET_LAVA;
        var w = terrain.at(x - 1, z);
        if (w != null && w.y() != null && Math.abs(s.y() - w.y()) > maxSlope) return Reason.SLOPE;
        var n = terrain.at(x, z - 1);
        if (n != null && n.y() != null && Math.abs(s.y() - n.y()) > maxSlope) return Reason.SLOPE;
        return Reason.NONE;
    }

    /** Whether SteppedFoundation accepts this parcel as a base envelope at the cell's road elevation. */
    private static boolean foundationAccepted(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain,
                                              HierarchicalGrid.Cell cell, SpatialIndex.Rect parcel) {
        int targetY = roadElevation(plan, terrain, cell);
        return SteppedFoundation.plan(parcel, parcel, targetY, terrain::at, rules.foundation()).accepted();
    }

    private static int roadElevation(CityPlan plan, TerrainMap terrain, HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        if (c.width() <= 1 && c.depth() <= 1) {
            var s = terrain.at(c.x(), c.z());
            return s != null && s.y() != null ? s.y() : 64;
        }
        int cx = c.x() + c.width() / 2, cz = c.z() + c.depth() / 2;
        var s = terrain.at(cx, cz);
        return s != null && s.y() != null ? s.y() : 64;
    }

    /** One-line CSV header for reproducible reports. */
    public static String csvHeader() {
        return "units,gross,road,setback,terrain,narrow_residual,foundation,usable,usable_ratio,open_space_gross,open_space_road,open_space_residual,violations";
    }

    /** One-line CSV row of a summary (all areas in world columns). */
    public static String csvRow(Summary s) {
        return String.format(java.util.Locale.ROOT, "%d,%d,%d,%d,%d,%d,%d,%d,%.5f,%d,%d,%d,%d", s.units(), s.gross(),
                s.get(Bucket.ROAD_RESERVATIONS), s.get(Bucket.SETBACKS), s.get(Bucket.TERRAIN_RESTRICTIONS),
                s.get(Bucket.NARROW_RESIDUAL_AREAS), s.get(Bucket.FOUNDATION_REJECTIONS), s.get(Bucket.FINAL_USABLE),
                s.usableRatio(), s.openSpaceGross(), s.openSpaceRoad(), s.openSpaceResidual(), s.violations());
    }

    /** Human-readable funnel table (Chinese labels, aligned). */
    public static String table(Summary s) {
        var sb = new StringBuilder();
        sb.append("gross=").append(s.gross()).append(" columns (1 column = 1x1 block); units=").append(s.units()).append('\n');
        String[] labels = {"道路预留 ROAD_RESERVATIONS", "退界 SETBACKS", "地形 TERRAIN_RESTRICTIONS",
                "窄条/残余 NARROW_RESIDUAL_AREAS", "地基拒绝 FOUNDATION_REJECTIONS", "最终可用 FINAL_USABLE"};
        for (int i = 0; i < Bucket.values().length; i++) {
            var b = Bucket.values()[i];
            double pct = s.gross() == 0 ? 0 : s.get(b) * 100.0 / s.gross();
            sb.append(String.format(java.util.Locale.ROOT, "  %-34s %12d  %6.2f%%%n", labels[i], s.get(b), pct));
        }
        sb.append(String.format(java.util.Locale.ROOT, "  sum=%d (conservation %s)%n", s.total(), s.total() == s.gross() ? "OK" : "VIOLATION"));
        return sb.toString();
    }
}
