package citysim;

import java.util.List;

/**
 * Stage A.3 / A3-7: formal {@link SpatialIndex} player-protection integration test.
 *
 * <p>Verifies that a {@code PLAYER_PROTECTED} claim registered in a real SpatialIndex refuses any
 * candidate whose world-block rectangle overlaps the claim, while candidates that do not overlap
 * the claim can still commit; and that the legacy block set still works.
 */
public final class ProtectionIndexTest {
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

    private static SpatialIndex.Claim protectedClaim(int id, int x, int z, int w, int d) {
        return new SpatialIndex.Claim(new SpatialIndex.Key(1, "prot-" + id, "player"), SpatialIndex.Role.PLAYER_PROTECTED,
                new SpatialIndex.Rect(x, z, w, d), SpatialIndex.Vertical.ALL, List.of());
    }

    private static void run() {
        var terrain = TerrainMap.infiniteFlat(64);
        var rules = SettlementEngine.Rules.defaults();
        // Index protects a small block inside cell (0,0) (world 0..19 both axes): e.g. (5,5)-(8,8).
        var index = new SpatialIndex();
        index.occupy(protectedClaim(1, 5, 5, 4, 4));
        // Cell (0,0) overlaps the claim; cell (1,0) (world x 20..39) does not.
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), rules);
        e.protectionIndex(index);
        var c00 = new HierarchicalGrid.Cell(0, 0, 0);
        var c10 = new HierarchicalGrid.Cell(0, 1, 0);
        var frontier = e.frontier(1);
        check(frontier.stream().noneMatch(c -> c.cell().equals(c00)), "frontier omits protected cell (0,0)");
        check(frontier.stream().anyMatch(c -> c.cell().equals(c10)), "frontier keeps unprotected cell (1,0)");

        // cycle() must not commit the protected cell; it grows elsewhere and stays off it.
        for (int i = 0; i < 30; i++) e.cycle();
        int committed = e.plan().committedCells().size();
        check(committed > 0, "city still grows around protection (" + committed + " cells)");
        boolean touched = e.plan().committedCells().stream().anyMatch(c -> e.plan().grid().west(c) < 9
                && e.plan().grid().east(c) >= 5 && e.plan().grid().north(c) < 9 && e.plan().grid().south(c) >= 5);
        check(!touched, "no committed cell overlaps the protected rectangle");
        // after protectionChanged(), the engine still refuses it
        index.occupy(protectedClaim(2, 100, 100, 4, 4)); // ahead of frontier growth; still probe the claim directly
        check(index.query(new SpatialIndex.Rect(100, 100, 4, 4)).stream().anyMatch(h -> h.claim().role() == SpatialIndex.Role.PLAYER_PROTECTED), "claim 2 present in index");
        e.protectionChanged();
        for (int i = 0; i < 40; i++) e.cycle();
        int committed2 = e.plan().committedCells().size();
        boolean hit2 = e.plan().committedCells().stream().anyMatch(c -> {
            var g = e.plan().grid();
            return g.west(c) < 104 && g.east(c) >= 100 && g.north(c) < 104 && g.south(c) >= 100;
        });
        check(!hit2, "second protection claim (after protectionChanged) also not touched");
        check(committed2 >= committed, "city kept growing after index change (" + committed2 + ")");

        // legacy block() still works without an index.
        var e2 = new SettlementEngine(terrain, new SettlementEngine.Territory(), rules);
        e2.block(c00);
        for (int i = 0; i < 10; i++) e2.cycle();
        check(e2.plan().committedCells().stream().noneMatch(c -> c.equals(c00)), "legacy block() still refuses a cell without index");

        // Full-block protection in index refuses a cell whose rectangle touches it at the boundary.
        var index3 = new SpatialIndex();
        index3.occupy(protectedClaim(3, 20, 20, 20, 20)); // cell (1,1) is 20..39 both axes
        var e3 = new SettlementEngine(terrain, new SettlementEngine.Territory(), rules);
        e3.protectionIndex(index3);
        for (int i = 0; i < 20; i++) e3.cycle();
        // check: no committed cell's full rectangle is inside the protected block [20..39]x[20..39]
        boolean hit3 = e3.plan().committedCells().stream().anyMatch(c -> {
            var g = e3.plan().grid();
            return g.west(c) >= 20 && g.east(c) <= 39 && g.north(c) >= 20 && g.south(c) <= 39;
        });
        check(!hit3, "a protected 20x20 block (cell (1,1)) is never committed");
    }
}
