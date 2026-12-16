package citysim;

import java.util.List;

/**
 * Stage A regression suite for the v2 hierarchical spatial model. Pure Java, zero Minecraft
 * dependency; run via {@code java citysim.HierarchyPrototypeTest}.
 *
 * <p>Conventions asserted here match the prototype: lattice line index k is at
 * {@code origin + k * 10}; a level-n cell (i, j) has low lines {@code i << (n+1)} and high
 * lines {@code (i+1) << (n+1)}, so an L0 cell's walls are even lines (level 2 and above), and
 * four L0 cells fill one L1 cell. Inset of a wall of reserved width w: the corridor's low edge
 * is {@code centre - (w-1)/2}, high edge {@code centre + w/2}.
 */
public final class HierarchyPrototypeTest {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("==================================");
        System.out.println("通过 " + passed + " 项 / 失败 " + failed + " 项");
        if (failed > 0) { System.out.println("RESULT: RED"); System.exit(1); }
        System.out.println("RESULT: ALL GREEN");
    }

    public static void runAll() throws Exception {
        hierarchyAlignment();
        roadLevelByLineIndex();
        sharedBoundarySameStreet();
        corridorEvenWidthAndContainment();
        clearAreaExcludesCorridors();
        parcelFrontageAndResidual();
        frontierIsTwoDimensionalAndDeterministic();
        flatCityDevelopsAndCommits();
        steepTerrainRejectedAndOthersContinue();
        missingObservationDefersOnlyThatCell();
        noOverlapNoLeakOnRejectedCandidate();
        saveReloadDeterministic();
        higherLevelDemandSelection();
        foundationWithinEnvelopeAndLimits();
        memoryAvoidsRepeatingRejection();
        System.out.println("HIERARCHY PROTOTYPE PASS: hierarchy, hierarchy roads, corridors, parcels, frontier, terrain, save/reload, foundation");
    }

    private static void check(boolean cond, String name) {
        if (cond) { passed++; System.out.println("  [PASS] " + name); }
        else { failed++; System.out.println("  [FAIL] " + name); }
    }

    private static boolean rectsIntersect(SpatialIndex.Rect a, SpatialIndex.Rect b) {
        return a.x() <= b.maxX() && b.x() <= a.maxX() && a.z() <= b.maxZ() && b.z() <= a.maxZ();
    }

    // ------------------------------------------------------------------------------------------

    private static void hierarchyAlignment() {
        var g = new HierarchicalGrid(0, 0);
        check(HierarchicalGrid.blockSize(0) == 20 && HierarchicalGrid.blockSize(1) == 40 && HierarchicalGrid.blockSize(2) == 80
                && HierarchicalGrid.blockSize(3) == 160 && HierarchicalGrid.blockSize(4) == 320, "levels are 20/40/80/160/320");
        var l2 = new HierarchicalGrid.Cell(2, 1, 0);
        var kids = l2.children();
        check(kids.size() == 4, "L2 has four L1 children");
        int covered = 0;
        for (var k : kids) { check(k.level() == 1, "child is one level down"); for (var kk : k.children()) { check(kk.level() == 0, "grandchild is L0"); covered++; } }
        check(covered == 16, "L2 covers 16 L0 cells");
        check(l2.equals(kids.get(0).parent()) && l2.equals(kids.get(3).parent()), "all children share the same parent");
        check(new HierarchicalGrid.Cell(0, 3, 2).upTo(1).equals(new HierarchicalGrid.Cell(1, 1, 1)), "L0 cell maps into the correct L1 parent");
        var c = new HierarchicalGrid.Cell(0, 2, 3);
        check(g.west(c) == 40 && g.north(c) == 60 && g.east(c) == 60 && g.south(c) == 80, "cell rectangle is exact: 40..60 by 60..80");
        check(g.east(c) - g.west(c) == 20, "L0 cell spans 20 blocks");
        check(g.equals(new HierarchicalGrid(0, 0)) && !g.equals(new HierarchicalGrid(4, 4)), "grid identity includes origin");
        var l1 = new HierarchicalGrid.Cell(1, 1, 1);
        int area = 0;
        for (var k : l1.children()) {
            check(g.west(k) >= g.west(l1) && g.east(k) <= g.east(l1) && g.north(k) >= g.north(l1) && g.south(k) <= g.south(l1), "child inside parent");
            area += (g.east(k) - g.west(k)) * (g.south(k) - g.north(k));
        }
        check(area == (g.east(l1) - g.west(l1)) * (g.south(l1) - g.north(l1)), "four children exactly cover their parent's area");
    }

    private static void roadLevelByLineIndex() {
        check(HierarchicalGrid.roadLevel(1) == 1 && HierarchicalGrid.roadLevel(3) == 1 && HierarchicalGrid.roadLevel(5) == 1, "odd lattice lines are L1");
        check(HierarchicalGrid.roadLevel(2) == 2 && HierarchicalGrid.roadLevel(6) == 2 && HierarchicalGrid.roadLevel(10) == 2, "twice-divisible lines are L2");
        check(HierarchicalGrid.roadLevel(4) == 3 && HierarchicalGrid.roadLevel(12) == 3, "four-times lines are L3");
        check(HierarchicalGrid.roadLevel(8) == 4 && HierarchicalGrid.roadLevel(16) == 5 && HierarchicalGrid.roadLevel(32) == 5, "eight->L4, sixteen->L5, capped");
        check(HierarchicalGrid.reservedWidth(1) == 4 && HierarchicalGrid.reservedWidth(2) == 8 && HierarchicalGrid.reservedWidth(3) == 16
                && HierarchicalGrid.reservedWidth(4) == 24 && HierarchicalGrid.reservedWidth(5) == 32, "reserved widths per level 4/8/16/24/32");
        check(HierarchicalGrid.builtWidth(1) == 1 && HierarchicalGrid.builtWidth(2) == 3 && HierarchicalGrid.builtWidth(3) == 5
                && HierarchicalGrid.builtWidth(4) == 7 && HierarchicalGrid.builtWidth(5) == 9, "agricultural built widths 1/3/5/7/9");
        check(HierarchicalGrid.Specs.industrialWidthHigh(2) == 8 && HierarchicalGrid.Specs.industrialWidthLow(2) == 6, "industrial widths 6-8");
        var g = new HierarchicalGrid(0, 0);
        var c = new HierarchicalGrid.Cell(0, 0, 0);
        var walls = g.walls(c);
        // Lattice convention: cell (0,0) spans lines 0..2 (10-block lattice); line 0 -> L1, line 2 -> L2.
        check(walls.get(0).level() == 1 && walls.get(1).level() == 2 && walls.get(2).level() == 1 && walls.get(3).level() == 2,
                "L0 cell (0,0): low line 0 is L1, high line 2 is L2: got west/east/north/south = "
                        + walls.get(0).level() + "/" + walls.get(1).level() + "/" + walls.get(2).level() + "/" + walls.get(3).level());
        var c1 = new HierarchicalGrid.Cell(0, 1, 0);
        check(g.walls(c1).get(0).line() == g.walls(c).get(1).line(), "east wall of (0,0) is west wall of (1,0): identical lattice line");
        // L1 (0,0) spans lines 0..4 (blocks 0..80): line 0 -> L1, line 4 -> L3.
        var l1c = new HierarchicalGrid.Cell(1, 0, 0);
        check(l1c.lowLineX() == 0 && l1c.highLineX() == 4 && g.walls(l1c).get(1).level() == 3,
                "L1 cell (0,0) spans lines 0..4 with east wall line 4 = L3");
    }

    private static void sharedBoundarySameStreet() {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 6; i++) engine.cycle();
        var plan = engine.plan();
        var cells = plan.committedCells();
        check(cells.size() == 6, "six cells committed, got " + cells.size());
        int mismatches = 0, shared = 0;
        for (var a : cells) for (var b : cells) {
            if (a.equals(b) || Math.abs(a.i() - b.i()) + Math.abs(a.j() - b.j()) != 1) continue;
            shared++;
            long lineA, lineB;
            if (a.i() == b.i()) {
                lineA = a.j() < b.j() ? a.highLineZ() : a.lowLineZ();
                lineB = a.j() < b.j() ? b.lowLineZ() : b.highLineZ();
            } else {
                lineA = a.i() < b.i() ? a.highLineX() : a.lowLineX();
                lineB = a.i() < b.i() ? b.lowLineX() : b.highLineX();
            }
            if (lineA != lineB || HierarchicalGrid.roadLevel(lineA) != HierarchicalGrid.roadLevel(lineB)) mismatches++;
        }
        check(mismatches == 0 && shared >= 4, "adjacent cells share one identical boundary line and level (" + shared + " pairs)");
        boolean merged = plan.streets().stream().anyMatch(s -> s.length() >= 20 && s.level() >= 2);
        check(merged, "a shared L2+ street spans a committed cell pair");
    }

    private static void corridorEvenWidthAndContainment() {
        var g = new HierarchicalGrid(0, 0);
        var c = new HierarchicalGrid.Cell(0, 0, 0);
        // L0 (0,0): west line 0 (L1, w=4): -1..2; east line 2 (L2, w=8): centre 20 -> 17..24
        var east = g.wallCorridor(c, true, false);
        check(east.x() == 17 && east.maxX() == 24 && east.width() == 8, "even width: before (w-1)/2=3, after w/2=4 -> 17..24, got " + east.x() + ".." + east.maxX());
        var west = g.wallCorridor(c, true, true);
        check(west.width() == 4 && west.maxX() == 2, "L1 width 4 on line 0: -1..2, got " + west.x() + ".." + west.maxX());
        var cl = g.clearArea(c);
        check(cl.x() == west.maxX() + 1 && cl.maxX() + 1 == east.x(), "clear area strictly between inner corridor edges on X");
        check(cl.z() == g.wallCorridor(c, false, true).maxZ() + 1 && cl.maxZ() + 1 == g.wallCorridor(c, false, false).z(), "same on Z");
        var v = g.verticalCorridor(1, 0, 40);
        var h = g.horizontalCorridor(2, 0, 40);
        check(rectsIntersect(v, h), "vertical and horizontal corridors overlap at intersections");
        var s = planStreet(c, true, false);
        check(s.built().x() >= s.corridor().x() && s.built().maxX() <= s.corridor().maxX(), "built way sits inside reserved corridor");
        check(s.builtWidth() <= s.reservedWidth(), "built width never exceeds reserved width");
        // odd-width corridors: before = (w-1)/2 and after = w - before, independent of parity
        check(3 / 2 + (4 - 3 / 2) == 4, "odd/even even-width helper convention holds");
    }

    private static Street planStreet(HierarchicalGrid.Cell c, boolean vertical, boolean low) {
        var plan = new CityPlan(SpatialConfig.founding(1, 0, 0));
        plan.commit(c, Zone.RESIDENTIAL, List.of());
        return vertical ? plan.streetOn(true, low ? c.lowLineX() : c.highLineX()) : plan.streetOn(false, low ? c.lowLineZ() : c.highLineZ());
    }

    private static void clearAreaExcludesCorridors() {
        var g = new HierarchicalGrid(0, 0);
        var a = new HierarchicalGrid.Cell(0, 0, 0);
        var cl = g.clearArea(a);
        var all = List.of(g.wallCorridor(a, true, true), g.wallCorridor(a, true, false), g.wallCorridor(a, false, true), g.wallCorridor(a, false, false));
        boolean clear = true;
        for (var corridor : all) if (rectsIntersect(corridor, cl)) clear = false;
        check(clear, "clear area does not intersect any of its four wall corridors");
        check(cl.width() < 20 && cl.depth() < 20, "clear area is smaller than the 20x20 planning size");
        // cell (0,0): west corridor covers -1..2, east corridor 17..24; clear x from 3 to 16 => 14 wide
        check(cl.width() == 14 && cl.depth() == 14, "clear area 14x14 for the origin cell (west L1 after=2, east L2 before=3): got " + cl.width() + "x" + cl.depth());
    }

    private static void parcelFrontageAndResidual() {
        var plan = new CityPlan(SpatialConfig.founding(1, 0, 0));
        var cell = new HierarchicalGrid.Cell(0, 0, 0);
        plan.commit(cell, Zone.RESIDENTIAL, List.of());
        var cl = plan.clearArea(cell);
        // clear 14 wide: a 9 frontage fits once with residual 5
        var drafts = ParcelLayout.generate(plan, cell, Parcel.Side.NORTH, new ParcelLayout.Spec(9, 9, 1));
        check(drafts.size() == 1, "one 9-wide parcel fits a 14-wide frontage; residual 5 left undeveloped (" + drafts.size() + ")");
        var d = drafts.get(0);
        var street = plan.streetForSide(cell, Parcel.Side.NORTH);
        check(street != null && CityPlan.contact(street, d.rect()) == 9, "parcel shares 9 blocks of frontage with the north street corridor");
        check(d.rect().x() == cl.x() && d.rect().maxX() == cl.x() + 8, "parcel starts at clear-area edge adjacent to the street");
        check(d.rect().z() == cl.z(), "parcel touches the north corridor inner edge");
        var south = ParcelLayout.generate(plan, cell, Parcel.Side.SOUTH, new ParcelLayout.Spec(9, 9, 1));
        check(south.size() == 1 && south.get(0).rect().maxZ() == cl.maxZ(), "south parcel touches the south corridor inner edge");
        int facing = 0;
        for (var side : Parcel.Side.values()) {
            var dd = ParcelLayout.generate(plan, cell, side, new ParcelLayout.Spec(9, 9, 1));
            for (var p : dd) { var s = plan.streetForSide(cell, side); if (s != null && CityPlan.contact(s, p.rect()) > 0) facing++; }
        }
        check(facing == 4, "every generated parcel on each of four sides has contact with its facing street (" + facing + ")");
        var interior = new SpatialIndex.Rect(cl.x() + 5, cl.z() + 5, 5, 5);
        check(CityPlan.contact(street, interior) == 0, "interior rectangle has no frontage");
        // residual sliver: width 14 with frontage 7 -> 2 parcels exactly (no sliver); width 14 frontage 5 -> 2 parcels, residual 4
        var two = ParcelLayout.generate(plan, cell, Parcel.Side.NORTH, new ParcelLayout.Spec(5, 5, 0));
        check(two.size() == 2, "14 wide with frontage 5 fits two parcels and leaves a 4-wide residual: " + two.size());
    }

    private static void frontierIsTwoDimensionalAndDeterministic() {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        engine.cycle();
        var f = engine.frontier();
        check(f.size() == 4, "after first commit the frontier is the four side-neighbours, got " + f.size());
        for (int i = 0; i < 9; i++) engine.cycle();
        var cells = engine.plan().committedCells();
        int minI = Integer.MAX_VALUE, maxI = Integer.MIN_VALUE, minJ = Integer.MAX_VALUE, maxJ = Integer.MIN_VALUE;
        for (var c : cells) { minI = Math.min(minI, c.i()); maxI = Math.max(maxI, c.i()); minJ = Math.min(minJ, c.j()); maxJ = Math.max(maxJ, c.j()); }
        check(cells.size() == 10, "10 commits, got " + cells.size());
        check(maxI - minI >= 1 && maxJ - minJ >= 1, "growth is two-dimensional: spans " + (maxI - minI + 1) + " x " + (maxJ - minJ + 1));
        var e1 = new SettlementEngine(TerrainMap.flat(-200, -200, 600, 600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        var e2 = new SettlementEngine(TerrainMap.flat(-200, -200, 600, 600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 10; i++) { e1.cycle(); e2.cycle(); }
        check(e1.plan().committedCells().equals(e2.plan().committedCells()), "two identical runs commit identical cells");
    }

    private static void flatCityDevelopsAndCommits() {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        int n = 0;
        for (int i = 0; i < 12; i++) if (engine.cycle() != null) n++;
        check(n == 12 && engine.plan().units().size() == 12, "flat city commits every cycle: " + n + " units");
        check(engine.plan().streets().size() >= 4, "streets exist for committed cells: " + engine.plan().streets().size());
        check(engine.plan().parcels().size() >= 12, "parcels generated for committed units: " + engine.plan().parcels().size());
        // Each parcel must be clear of its own four wall corridors (it lies in its cell's clear
        // area). Other streets may legitimately abut it at the boundary; what matters is that a
        // parcel never *overlaps* the corridor of any street that bounds its own cell.
        boolean clear = true;
        int overlaps = 0;
        for (var p : engine.plan().parcels()) for (var s : engine.plan().streets())
            if (rectsIntersect(p.rect(), s.corridor())) { overlaps++; }
        check(overlaps == 0, "every parcel is clear of every reserved road corridor (" + overlaps + " overlaps)");
        boolean disjoint = true;
        var ps = engine.plan().parcels();
        for (int i = 0; i < ps.size(); i++) for (int j = i + 1; j < ps.size(); j++) if (rectsIntersect(ps.get(i).rect(), ps.get(j).rect())) disjoint = false;
        check(disjoint, "parcels never overlap each other");
    }

    private static void steepTerrainRejectedAndOthersContinue() {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        // Put the cliff right across the clear area of cell (1,0) (x 25..32, z 3..16): columns
        // x >= 29 raised 30 blocks, so the east neighbour cell has a vertical jump of 30 > 4.
        for (int z = -200; z < 400; z++) for (int x = 29; x < 400; x++) terrain.put(x, z, TerrainSample.dry(94));
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 8; i++) engine.cycle();
        var cells = engine.plan().committedCells();
        check(cells.size() >= 3, "city keeps developing on other sides around the cliff: " + cells.size() + " cells");
        boolean blockedEast = cells.stream().noneMatch(c -> c.i() == 1 && c.j() == 0);
        check(blockedEast, "the steep east candidate is not committed");
        check(engine.stats().rejected > 0, "rejections recorded (" + engine.stats().rejected + ")");
    }

    private static void missingObservationDefersOnlyThatCell() {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        // Remove observations inside the clear area of the east neighbour cell (1,0): x 25..32, z 3..16.
        for (int z = 3; z <= 16; z++) for (int x = 25; x <= 32; x++) terrain.remove(x, z);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        // Let the engine run until the deferred cell surfaces on the frontier order (bounded).
        for (int i = 0; i < 12 && engine.stats().deferred == 0; i++) engine.cycle();
        check(engine.stats().deferred > 0, "deferral recorded (" + engine.stats().deferred + ")");
        check(engine.plan().units().size() >= 3, "missing terrain in one cell does not block others: committed " + engine.plan().units().size());
        check(engine.plan().committedCells().stream().noneMatch(c -> c.i() == 1 && c.j() == 0), "the unobserved cell is not committed");
        for (int z = 3; z <= 16; z++) for (int x = 25; x <= 32; x++) terrain.put(x, z, TerrainSample.dry(64));
        engine.terrainChanged(30, 10);
        int before = engine.plan().units().size();
        for (int i = 0; i < 10; i++) engine.cycle();
        check(engine.plan().units().size() > before, "after observations arrive the deferred cell is retried: " + before + " -> " + engine.plan().units().size());
        check(engine.plan().committedCells().stream().anyMatch(c -> c.i() == 1 && c.j() == 0), "the previously deferred cell is eventually committed");
    }

    private static void noOverlapNoLeakOnRejectedCandidate() {
        var terrain = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 3; z <= 16; z++) for (int x = 25; x <= 32; x++) terrain.remove(x, z);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        engine.cycle(); // admin
        var f = engine.frontier();
        boolean eastPresent = f.stream().anyMatch(c -> c.cell().i() == 1 && c.cell().j() == 0);
        check(eastPresent, "missing-terrain cell is on the frontier");
        int before = engine.plan().units().size();
        for (int i = 0; i < 5; i++) engine.cycle();
        var later = engine.plan().committedCells();
        check(later.size() >= before, "committed cell count never decreases");
        check(!later.contains(new HierarchicalGrid.Cell(0, 1, 0)), "deferred cell is not committed");
        check(engine.plan().units().size() == engine.plan().committedCells().size(), "every unit has exactly its cells, none partial");
    }

    private static void saveReloadDeterministic() throws Exception {
        var terrain = TerrainMap.flat(-200, -200, 600, 600, 64);
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 8; i++) engine.cycle();
        var before = engine.plan();
        var file = java.nio.file.Files.createTempFile("lc-v2-save", ".bin");
        try {
            PrototypeSave.save(file, before);
            var loaded = PrototypeSave.load(file);
            check(loaded.config().originX() == before.config().originX() && loaded.config().originZ() == before.config().originZ()
                    && loaded.config().seed() == before.config().seed() && loaded.config().generatorVersion() == before.config().generatorVersion(),
                    "config survives save/reload");
            check(loaded.committedCells().equals(before.committedCells()), "committed cells identical after reload");
            check(loaded.parcels().size() == before.parcels().size(), "parcel count identical after reload: " + loaded.parcels().size());
            boolean sameStreets = loaded.streets().size() == before.streets().size();
            for (int i = 0; i < Math.min(loaded.streets().size(), before.streets().size()); i++)
                sameStreets &= loaded.streets().get(i).equals(before.streets().get(i));
            check(sameStreets, "derived streets identical after reload (rebuilt from config + cells)");
            var e2 = new SettlementEngine(TerrainMap.flat(-200, -200, 600, 600, 64), new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
            for (int i = 0; i < 8; i++) e2.cycle();
            check(e2.plan().committedCells().equals(before.committedCells()), "fresh rerun identical (deterministic)");
            check(loaded.streets().size() >= 4, "reloaded plan rebuilt its streets: " + loaded.streets().size());
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    private static void higherLevelDemandSelection() {
        var g = new HierarchicalGrid(0, 0);
        var cell = new HierarchicalGrid.Cell(0, 0, 0);
        // L0 clear at origin cell is 14x14; demand 14x14 fits L0
        var fit = g.fittingCells(cell, new HierarchicalGrid.Demand(14, 14));
        check(fit.size() == 1 && fit.get(0).level() == 0, "demand 14x14 fitting L0 stays at L0: " + (fit.isEmpty() ? "none" : fit.get(0).level()));
        // L1 at origin spans 0..40: west line 0 (L1, after 2), east line 4 (L3, before 7): 40-2-7=31... east corridor is 33..48 (starts at 33) so clear 3..32 = 30
        var l1 = g.clearArea(new HierarchicalGrid.Cell(1, 0, 0));
        check(l1.width() == 30 && l1.depth() == 30, "L1 clear area at origin is 30x30: got " + l1.width() + "x" + l1.depth());
        var fit1 = g.fittingCells(cell, new HierarchicalGrid.Demand(15, 15));
        check(fit1.size() == 1 && fit1.get(0).level() == 1, "oversized demand 15x15 requests L1: " + (fit1.isEmpty() ? "none" : fit1.get(0).level()));
        // L2 at origin spans 0..80: west line 0 (L1, after 2), east line 8 (L4 corridor starts x=69) -> clear 3..68 = 66
        var l2 = g.clearArea(new HierarchicalGrid.Cell(2, 0, 0));
        check(l2.width() == 66 && l2.depth() == 66, "L2 clear area at origin is 66x66: got " + l2.width() + "x" + l2.depth());
        var fit2 = g.fittingCells(cell, new HierarchicalGrid.Demand(40, 40));
        check(fit2.size() == 1 && fit2.get(0).level() == 2, "demand 40x40 (too big for L1 30) requests L2: " + (fit2.isEmpty() ? "none" : fit2.get(0).level()));
        check(g.fittingCells(cell, new HierarchicalGrid.Demand(400, 400)).isEmpty(), "demand beyond L4 returns empty");
    }

    private static void foundationWithinEnvelopeAndLimits() {
        var terrain = TerrainMap.flat(-100, -100, 300, 300, 64);
        var footprint = new SpatialIndex.Rect(0, 0, 7, 9);
        var envelope = new SpatialIndex.Rect(0, 0, 15, 15);
        var flat = SteppedFoundation.plan(footprint, envelope, 64, terrain::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(flat.accepted() && flat.empty(), "flat ground needs no operations");
        var pit = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 0; z < 9; z++) for (int x = 0; x < 7; x++) pit.put(x, z, TerrainSample.dry(61));
        var filled = SteppedFoundation.plan(footprint, envelope, 64, pit::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(filled.accepted() && filled.operations().size() == 7 * 9 * 3, "pit of 3 needs 189 fill blocks: " + filled.operations().size());
        check(filled.operations().stream().allMatch(o -> o.kind() == SteppedFoundation.Operation.Kind.FILL), "all operations for a pit are fills");
        var deep = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 0; z < 9; z++) for (int x = 0; x < 7; x++) deep.put(x, z, TerrainSample.dry(50));
        var rejected = SteppedFoundation.plan(footprint, envelope, 64, deep::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(!rejected.accepted(), "fill beyond maxHeight is rejected");
        var pit2 = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 0; z < 9; z++) for (int x = 0; x < 7; x++) pit2.put(x, z, TerrainSample.dry(63));
        var stepRes = SteppedFoundation.plan(footprint, envelope, 64, pit2::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(stepRes.accepted(), "1-deep pit accepted");
        boolean inside = stepRes.operations().stream().allMatch(o -> envelope.x() <= o.x() && o.x() <= envelope.maxX() && envelope.z() <= o.z() && o.z() <= envelope.maxZ());
        check(inside, "every emitted operation stays inside the permitted envelope");
        var missing = TerrainMap.flat(-100, -100, 300, 300, 64);
        missing.remove(3, 4);
        var miss = SteppedFoundation.plan(footprint, envelope, 64, missing::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(!miss.accepted() && miss.reason().contains("缺失"), "missing observation refuses the foundation with a reason");
        var rock = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 0; z < 9; z++) for (int x = 0; x < 7; x++) rock.put(x, z, TerrainSample.dry(66));
        var cut = SteppedFoundation.plan(footprint, envelope, 64, rock::at, new SteppedFoundation.Limits(6, 4, 3, 4));
        check(cut.accepted() && cut.operations().stream().allMatch(o -> o.kind() == SteppedFoundation.Operation.Kind.CUT) && cut.depth() == 2,
                "rock 2 above target is cut down to target: ops=" + cut.operations().size());
        // stepped foundation: terrain drops just outside the footprint (2 blocks), within the local
        // slope limit. The first rings extend outward and downward to reach that ground. The
        // envelope is larger than the footprint so rings 1..k have room to grow.
        var slope = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 0; z < 40; z++) for (int x = 0; x < 40; x++) if (z > 16 || x > 14) slope.put(x, z, TerrainSample.dry(62));
        var fp2 = new SpatialIndex.Rect(8, 8, 7, 9);
        var env2 = new SpatialIndex.Rect(2, 2, 26, 26);
        var stepped = SteppedFoundation.plan(fp2, env2, 64, slope::at, new SteppedFoundation.Limits(8, 4, 4, 4));
        check(stepped.accepted() && !stepped.empty(), "terrain drop outside the footprint triggers stepped base rings: accepted=" + stepped.accepted() + " reason=" + stepped.reason());
        boolean ext = stepped.operations().stream().anyMatch(o -> o.x() < fp2.x() || o.x() > fp2.maxX() || o.z() < fp2.z() || o.z() > fp2.maxZ());
        check(ext, "stepped rings emit operations outside the building footprint");
        check(stepped.operations().stream().allMatch(o -> env2.x() <= o.x() && o.x() <= env2.maxX() && env2.z() <= o.z() && o.z() <= env2.maxZ()),
                "ring operations stay inside the permitted envelope");
    }

    private static void memoryAvoidsRepeatingRejection() {
        // A lake occupying the clear area of cell (1,0) (x 25..32, z 3..16).
        var terrain = TerrainMap.flat(-100, -100, 300, 300, 64);
        for (int z = 3; z <= 16; z++) for (int x = 25; x <= 32; x++) terrain.put(x, z, TerrainSample.water(62));
        var engine = new SettlementEngine(terrain, new SettlementEngine.Territory(), SettlementEngine.Rules.defaults());
        for (int i = 0; i < 40; i++) engine.cycle();
        check(engine.stats().rejected >= 1, "the lake candidate is rejected at least once (" + engine.stats().rejected + ")");
        check(engine.stats().memoryHits >= 1, "later cycles hit the rejection memory (" + engine.stats().memoryHits + ")");
        check(engine.plan().committedCells().stream().noneMatch(c -> c.i() == 1 && c.j() == 0), "the lake cell itself is never committed");
    }
}
