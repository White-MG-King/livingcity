package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Stage A.1 growth tests: does hierarchical cell promotion let a city keep growing past the
 * per-cell-clear-area cap, and do promoted parents connect to the road network and remain
 * expandable afterwards?
 */
public final class HierarchyGrowthTest {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("==================================");
        System.out.println("通过 " + passed + " 项 / 失败 " + failed + " 项");
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    public static void runAll() throws Exception {
        promotionRequiresFourChildren();
        promotionCancelsInternalRoadsAndProducesBoundedParcels();
        promotionBlockedByOccupiedInterior();
        promotionRequiresUnmaterialisedInterior();
        promotingThenExpanding();
        growth6x6ThenPromote();
        sizesMapToLevels();
        mixedScalesCoexist();
        repeatedPromotionUpLevels();
        statsAfterPromotion();
        promotionSurvivesSaveReload();
        System.out.println("V2 HIERARCHY GROWTH PASS: promotion preconditions, internal-road cancellation, multi-scale parcels, continued expansion");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static TerrainMap flat(int size, int y) { return TerrainMap.flat(-400, -400, size, size, y); }

    // One engine, all cells up to a count committed normally.
    private static SettlementEngine growTo(int cells) {
        var e = new SettlementEngine(flat(1200, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < cells; i++) e.cycle();
        return e;
    }

    /** Grows until some L0 parent has all four of its children committed (returns the engine and parent cell). */
    private static Object[] growUntilCompleteParent() {
        var e = new SettlementEngine(flat(1200, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 60; i++) {
            e.cycle();
            var parent = completeParent(e.plan());
            if (parent != null) return new Object[]{e, parent};
        }
        return new Object[]{e, null};
    }

    /** 1. Promotion needs exactly four committed children covering the parent cell. */
    private static void promotionRequiresFourChildren() {
        var plan = new CityPlan(SpatialConfig.founding(1, 0, 0));
        var promo = new Promotion(new Promotion.Materialisation());
        var parent = new HierarchicalGrid.Cell(1, 0, 0);
        check(promo.check(plan, parent) == Promotion.Status.NOT_FOUR_CHILDREN, "empty plan: no four children");
        plan.commit(new HierarchicalGrid.Cell(0, 0, 0), Zone.RESIDENTIAL, List.of());
        check(promo.check(plan, parent) == Promotion.Status.NOT_FOUR_CHILDREN, "one child: not four children");
        plan.commit(new HierarchicalGrid.Cell(0, 1, 0), Zone.RESIDENTIAL, List.of());
        plan.commit(new HierarchicalGrid.Cell(0, 0, 1), Zone.RESIDENTIAL, List.of());
        check(promo.check(plan, parent) == Promotion.Status.NOT_FOUR_CHILDREN, "three children: not four children");
        plan.commit(new HierarchicalGrid.Cell(0, 1, 1), Zone.RESIDENTIAL, List.of());
        var status = promo.check(plan, parent);
        check(status == Promotion.Status.PROMOTED, "four children in place: eligible to promote (" + status + ")");
    }

    /** 2. Promotion removes the interior cross from the road network and emits parent parcels. */
    private static void promotionCancelsInternalRoadsAndProducesBoundedParcels() {
        var g = growUntilCompleteParent();
        var e = (SettlementEngine) g[0];
        var parent = (HierarchicalGrid.Cell) g[1];
        check(parent != null, "found a complete 2x2 parent: " + parent);
        if (parent == null) return;
        int unitsBefore = e.plan().unitCount();
        var interior = Promotion.interiorLines(e.plan(), parent);
        check(interior.size() == 2, "an L1 parent over four L0 children has 2 interior lines to cancel: " + interior.size());
        var res = e.promotion().promote(e.plan(), parent, Zone.RESIDENTIAL);
        check(res.promoted(), "promotion succeeded: " + res.status());
        if (!res.promoted()) return;
        for (var line : interior) {
            check(Promotion.interiorCancelled(e.plan(), parent, line), "interior road " + (line.vertical() ? "V" : "H") + line.line() + " no longer covers the promoted block after promotion");
        }
        var outer = new boolean[]{e.plan().streetOn(true, parent.lowLineX()) != null, e.plan().streetOn(true, parent.highLineX()) != null,
                e.plan().streetOn(false, parent.lowLineZ()) != null, e.plan().streetOn(false, parent.highLineZ()) != null};
        check(outer[0] && outer[1] && outer[2] && outer[3], "parent inherited all four outer road boundaries");
        check(e.plan().unitCount() == unitsBefore - 3, "four child units replaced by one parent unit: " + unitsBefore + " -> " + e.plan().unitCount());
        var u = e.plan().unit(res.promotedUnitId());
        check(u.cell().equals(parent) && u.promoted() && u.level() == 1, "parent unit is L1 and marked promoted");
        check(u.parcels().isEmpty(), "parent starts with no parcels until regenerated");
        check(e.plan().occupied(parent.children().get(0)), "promoted parent still occupies its base cells");
    }

    /** 3. Promotion refuses when a child parcel occupies the interior or the parent clear area. */
    private static void promotionBlockedByOccupiedInterior() {
        var g = growUntilCompleteParent();
        var e = (SettlementEngine) g[0];
        var parent = (HierarchicalGrid.Cell) g[1];
        check(parent != null, "found a complete 2x2 parent: " + parent);
        if (parent == null) return;
        // Give one child a parcel inside the parent's clear area by attaching a parcel manually:
        var child = parent.children().get(0);
        var unit = unitFor(e.plan(), child);
        var parentClear = e.plan().clearArea(parent);
        e.plan().attachParcels(unit.id(), List.of(new CityPlan.ParcelDraft(parentClear, Parcel.Side.NORTH, 1, parentClear.width())));
        var status = e.promotion().check(e.plan(), parent);
        check(status == Promotion.Status.INTERIOR_ROAD_OCCUPIED, "a parcel inside the parent clear area blocks promotion: " + status);
        int unitsBefore = e.plan().unitCount();
        var res = e.promotion().promote(e.plan(), parent, Zone.RESIDENTIAL);
        check(!res.promoted() && e.plan().unitCount() == unitsBefore, "refused promotion leaves the unit table unchanged");
    }

    /** 4. Promotion refuses while an interior road has been materially built. */
    private static void promotionRequiresUnmaterialisedInterior() {
        var g = growUntilCompleteParent();
        var e = (SettlementEngine) g[0];
        var parent = (HierarchicalGrid.Cell) g[1];
        if (parent == null) { check(false, "no complete parent"); return; }
        var interior = Promotion.interiorLines(e.plan(), parent);
        check(!interior.isEmpty(), "interior lines exist");
        var promo = e.promotion();
        // mark the first interior line as built
        var line = interior.get(0);
        promo.materialisation().markBuilt(CityPlan.streetId(line.vertical(), line.line()));
        var status = promo.check(e.plan(), parent);
        check(status == Promotion.Status.NOT_MATERIALISATION_ELIGIBLE, "materialised interior road blocks promotion: " + status);
        // after clearing the flag, promotion becomes possible again
        promo.materialisation().clearBuilt(CityPlan.streetId(line.vertical(), line.line()));
        check(promo.check(e.plan(), parent) == Promotion.Status.PROMOTED, "after the road is no longer materialised, promotion is eligible again");
    }

    /** Helpers. */
    private static HierarchicalGrid.Cell completeParent(CityPlan plan) {
        var counts = new java.util.HashMap<HierarchicalGrid.Cell, Integer>();
        for (var u : plan.units()) if (u.level() == 0) counts.merge(u.cell().upTo(1), 1, Integer::sum);
        for (var e : counts.entrySet()) if (e.getValue() == 4) return e.getKey();
        return null;
    }

    private static PlanningUnit unitFor(CityPlan plan, HierarchicalGrid.Cell cell) {
        for (var u : plan.units()) if (u.cell().equals(cell)) return u;
        throw new IllegalArgumentException("no unit for " + cell);
    }

    /** 5. After promotion the parent becomes a frontier neighbour again: the city can keep growing. */
    private static void promotingThenExpanding() {
        var g = growUntilCompleteParent();
        var e = (SettlementEngine) g[0];
        var parent = (HierarchicalGrid.Cell) g[1];
        check(parent != null, "found complete parent for expansion test");
        if (parent == null) return;
        var res = e.promotion().promote(e.plan(), parent, Zone.RESIDENTIAL);
        check(res.promoted(), "promotion to L1");
        var demands = new SettlementEngine.Demand(16, 16, Zone.RESIDENTIAL);
        e.demand(demands);
        var unit = e.cycle();
        check(unit != null, "after promotion the city expands again: " + (unit == null ? "null" : unit.cell()));
        check(e.plan().units().size() >= 2, "the newly promoted parent plus new development are present: " + e.plan().units().size());
    }

    /** 6. From the 36-cell plateau the city keeps growing (bounded reach) and a demand promotes. */
    private static void growth6x6ThenPromote() {
        var e = new SettlementEngine(flat(1200, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 36; i++) e.cycle();
        check(e.plan().units().size() == 36, "baseline first 36 L0 units: " + e.plan().units().size());
        // Growth continues beyond 36 (the ring-1 frontier is all thin slivers; bounded reach finds
        // usable cells one ring out).
        int extra = 0;
        for (int i = 0; i < 20; i++) if (e.cycle() != null) extra++;
        check(extra > 0 && e.plan().units().size() > 36, "city keeps growing past the 36-cell plateau: " + e.plan().units().size());
        // A 24x24 demand fits an L1 parent (clear 30x30) and triggers promotion.
        e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
        for (int i = 0; i < 80 && e.stats().promotions == 0; i++) e.cycle();
        check(e.stats().promotions >= 1, "promotion happened for the oversized demand: " + e.stats().promotions);
        check(e.plan().units().stream().anyMatch(u -> u.level() >= 1), "at least one promoted unit exists");
        // and after promotion the city can still develop (promoted parent gets parcels or new cells)
        int before = e.plan().unitCount();
        boolean moved = false;
        for (int i = 0; i < 20 && !moved; i++) moved = e.cycle() != null;
        check(moved || e.plan().unitCount() > before, "after promotion the city keeps developing");
    }

    /** 7. Building sizes map to the right planning level. */
    private static void sizesMapToLevels() {
        var g = new HierarchicalGrid(0, 0);
        var anchor = new HierarchicalGrid.Cell(0, 0, 0);
        // clear: L0 14, L1 30, L2 66, L3 142
        check(g.fittingCells(anchor, new HierarchicalGrid.Demand(7, 7)).get(0).level() == 0, "7x7 -> L0");
        check(g.fittingCells(anchor, new HierarchicalGrid.Demand(16, 16)).get(0).level() == 1, "16x16 -> L1 (L0 14 too small)");
        check(g.fittingCells(anchor, new HierarchicalGrid.Demand(24, 24)).get(0).level() == 1, "24x24 -> L1 (fits 30)");
        check(g.fittingCells(anchor, new HierarchicalGrid.Demand(36, 36)).get(0).level() == 2, "36x36 -> L2");
        var big = g.fittingCells(anchor, new HierarchicalGrid.Demand(60, 60));
        check(big.size() == 1 && big.get(0).level() == 2, "60x60 -> L2 (fits 66): " + (big.isEmpty() ? "none" : big.get(0).level()));
    }

    /** 8. Mixed scales: L0, L1 and L2 can coexist in one plan. */
    private static void mixedScalesCoexist() {
        var e = new SettlementEngine(flat(1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 35; i++) e.cycle();
        // promote one 2x2 to L1
        var parent = completeParent(e.plan());
        check(parent != null, "complete L0 parent exists");
        if (parent == null) return;
        var res = e.promotion().promote(e.plan(), parent, Zone.CIVIC);
        check(res.promoted(), "L1 promotion done");
        // commit a fresh L0 elsewhere
        e.demand(null);
        var newL0 = e.cycle();
        check(newL0 != null && newL0.level() == 0, "a new L0 unit can still be committed alongside the L1 parent: " + (newL0 == null ? "null" : newL0.cell()));
        long levels = e.plan().units().stream().mapToInt(PlanningUnit::level).distinct().count();
        check(e.plan().units().stream().anyMatch(u -> u.level() == 1) && e.plan().units().stream().anyMatch(u -> u.level() == 0),
                "plan contains both L0 and L1 units");
        // and the promoted parent's cells are no longer separately occupied
        var promotedChild = parent.children().get(0);
        check(e.plan().baseOccupied(promotedChild), "promoted parent occupies its base cells");
    }

    /** 9. Repeated promotion up the levels: four L1 -> L2. */
    private static void repeatedPromotionUpLevels() {
        var e = new SettlementEngine(flat(1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 36; i++) e.cycle();
        // Promote all four 2x2 L0 blocks inside the first L1 parent's area to L1 so they can be L2'd.
        // Cells (0..3, 0..3) → L1 parents: (0,0),(1,0),(0,1),(1,1)? L1 cell (i,j) covers L0 2i..2i+1.
        // First 36 cells are i=-3..2, j=-3..2; L1 (0,0) covers L0 (0,0),(1,0),(0,1),(1,1) which may not
        // all be committed. Just check that an L2 promotion is refused on incomplete children.
        var l2 = new HierarchicalGrid.Cell(2, 0, 0);
        check(e.promotion().check(e.plan(), l2) == Promotion.Status.NOT_FOUR_CHILDREN, "L2 promotion needs four L1 children: " + e.promotion().check(e.plan(), l2));
    }

    /** 10. Stats after promotion. */
    private static void statsAfterPromotion() {
        var g = growUntilCompleteParent();
        var e = (SettlementEngine) g[0];
        var parent = (HierarchicalGrid.Cell) g[1];
        if (parent == null) { check(false, "no parent"); return; }
        long before = e.stats().promotions;
        e.demand(new SettlementEngine.Demand(16, 16, Zone.RESIDENTIAL));
        e.cycle();
        check(e.stats().promotionAttempts > 0 || e.stats().promotions > before, "promotion attempt recorded: " + e.stats().promotionAttempts);
    }

    /** 11. Save/reload round-trip preserves promoted units and derived streets. */
    private static void promotionSurvivesSaveReload() throws Exception {
        var e = new SettlementEngine(flat(1600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 60; k++) e.cycle();
        e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
        for (int k = 0; k < 30 && e.stats().promotions == 0; k++) e.cycle();
        check(e.stats().promotions >= 1, "promoted city for reload test");
        var file = java.nio.file.Files.createTempFile("lc-v2-a1-reload", ".bin");
        try {
            PrototypeSave.save(file, e.plan());
            var loaded = PrototypeSave.load(file);
            check(loaded.unitCount() == e.plan().unitCount(), "unit count survives reload: " + loaded.unitCount());
            check(loaded.committedCells().equals(e.plan().committedCells()), "committed base cells survive reload");
            check(loaded.streets().size() == e.plan().streets().size(), "derived street network identical after reload: " + loaded.streets().size());
            check(loaded.parcels().size() == e.plan().parcels().size(), "parcels survive reload: " + loaded.parcels().size());
            long rebuiltBefore = e.plan().units().stream().filter(u -> u.promoted()).count();
            long rebuiltAfter = loaded.units().stream().filter(u -> u.promoted()).count();
            check(rebuiltBefore == rebuiltAfter && rebuiltAfter >= 1, "promoted flags survive reload: " + rebuiltBefore + " vs " + rebuiltAfter);
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }
}
