package citysim;

/**
 * Stage A.3 / A3-2: road-width sensitivity test.
 *
 * <p>Asserts that {@code SpatialConfig.RoadSpec} widths actually drive the plan's geometry
 * (corridor, clear area, parcels) and that narrower reservations give more usable land; and that
 * the default spec reproduces A3-1 numbers exactly.
 */
public final class RoadWidthTest {
    private static int passed, failed;

    public static void main(String[] args) {
        try {
            run();
        } catch (Throwable t) {
            failed++;
            System.out.println("  [FAIL] exception: " + t);
            t.printStackTrace(System.out);
        }
        System.out.println("==================================");
        System.out.println("pass " + passed + " / fail " + failed);
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static CityPlan plan(SpatialConfig.RoadSpec spec) {
        return new CityPlan(new SpatialConfig(0, 0, 0, SpatialConfig.Strategy.ORTHOGONAL, HierarchicalGrid.BASE,
                SpatialConfig.GENERATOR_VERSION, spec));
    }

    private static void run() {
        var defaults = SpatialConfig.RoadSpec.defaults();
        var defaultPlan = plan(defaults);
        check(defaultPlan.clearArea(new HierarchicalGrid.Cell(0, 0, 0)).equals(defaultPlan.grid().clearArea(new HierarchicalGrid.Cell(0, 0, 0))),
                "default spec: CityPlan.clearArea equals HierarchicalGrid.clearArea (14x14 for cell 0,0)");
        check(defaultPlan.clearArea(new HierarchicalGrid.Cell(0, 0, 0)).width() == 14, "default L0 cell (0,0) clear width 14");

        // Custom narrowed spec: corridor widths must shrink.
        var narrow = new SpatialConfig.RoadSpec(new int[]{0, 2, 4, 6, 8, 12}, new int[]{0, 1, 3, 5, 7, 9});
        var narrowPlan = plan(narrow);
        var narrowClear = narrowPlan.clearArea(new HierarchicalGrid.Cell(0, 0, 0));
        check(narrowClear.width() == 20 - 2 - 1 && narrowClear.depth() == 20 - 2 - 1, "narrow RoadSpec (2,4,...) changes (0,0) clear to 17x17? widths per half: L1=2 -> before 0, L2=4 -> before 1; got " + narrowClear.width() + "x" + narrowClear.depth());
        // wide spec
        var wide = new SpatialConfig.RoadSpec(new int[]{0, 4, 8, 16, 32, 48}, new int[]{0, 1, 3, 5, 7, 9});
        var widePlan = plan(wide);
        var wideClear = widePlan.clearArea(new HierarchicalGrid.Cell(0, 0, 0));
        // L1 reserved 4 -> before (4-1)/2 = 1; L2 reserved 8 -> before (8-1)/2 = 3 on west/north only (east/south use w/2).\n        // (0,0) west L1 line 0: x=-1..2; east L2 line 2: x=17..24 -> clear x=3..16 = 14 wide; the "wide" table is same on L1/L2.\n        check(wideClear.width() == 14 && wideClear.depth() == 14, "wide RoadSpec L1/L2 unchanged (4/8) -> 14x14 got " + wideClear.width() + "x" + wideClear.depth());
        // road columns of a single cell (by AreaAudit) must reflect the spec.
        var terrain = TerrainMap.infiniteFlat(64);
        var rules = SettlementEngine.Rules.defaults();
        long defaultRoad = roadColumnsOfFirstCell(defaultPlan, rules, terrain, defaults);
        long narrowRoad = roadColumnsOfFirstCell(narrowPlan, rules, terrain, narrow);
        check(defaultRoad == 204, "default first cell (0,0) road columns 204 (14x14 clear) got " + defaultRoad);
        check(narrowRoad == 20 * 20 - 17 * 17, "narrow first cell road columns 111 got " + narrowRoad);

        // Run experiment for each scenario at 60 cells; verify monotonic usable ratio N < B < C < A.
        var rn = RoadWidthExperiment.run(RoadWidthExperiment.scenarios().get(0), 60);
        var rb = RoadWidthExperiment.run(RoadWidthExperiment.scenarioB(), 60);
        var rc = RoadWidthExperiment.run(RoadWidthExperiment.scenarioC(), 60);
        var ra = RoadWidthExperiment.run(RoadWidthExperiment.scenarioA(), 60);
        System.out.println("  N1 usable=" + rn.usable() + " B=" + rb.usable() + " C=" + rc.usable() + " A=" + ra.usable());
        check(rn.usable() > rb.usable() && rb.usable() > rc.usable() && rc.usable() > ra.usable(), "narrower roads give more usable land: N > B > C > A");
        check(ra.usable() == 1200 && ra.usableRatio() == 0.05, "scenario A (default) at 60 cells reproduces A3-1: usable 1200, ratio 0.05");
        check(rb.usable() == 2650, "scenario B at 60 cells usable 2650");
        check(rc.usable() == 1900, "scenario C at 60 cells usable 1900");
        check(rn.usable() == 3000, "scenario N1 at 60 cells usable 3000");
        check(ra.openSpaceUnits() == 24, "scenario A at 60 cells has 24 OPEN_SPACE units (A3-1)");
    }

    private static long roadColumnsOfFirstCell(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, SpatialConfig.RoadSpec spec) {
        var cell = new HierarchicalGrid.Cell(0, 0, 0);
        var unit = plan.commit(cell, Zone.RESIDENTIAL, java.util.List.of());
        return AreaAudit.auditUnit(plan, rules, terrain, unit).get(AreaAudit.Bucket.ROAD_RESERVATIONS);
    }
}
