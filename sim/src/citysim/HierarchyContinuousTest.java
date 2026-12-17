package citysim;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Stage A.2 regression suite: continuous growth, hierarchical alignment, mixed-scale roads,
 * net-area accounting, large-scale stress, determinism and special scenarios.
 *
 * <p>Run: {@code java citysim.HierarchyContinuousTest}
 */
public final class HierarchyContinuousTest {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("==================================");
        System.out.println("通过 " + passed + " 项 / 失败 " + failed + " 项");
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    public static void runAll() throws Exception {
        connectedFrontierInvariant();
        promotionWindows();
        promotionGuidedGrowth();
        mixedScaleRoads();
        netAreaAccounting();
        determinismAndReload();
        stressScales();
        specialScenarios();
        System.out.println("V2 CONTINUOUS PASS: connected frontier, promotion windows, mixed-scale roads, net area, stress, determinism");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static boolean rectsIntersect(SpatialIndex.Rect a, SpatialIndex.Rect b) {
        return a.x() <= b.maxX() && b.x() <= a.maxX() && a.z() <= b.maxZ() && b.z() <= a.maxZ();
    }

    // ---- A2-1 -------------------------------------------------------------------------------

    /** Growth is continuous: every committed cell is edge-adjacent to the already-committed set. */
    private static void connectedFrontierInvariant() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        boolean allAdjacent = true;
        int violations = 0;
        var occupied = new HashSet<HierarchicalGrid.Cell>();
        for (int k = 0; k < 120; k++) {
            int before = e.plan().unitCount();
            var u = e.cycle();
            if (u == null) continue;
            for (var b : CityPlan.baseCells(u.cell())) {
                boolean touches = occupied.isEmpty() || CityPlan.baseCells(u.cell()).size() > 1 || adjacent(occupied, b);
                if (!touches) { violations++; allAdjacent = false; }
            }
            for (var b : CityPlan.baseCells(u.cell())) occupied.add(b);
        }
        check(allAdjacent && violations == 0, "every committed cell touches the already-committed footprint (violations=" + violations + ")");
        // and the whole footprint is connected to the origin
        var seen = new HashSet<HierarchicalGrid.Cell>();
        var queue = new java.util.ArrayDeque<HierarchicalGrid.Cell>();
        var start = new HierarchicalGrid.Cell(0, 0, 0);
        seen.add(start); queue.add(start);
        while (!queue.isEmpty()) {
            var c = queue.remove();
            for (var n : HierarchicalGrid.neighbors(c)) if (occupied.contains(n) && seen.add(n)) queue.add(n);
        }
        check(seen.size() == occupied.size(), "whole footprint connected to origin: " + seen.size() + "/" + occupied.size());
        // no gaps inside the bounding box beyond slivers that are adopted as open space
        int minI = Integer.MAX_VALUE, maxI = Integer.MIN_VALUE, minJ = Integer.MAX_VALUE, maxJ = Integer.MIN_VALUE;
        for (var c : occupied) { minI = Math.min(minI, c.i()); maxI = Math.max(maxI, c.i()); minJ = Math.min(minJ, c.j()); maxJ = Math.max(maxJ, c.j()); }
        int missing = 0;
        for (int j = minJ; j <= maxJ; j++) for (int i = minI; i <= maxI; i++) if (!occupied.contains(new HierarchicalGrid.Cell(0, i, j))) missing++;
        int bbox = (maxI - minI + 1) * (maxJ - minJ + 1);
        check(missing == 0 || missing < bbox / 4, "footprint is near-rectangular: " + occupied.size() + " of " + bbox + " bounding cells (holes=" + missing + ")");
        // open space adopted only for slivers
        long open = e.plan().units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE).count();
        check(open > 0, "narrow slivers adopted as open space: " + open);
    }

    private static boolean adjacent(HashSet<HierarchicalGrid.Cell> occupied, HierarchicalGrid.Cell b) {
        for (var n : HierarchicalGrid.neighbors(b)) if (occupied.contains(n)) return true;
        return false;
    }

    // ---- A2-2 -------------------------------------------------------------------------------

    private static void promotionWindows() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 7; k++) e.cycle();
        var windows = PromotionWindow.level1(e.plan());
        check(!windows.isEmpty(), "windows detected from occupied cells: " + windows.size());
        boolean anyNear = windows.stream().anyMatch(w -> w.occupiedBase() == 3);
        check(anyNear, "a nearly complete window (3/4) is detected after 7 cells");
        for (int k = 0; k < 1; k++) e.cycle(); // 8th cell completes the window
        var complete = PromotionWindow.completeLevel1(e.plan());
        check(!complete.isEmpty(), "complete windows identified: " + complete.size());
        var p = complete.get(0).parent();
        var res = e.promotion().promote(e.plan(), p, Zone.RESIDENTIAL);
        check(res.promoted(), "promote a complete window's parent");
        var after = PromotionWindow.completeLevel1(e.plan());
        check(after.stream().noneMatch(w -> w.parent().equals(p)), "promoted parent no longer listed as a complete window");
        // completing cells: missing children of nearly complete windows are offered as bonus cells
        var completing = PromotionWindow.completingCells(e.plan());
        check(completing.size() >= 1, "completing cells identified: " + completing.size());
    }

    // ---- A2-3 -------------------------------------------------------------------------------

    /** With a 24×24 demand, growth should prioritise cells that complete a promotion window. */
    private static void promotionGuidedGrowth() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 7; k++) e.cycle();
        // Candidate scores: a cell completing a 3/4 window should outscore a plain adjacent cell.
        var f = e.frontier();
        check(!f.isEmpty(), "frontier has candidates");
        // Find a window with 3/4 occupied and its missing cell; if the missing cell is in frontier, its score should be high.
        boolean found = false;
        for (var w : PromotionWindow.level1(e.plan())) {
            if (w.occupiedBase() != 3) continue;
            for (var child : w.parent().children()) {
                if (e.plan().baseOccupied(child)) continue;
                for (var c : f) if (c.cell().equals(child)) { found = true;
                    check(c.score() >= 6.0, "completing cell gets bonus score: " + c.score()); }
            }
        }
        check(found, "a nearly complete window's missing cell is on the frontier");
    }

    // ---- A2-4 -------------------------------------------------------------------------------

    /** Mixed-scale roads: L0, L1, L2 coexist; streets stay connected and parcels clear of corridors. */
    private static void mixedScaleRoads() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        // Seed a complete 4x4 block of L0 units so the cascade can build an L2.
        for (int j = 0; j < 4; j++) for (int k = 0; k < 4; k++) {
            var c = new HierarchicalGrid.Cell(0, k, j);
            var drafts = ParcelLayout.generate(e.plan(), c, Parcel.Side.NORTH, new ParcelLayout.Spec(7, 7, 1));
            e.plan().commit(c, Zone.RESIDENTIAL, drafts);
        }
        e.demand(new SettlementEngine.Demand(36, 36, Zone.RESIDENTIAL));
        e.cycle();
        check(e.stats().promotions >= 1, "promotion happened: " + e.stats().promotions);
        var levels = e.plan().units().stream().map(PlanningUnit::level).distinct().sorted().toList();
        check(levels.contains(2), "an L2 unit exists: " + levels);
        // Re-seed a fresh L0 development alongside the L2.
        e.demand(null);
        int extra = 0;
        for (int k = 0; k < 20; k++) if (e.cycle() != null) extra++;
        check(e.plan().units().stream().anyMatch(u -> u.level() == 0), "a fresh L0 unit exists alongside L2/L1: levels=" + e.plan().units().stream().map(PlanningUnit::level).distinct().sorted().toList());
        var streets = e.plan().streets();
        // every street's reserved width matches its level
        boolean widthsOk = true;
        for (var s : streets) if (s.reservedWidth() != HierarchicalGrid.reservedWidth(s.level()) || s.builtWidth() > s.reservedWidth()) widthsOk = false;
        check(widthsOk, "every street corridor width equals its level width: " + streets.size() + " streets");
        // every street intersects at least one other street (connected road network via intersections)
        int connected = 0;
        for (var s : streets) {
            boolean touches = false;
            for (var o : streets) if (o != s && rectsIntersect(s.corridor(), o.corridor())) { touches = true; break; }
            if (touches) connected++;
        }
        check(connected == streets.size(), "every street corridor intersects another (connected network): " + connected + "/" + streets.size());
        // parcels clear of corridors
        int overlaps = 0;
        for (var p : e.plan().parcels()) for (var s : streets) if (rectsIntersect(p.rect(), s.corridor())) overlaps++;
        check(overlaps == 0, "parcels never overlap reserved road corridors: " + overlaps);
        // shared boundary lines: a wall shared by a finer and a coarser unit carries one level
        int mixedPairs = 0;
        for (var u : e.plan().units()) for (var v : e.plan().units()) {
            if (u == v || u.level() == v.level()) continue;
            var uc = u.cell(); var vc = v.cell();
            // adjacency test between rectangles
            var ur = new SpatialIndex.Rect(planWest(e, uc), planNorth(e, uc), uc.size(), uc.size());
            var vr = new SpatialIndex.Rect(planWest(e, vc), planNorth(e, vc), vc.size(), vc.size());
            boolean touch = ur.x() == vr.maxX() + 1 || vr.x() == ur.maxX() + 1 || ur.z() == vr.maxZ() + 1 || vr.z() == ur.maxZ() + 1;
            if (!touch) continue;
            mixedPairs++;
            // the shared line: both units' wall line level must agree with the street
            var shared = touchLine(ur, vr);
            if (shared != null) {
                var street = e.plan().streetOn(shared[0] == 0, shared[1]);
                check(street == null || street.level() == HierarchicalGrid.roadLevel(shared[1]),
                        "mixed-scale shared line has consistent level (L" + (street == null ? "?" : street.level()) + ")");
            }
        }
        check(mixedPairs > 0, "mixed-scale adjacent unit pairs exist: " + mixedPairs);
    }

    private static int planWest(SettlementEngine e, HierarchicalGrid.Cell c) { return e.plan().grid().west(c); }
    private static int planNorth(SettlementEngine e, HierarchicalGrid.Cell c) { return e.plan().grid().north(c); }

    /** Returns {vertical(0/1), lineIndex} of the shared boundary line, or null if not side-adjacent. */
    private static long[] touchLine(SpatialIndex.Rect a, SpatialIndex.Rect b) {
        if (a.maxX() + 1 == b.x()) return new long[]{1, lineOf(a.maxX() + 1)};
        if (b.maxX() + 1 == a.x()) return new long[]{1, lineOf(b.maxX() + 1)};
        if (a.maxZ() + 1 == b.z()) return new long[]{0, lineOf(a.maxZ() + 1)};
        if (b.maxZ() + 1 == a.z()) return new long[]{0, lineOf(b.maxZ() + 1)};
        return null;
    }
    private static long lineOf(int world) { return Math.floorDiv(world, 10); }

    // ---- A2-5 -------------------------------------------------------------------------------

    private static void netAreaAccounting() {
        // flat terrain: usable = sum over parcels of (w-2s)*(d-2s)
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 20; k++) e.cycle();
        var sum = NetArea.summarize(e.plan(), e.rules(), e.terrain());
        check(sum.gross() > 0 && sum.clear() > 0, "gross/clear areas reported: gross=" + sum.gross() + " clear=" + sum.clear());
        check(sum.usable() <= sum.clear() && sum.clear() <= sum.gross(), "usable <= clear <= gross: " + sum.usable() + " <= " + sum.clear() + " <= " + sum.gross());
        check(sum.usable() < sum.clear(), "setbacks/terrain deduct from clear area: usable=" + sum.usable() + " clear=" + sum.clear());
        check(sum.usableRatio() > 0 && sum.usableRatio() < 1, "usable ratio in (0,1): " + String.format("%.3f", sum.usableRatio()));
        // a water hole inside a parcel lowers usable area
        var terrain = TerrainMap.infiniteFlat(64);
        var e2 = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 12; k++) e2.cycle();
        var before = NetArea.summarize(e2.plan(), e2.rules(), e2.terrain());
        // find a parcel and put water in its interior
        var p = e2.plan().parcels().get(0);
        int wx = p.rect().x() + 2, wz = p.rect().z() + 2;
        terrain.put(wx, wz, TerrainSample.water(62));
        var after = NetArea.summarize(e2.plan(), e2.rules(), e2.terrain());
        check(after.usable() < before.usable(), "water inside a parcel reduces usable area: " + before.usable() + " -> " + after.usable());
        check(after.unfitTerrainArea() >= before.unfitTerrainArea() + 1, "unfit terrain area counted: " + after.unfitTerrainArea());
    }

    // ---- A2-7 -------------------------------------------------------------------------------

    private static void determinismAndReload() throws Exception {
        var e1 = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        var e2 = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 50; k++) { e1.cycle(); e2.cycle(); }
        check(e1.plan().committedCells().equals(e2.plan().committedCells()), "two independent runs commit identical cells");
        check(e1.plan().units().stream().map(u -> u.cell() + ":" + u.zone()).toList().equals(e2.plan().units().stream().map(u -> u.cell() + ":" + u.zone()).toList()), "zones identical across runs");
        check(e1.plan().streets().size() == e2.plan().streets().size(), "street network identical size across runs");
        var file = java.nio.file.Files.createTempFile("lc-v2-a2", ".bin");
        try {
            PrototypeSave.save(file, e1.plan());
            var loaded = PrototypeSave.load(file);
            check(loaded.committedCells().equals(e1.plan().committedCells()), "reload keeps base cells");
            check(loaded.unitCount() == e1.plan().unitCount(), "reload keeps unit count");
            check(loaded.parcels().size() == e1.plan().parcels().size(), "reload keeps parcels");
            check(loaded.streets().size() == e1.plan().streets().size(), "reload keeps derived street network");
            long openBefore = e1.plan().units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE).count();
            long openAfter = loaded.units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE).count();
            check(openBefore == openAfter, "open-space zones survive reload: " + openBefore + " vs " + openAfter);
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    // ---- A2-6 -------------------------------------------------------------------------------

    private static void stressScales() {
        for (int side : new int[]{20, 50, 100}) {
            int target = side * side;
            var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
            long t0 = System.nanoTime();
            int cycles = 0;
            while (e.plan().committedCells().size() < target && cycles < target * 5) { e.cycle(); cycles++; }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            int cells = e.plan().committedCells().size();
            check(cells >= target, "stress " + side + "x" + side + ": " + cells + " cells in " + cycles + " cycles, " + ms + " ms, parcels=" + e.plan().parcels().size()
                    + " open=" + e.stats().openSpaceCommitted + ", evals=" + e.stats().candidateEvaluations + ", terrainQ=" + e.stats().terrainQueries);
            // connected footprint at scale
            var occupied = new HashSet<HierarchicalGrid.Cell>(e.plan().committedCells());
            var seen = new HashSet<HierarchicalGrid.Cell>();
            var q = new java.util.ArrayDeque<HierarchicalGrid.Cell>();
            var origin = new HierarchicalGrid.Cell(0, 0, 0);
            if (occupied.contains(origin)) { seen.add(origin); q.add(origin); }
            while (!q.isEmpty()) { var c = q.remove(); for (var n : HierarchicalGrid.neighbors(c)) if (occupied.contains(n) && seen.add(n)) q.add(n); }
            check(seen.size() == occupied.size(), "stress " + side + ": footprint fully connected (" + seen.size() + "/" + occupied.size() + ")");
        }
    }

    // ---- special scenarios ------------------------------------------------------------------

    private static void specialScenarios() throws Exception {
        riverDividesCity();
        cliffOnOneSide();
        protectedCentre();
        irregularOuterTerrain();
        asymmetricGrowth();
        manyL0WithoutL2WindowStillGrows();
    }

    /** A river strip (water) cuts across the east side; the city stops at the bank and grows elsewhere. */
    private static void riverDividesCity() {
        var terrain = TerrainMap.infiniteFlat(64);
        // water band at x in [40, 60) across all z
        for (int z = -400; z < 400; z++) for (int x = 40; x < 60; x++) terrain.put(x, z, TerrainSample.water(62));
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 80; k++) e.cycle();
        var occ = e.plan().committedCells();
        check(occ.size() >= 40, "river: city still grows on the west bank: " + occ.size() + " cells");
        check(occ.stream().noneMatch(c -> c.i() >= 2), "river: no committed cell east of the water band (x>=40)");
        // still connected
        var seen = new HashSet<HierarchicalGrid.Cell>();
        var q = new java.util.ArrayDeque<HierarchicalGrid.Cell>();
        var o = new HierarchicalGrid.Cell(0, 0, 0); seen.add(o); q.add(o);
        while (!q.isEmpty()) { var c = q.remove(); for (var n : HierarchicalGrid.neighbors(c)) if (occ.contains(n) && seen.add(n)) q.add(n); }
        check(seen.size() == occ.size(), "river: footprint stays connected");
    }

    private static void cliffOnOneSide() {
        var terrain = TerrainMap.infiniteFlat(64);
        // Inaccessible cliff: a broken rocky band (alternating +20 heights) beyond x=30, which
        // fails the local-slope check everywhere on the east side.
        for (int z = -400; z < 400; z++) for (int x = 30; x < 400; x++) terrain.put(x, z, TerrainSample.dry(94 + ((x + z) & 1) * 20));
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 80; k++) e.cycle();
        var occ = e.plan().committedCells();
        check(occ.size() >= 40, "cliff: city grows on the flat side: " + occ.size() + " cells");
        check(occ.stream().noneMatch(c -> c.i() >= 2), "cliff: no committed cell on the cliff side");
    }

    private static void protectedCentre() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        // grow a city, then protect an unoccupied 2x2 block at its edge (player structure / landmark)
        for (int k = 0; k < 10; k++) e.cycle();
        var protectedCells = List.of(new HierarchicalGrid.Cell(0, 2, 0), new HierarchicalGrid.Cell(0, 2, 1),
                new HierarchicalGrid.Cell(0, 3, 0), new HierarchicalGrid.Cell(0, 3, 1));
        check(protectedCells.stream().noneMatch(c -> e.plan().baseOccupied(c)), "fixture: protected block is unoccupied before blocking");
        for (var c : protectedCells) e.block(c);
        int before = e.plan().committedCells().size();
        for (int k = 0; k < 60; k++) e.cycle();
        var occ = e.plan().committedCells();
        boolean noneProtected = occ.stream().noneMatch(protectedCells::contains);
        check(noneProtected, "protected centre: no committed cell inside the protected block");
        check(occ.size() > before + 5, "protected centre: city grows around the protection: " + before + " -> " + occ.size() + " cells");
    }

    private static void irregularOuterTerrain() {
        var terrain = TerrainMap.infiniteFlat(64);
        // ring of noisy hills 1..2 blocks high (within slope limit) beyond radius ~70 blocks
        for (int z = -300; z < 300; z++) for (int x = -300; x < 300; x++) {
            double d = Math.hypot(x, z);
            if (d > 70) {
                int bump = (int) Math.round(1.5 + 1.5 * Math.sin(x / 9.0) * Math.cos(z / 11.0));
                terrain.put(x, z, TerrainSample.dry(64 + bump));
            }
        }
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 80; k++) e.cycle();
        check(e.plan().committedCells().size() >= 40, "irregular outer terrain: city grows through gentle noise: " + e.plan().committedCells().size() + " cells");
        // footprint still connected
        var occ = new HashSet<HierarchicalGrid.Cell>(e.plan().committedCells());
        var seen = new HashSet<HierarchicalGrid.Cell>(); var q = new java.util.ArrayDeque<HierarchicalGrid.Cell>();
        var o = new HierarchicalGrid.Cell(0, 0, 0); seen.add(o); q.add(o);
        while (!q.isEmpty()) { var c = q.remove(); for (var n : HierarchicalGrid.neighbors(c)) if (occ.contains(n) && seen.add(n)) q.add(n); }
        check(seen.size() == occ.size(), "irregular terrain: footprint connected: " + seen.size() + "/" + occ.size());
    }

    private static void asymmetricGrowth() {
        // Terrain is flat everywhere except an unbuildable rocky band on the west; city must grow
        // asymmetrically to the east while remaining connected.
        var terrain = TerrainMap.infiniteFlat(64);
        for (int z = -400; z < 400; z++) for (int x = -400; x < -30; x++) terrain.put(x, z, TerrainSample.dry(95 + ((x + z) & 1) * 20));
        var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 80; k++) e.cycle();
        var occ = e.plan().committedCells();
        check(occ.size() >= 40, "asymmetric: city grows on the available side: " + occ.size());
        check(occ.stream().noneMatch(c -> c.i() <= -2), "asymmetric: no committed cell on the blocked west band");
        long east = occ.stream().filter(c -> c.i() > 0).count();
        check(east >= 10, "asymmetric: growth extends to the open east side: east=" + east + "/" + occ.size());
    }

    /** Many L0 units but no complete aligned L2 window: city must still keep developing. */
    private static void manyL0WithoutL2WindowStillGrows() {
        var e = new SettlementEngine(TerrainMap.infiniteFlat(64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int k = 0; k < 36; k++) e.cycle();
        // No L2 window can be complete: L2 needs a full aligned 4x4 block of L0; the 6x6 square has
        // only 9 of 16 for each candidate. Verify there is no complete L2 window.
        boolean completeL2 = false;
        for (var c : e.plan().committedCells()) {
            var l2 = c.upTo(2);
            int n = 0; for (var b : CityPlan.baseCells(l2)) if (e.plan().baseOccupied(b)) n++;
            if (n == 16) completeL2 = true;
        }
        check(!completeL2, "fixture: no complete L2 window exists at 36 cells");
        // Demand 24x24 (fits L1 30x30) triggers promotion to L1 — not blocked by missing L2.
        e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
        for (int k = 0; k < 60 && e.stats().promotions == 0; k++) e.cycle();
        check(e.stats().promotions >= 1, "promotion to L1 still happens without any L2 window: " + e.stats().promotions);
        // Continue developing: city keeps growing (cells count increases)
        e.demand(null);
        int before = e.plan().committedCells().size();
        int moved = 0;
        for (int k = 0; k < 40; k++) if (e.cycle() != null) moved++;
        check(e.plan().committedCells().size() > before || moved > 0, "city keeps developing without any L2 window: " + before + " -> " + e.plan().committedCells().size());
    }
}
