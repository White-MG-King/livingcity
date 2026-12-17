package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Actual buildable-area accounting (A2-5). For one committed unit it walks its clear area and
 * deducts, in order:
 * <ol>
 *   <li>road reserved corridors (the cell's clear area already excludes them);</li>
 *   <li>parcel setback from the parcel boundary on every side;</li>
 *   <li>terrain that cannot be built: water / lava, missing observation, steep adjacent slope
 *       beyond the configured local slope, or a foundation refused by the configured limits;</li>
 *   <li>residual slivers that were never cut into parcels.</li>
 * </ol>
 * "Usable" = the area that lies inside at least one parcel, after setback, and whose footprint
 * columns are buildable terrain. It is always ≤ clear area ≤ gross area.
 */
public final class NetArea {
    /** One unit's numbers, all in square blocks. */
    public record UnitArea(long unitId, HierarchicalGrid.Cell cell, int gross, int clear, int parcelArea,
                           int setbackArea, int unfitTerrainArea, int usable, int residual) {}

    public record Summary(int units, int gross, int clear, int parcelArea, int setbackArea,
                          int unfitTerrainArea, int usable, int residual) {
        /** Share of gross area that is actually buildable after all deductions (0..1). */
        public double usableRatio() { return gross == 0 ? 0 : usable / (double) gross; }
    }

    private NetArea() {}

    /** Computes the area accounting of one unit against the terrain snapshot. */
    public static UnitArea of(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, PlanningUnit unit) {
        var grid = plan.grid();
        var cell = unit.cell();
        int side = cell.size();
        int gross = side * side;
        var clear = plan.clearArea(cell);
        int clearArea = clear.width() * clear.depth();
        int parcelArea = 0;
        for (var p : unit.parcels()) parcelArea += p.area();
        int setback = rules.parcels().setback();
        int setbackArea = 0;
        // Unfit terrain columns inside the clear area
        int unfit = 0;
        for (int z = clear.z(); z <= clear.maxZ(); z++) for (int x = clear.x(); x <= clear.maxX(); x++) {
            if (!buildableColumn(terrain, x, z, rules)) unfit++;
        }
        // usable = sum over parcels of (width-2s)*(depth-2s) minus columns in those parcels that
        //   are unfit or whose foundation would be refused.
        int usable = 0;
        int residual = clearArea - parcelArea;
        for (var p : unit.parcels()) {
            var r = p.rect();
            int w = r.width() - 2 * setback, d = r.depth() - 2 * setback;
            if (w <= 0 || d <= 0) continue;
            int good = 0;
            for (int z = r.z() + setback; z <= r.maxZ() - setback; z++)
                for (int x = r.x() + setback; x <= r.maxX() - setback; x++)
                    if (buildableColumn(terrain, x, z, rules)) good++;
            // foundation feasibility check once per parcel (uses the parcel as envelope)
            int targetY = roadElevation(plan, terrain, cell);
            var f = SteppedFoundation.plan(r, r, targetY, terrain::at, rules.foundation());
            if (f.accepted()) usable += good;
        }
        int setbackParcel = Math.max(0, parcelArea - 0); // the part of parcels lost to setbacks is folded into usable
        // Areas reported: clear - parcel = residual slivers. Areas lost to setbacks: parcelArea - usable (when terrain ok) ≈ set aside.
        return new UnitArea(unit.id(), cell, gross, clearArea, parcelArea, Math.max(0, parcelArea - usable),
                unfit, usable, Math.max(0, residual));
    }

    /** A column is buildable if observed dry, and not steeper than the limit against its 4 neighbours. */
    private static boolean buildableColumn(TerrainMap terrain, int x, int z, SettlementEngine.Rules rules) {
        var s = terrain.at(x, z);
        if (s == null || s.surface() != TerrainSample.Surface.DRY || s.y() == null) return false;
        int lim = rules.foundation().maxLocalSlope();
        int[][] d = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (var dd : d) {
            var o = terrain.at(x + dd[0], z + dd[1]);
            if (o != null && o.y() != null && Math.abs(o.y() - s.y()) > lim) return false;
        }
        return true;
    }

    private static int roadElevation(CityPlan plan, TerrainMap terrain, HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        var s = terrain.at(c.x() + c.width() / 2, c.z() + c.depth() / 2);
        return s != null && s.y() != null ? s.y() : 64;
    }

    /** Summary over all units of a plan. */
    public static Summary summarize(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain) {
        int gross = 0, clear = 0, parcel = 0, setback = 0, unfit = 0, usable = 0, residual = 0;
        for (var u : plan.units()) {
            var a = of(plan, rules, terrain, u);
            gross += a.gross(); clear += a.clear(); parcel += a.parcelArea(); setback += a.setbackArea();
            unfit += a.unfitTerrainArea(); usable += a.usable(); residual += a.residual();
        }
        return new Summary(plan.unitCount(), gross, clear, parcel, setback, unfit, usable, residual);
    }
}
