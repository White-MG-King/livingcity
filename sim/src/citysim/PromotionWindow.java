package citysim;

import java.util.ArrayList;
import java.util.List;

/**
 * Promotion windows: 2×2 L0-aligned blocks at the level above, with how many of the four child
 * cells are already committed. A complete window (4/4) can be promoted now (subject to the
 * {@link Promotion} preconditions); a nearly complete one (3/4) can be completed by developing
 * the missing cell next — this is what "promotion-guided growth" prioritises.
 */
public final class PromotionWindow {
    /** Parent cell at {@code level} and how many of its base cells are occupied (0..4^level). */
    public record Window(HierarchicalGrid.Cell parent, int occupiedBase, int requiredBase, int missing) {
        public boolean complete() { return missing == 0; }
        public boolean nearlyComplete() { return missing > 0 && missing <= requiredBase / 4 + 1; }
    }

    private PromotionWindow() {}

    /**
     * Enumerates L1 windows (2×2 L0 cells) derived from the occupied L0 set: for every L0 cell
     * its parent L1; counts how many of the 4 children are occupied.
     */
    public static List<Window> level1(CityPlan plan) {
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var u : plan.units()) for (var c : CityPlan.baseCells(u.cell())) occupied.add(c);
        var parents = new java.util.LinkedHashSet<HierarchicalGrid.Cell>();
        for (var c : occupied) parents.add(c.upTo(1));
        var out = new ArrayList<Window>();
        for (var p : parents) {
            int n = 0;
            for (var k : p.children()) if (occupied.contains(k)) n++;
            out.add(new Window(p, n, 4, 4 - n));
        }
        out.sort(java.util.Comparator.comparingInt((Window w) -> w.parent().i()).thenComparingInt(w -> w.parent().j()));
        return List.copyOf(out);
    }

    /** Windows that can be promoted right now (all four children committed and present as units). */
    public static List<Window> completeLevel1(CityPlan plan) {
        return level1(plan).stream().filter(w -> w.complete() && unitAt(plan, w.parent()) == null).toList();
    }

    /**
     * The set of L0 cells that, if developed next, would complete (or nearly complete) an L1
     * window. A candidate in this set gets a scoring bonus in promotion-guided growth.
     */
    public static java.util.Set<HierarchicalGrid.Cell> completingCells(CityPlan plan) {
        var out = new java.util.HashSet<HierarchicalGrid.Cell>();
        for (var w : level1(plan)) {
            if (w.complete()) continue;
            if (w.occupiedBase() >= 1) {
                for (var k : w.parent().children()) if (!plan.baseOccupied(k)) out.add(k);
            }
        }
        return out;
    }

    private static PlanningUnit unitAt(CityPlan plan, HierarchicalGrid.Cell cell) {
        for (var u : plan.units()) if (u.cell().equals(cell)) return u;
        return null;
    }
}
