package citysim;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Stage A.3 / A3-1 regression: land-area audit conservation and funnel numbers.
 *
 * <p>Every column of a committed unit must land in exactly one bucket; the six buckets must sum
 * to gross. Expected values were measured from the committed A.2 prototype on flat terrain:
 * a single L0 block is 20x20 = 400 columns, its four wall corridors reserve 204 columns leaving a
 * 14x14 clear area (196), cut into two 7x7 parcels eroded by setback 1 to two 5x5 = 50 usable.
 * Measured 20-cell flat: gross 8000 / road 5712 / setback 720 / terrain 0 / residual 818 /
 * foundation 0 / usable 750 (9.38%).
 */

public final class AreaAuditTest {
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
        System.out.println("通过 " + passed + " 项 / 失败 " + failed + " 项");
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static SettlementEngine grow(int cells, int terrainSize) {
        var terrain = TerrainMap.flat(-400, -400, terrainSize, terrainSize, 64);
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < cells; i++) e.cycle();
        return e;
    }

    private static void conservationOnFlat() {
        System.out.println("-- conservation on flat 20/36/60 cells");
        for (int cells : new int[]{20, 36, 60}) {
            var e = grow(cells, 1200);
            var s = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
            boolean allOk = s.violations() == 0 && s.total() == s.gross() && s.units() == e.plan().unitCount();
            for (var a : s.unitAreas()) if (a.total() != a.gross()) allOk = false;
            check(allOk, "flat " + cells + ": six buckets sum to gross for every unit (units=" + s.units()
                    + " gross=" + s.gross() + " usable=" + s.get(AreaAudit.Bucket.FINAL_USABLE) + ")");
            check(s.get(AreaAudit.Bucket.FINAL_USABLE) > 0, "flat " + cells + ": usable > 0");
            System.out.printf(Locale.ROOT, "    %d cells gross=%d road=%d setback=%d terrain=%d residual=%d foundation=%d usable=%d (%.2f%%)%n",
                    cells, s.gross(), s.get(AreaAudit.Bucket.ROAD_RESERVATIONS), s.get(AreaAudit.Bucket.SETBACKS),
                    s.get(AreaAudit.Bucket.TERRAIN_RESTRICTIONS), s.get(AreaAudit.Bucket.NARROW_RESIDUAL_AREAS),
                    s.get(AreaAudit.Bucket.FOUNDATION_REJECTIONS), s.get(AreaAudit.Bucket.FINAL_USABLE), s.usableRatio() * 100);
        }
    }

    private static void twentyCellFigures() {
        System.out.println("-- 20-cell block audit vs NetArea");
        var e = grow(20, 1200);
        var s = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        var n = NetArea.summarize(e.plan(), e.rules(), e.terrain());
        check(s.gross() == 8000 && n.gross() == 8000, "gross 8000 both audits");
        System.out.println("    NetArea: gross=" + n.gross() + " clear=" + n.clear() + " parcel=" + n.parcelArea()
                + " setbackArea=" + n.setbackArea() + " unfit=" + n.unfitTerrainArea() + " usable=" + n.usable()
                + " residual=" + n.residual());
        System.out.println(AreaAudit.table(s));
        check(s.get(AreaAudit.Bucket.FINAL_USABLE) == 750, "20-cell usable 750");
        check(s.get(AreaAudit.Bucket.ROAD_RESERVATIONS) == 5712, "20-cell road reservations 5712");
        check(s.get(AreaAudit.Bucket.SETBACKS) == 720, "20-cell setbacks 720");
        check(s.get(AreaAudit.Bucket.NARROW_RESIDUAL_AREAS) == 818, "20-cell residual 818");
        check(s.get(AreaAudit.Bucket.TERRAIN_RESTRICTIONS) == 0 && s.get(AreaAudit.Bucket.FOUNDATION_REJECTIONS) == 0,
                "20-cell extra losses (terrain/foundation) 0 on flat");
        check(s.get(AreaAudit.Bucket.FINAL_USABLE) == n.usable(), "audit usable equals NetArea usable (750)");
        check(s.total() == 8000, "20-cell conservation: 5712+720+818+0+0+750 = 8000");
    }

    private static void uniformColumns() {
        System.out.println("-- every column of one L0 block classified");
        var e = new SettlementEngine(TerrainMap.flat(-400, -400, 1200, 1200, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        e.cycle();
        var u = e.plan().units().get(0);
        var s = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        var a = AreaAudit.auditUnit(e.plan(), e.rules(), e.terrain(), u);
        check(a.gross() == 400, "one L0 unit gross=400");
        check(a.total() == 400, "buckets sum 400");
        check(a.get(AreaAudit.Bucket.ROAD_RESERVATIONS) == 204, "L0 walls reserve 204 of 400 columns (14x14 clear=196)");
        check(a.get(AreaAudit.Bucket.SETBACKS) + a.get(AreaAudit.Bucket.NARROW_RESIDUAL_AREAS)
                + a.get(AreaAudit.Bucket.FINAL_USABLE) == 196, "L0 clear area 14x14=196 columns");
        check(a.usable() == 50, "single cell usable 50 (two 7x7 parcels eroded by setback 1: 2 x 5x5)");
    }

    private static void openSpaceCrossTab() {
        System.out.println("-- OPEN_SPACE units: columns cross-tab, not a bucket");
        var e = grow(120, 1200);
        var s = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        long openUnits = e.plan().units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE).count();
        check(openUnits > 0, "a 120-cell flat city created OPEN_SPACE units (" + openUnits + ")");
        check(s.get(AreaAudit.Bucket.FINAL_USABLE) >= 0, "usable exists independent of OPEN_SPACE");
        boolean osHasNoParcel = e.plan().units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE)
                .allMatch(u -> u.parcels().isEmpty());
        check(osHasNoParcel, "OPEN_SPACE units have no parcels");
        if (openUnits > 0) {
            check(s.openSpaceGross() == openUnits * 400, "openSpaceGross counts columns: " + openUnits + " x 400 = " + s.openSpaceGross());
            check(s.openSpaceRoad() > 0 && s.openSpaceResidual() >= 0, "open space columns split road/residual");
            System.out.println("    openUnits=" + openUnits + " openGross=" + s.openSpaceGross()
                    + " openRoad=" + s.openSpaceRoad() + " openResidual=" + s.openSpaceResidual());
        }
        var os = s.zone(Zone.OPEN_SPACE);
        if (os != null) {
            check(os.getOrDefault(AreaAudit.Bucket.FINAL_USABLE, 0L) == 0, "OPEN_SPACE contributes 0 usable columns");
            check(os.getOrDefault(AreaAudit.Bucket.NARROW_RESIDUAL_AREAS, 0L) + os.getOrDefault(AreaAudit.Bucket.SETBACKS, 0L) > 0,
                    "OPEN_SPACE columns are attributed to residual/setback buckets");
        }
    }

    private static void terrainInParcel() {
        System.out.println("-- terrain restriction inside a parcel's buildable envelope");
        var terrain = TerrainMap.flat(-400, -400, 1200, 1200, 64);
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 8; i++) e.cycle();
        var s0 = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        // put water into one column of the first parcel's buildable envelope
        var first = e.plan().parcels().get(0);
        int wx = first.rect().x() + e.rules().parcels().setback() + 1;
        int wz = first.rect().z() + e.rules().parcels().setback() + 1;
        terrain.put(wx, wz, TerrainSample.water(62));
        var s1 = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        check(s1.get(AreaAudit.Bucket.TERRAIN_RESTRICTIONS) == s0.get(AreaAudit.Bucket.TERRAIN_RESTRICTIONS) + 1,
                "one water column inside envelope adds 1 TERRAIN_RESTRICTIONS");
        check(s1.terrainWet() == 1 && s1.terrainMissing() == 0 && s1.terrainSlope() == 0, "terrain reason WET_LAVA counted");
        check(s1.get(AreaAudit.Bucket.FINAL_USABLE) <= s0.get(AreaAudit.Bucket.FINAL_USABLE),
                "usable does not increase when water is placed");
        check(s1.total() == s1.gross(), "conservation holds with terrain loss");
    }

    private static void unitLevelsAndPromotion() {
        System.out.println("-- promotion: parent 40x40 vs four children 4x20x20 usable");
        var terrain = TerrainMap.flat(-400, -400, 1200, 1200, 64);
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 40; i++) e.cycle();
        var before = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        long l0Before = before.level(0) == null ? 0 : before.level(0).getOrDefault(AreaAudit.Bucket.FINAL_USABLE, 0L);
        e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
        for (int i = 0; i < 60 && e.stats().promotions == 0; i++) e.cycle();
        var after = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        check(e.stats().promotions > 0, "demand 24x24 promoted (" + e.stats().promotions + ")");
        check(after.level(1) != null, "audit has a level-1 parent entry");
        if (after.level(1) != null) {
            long l1Usable = after.level(1).getOrDefault(AreaAudit.Bucket.FINAL_USABLE, 0L);
            long l1Gross = after.level(1).values().stream().mapToLong(Long::longValue).sum();
            check(l1Gross == 1600, "one L1 parent gross=1600 (40x40)");
            check(l1Usable >= 0, "L1 parent usable computed");
            System.out.println("    L0 usable before promotion=" + l0Before + " after promotion total="
                    + after.get(AreaAudit.Bucket.FINAL_USABLE) + " L1 usable=" + l1Usable);
        }
        check(after.violations() == 0 && after.total() == after.gross(), "conservation holds after promotion");
    }

    private static void unreachableVerdict() {
        System.out.println("-- unobserved terrain is a deferrable loss, never committed");
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 12; i++) e.cycle();
        var s = AreaAudit.summarize(e.plan(), e.rules(), e.terrain());
        check(s.units() == 12 && s.total() == s.gross(), "infinite flat grows 12 units and conserves");
        check(s.violations() == 0, "no conservation violation");
    }

    private static void run() {
        conservationOnFlat();
        twentyCellFigures();
        uniformColumns();
        openSpaceCrossTab();
        terrainInParcel();
        unitLevelsAndPromotion();
        unreachableVerdict();
    }
}
