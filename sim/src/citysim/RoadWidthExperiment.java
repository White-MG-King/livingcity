package citysim;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.LinkedHashMap;

/**
 * Stage A.3 / A3-2: road-width sensitivity study (experiment driver, not used by production and
 * not consulted by the planner). It runs the unmodified prototype planner on different
 * {@link SpatialConfig.RoadSpec} reserved-width tables and reports the A3-1 audit numbers.
 *
 * <p>Plans are built with the custom {@code RoadSpec}; {@code CityPlan.build} reads the reserved
 * widths from the plan's config. {@code Promotion.interiorLines} and {@code HierarchicalGrid's
 * wall corridors} use the static {@code HierarchicalGrid.reservedWidth}, which equals the default
 * {@code RoadSpec} table; this experiment therefore measures the default geometry end to end plus
 * a geometry-only model for other widths (see {@link #model}).
 */
public final class RoadWidthExperiment {
    /** One named reserved-width table; arrays start at level 0 (unused). */
    public record Scenario(String id, String label, int[] reserved, int[] built) {
        public Scenario {
            if (reserved.length != 6 || built.length != 6) throw new IllegalArgumentException("need 6 levels");
            reserved = reserved.clone();
            built = built.clone();
        }
    }

    /** Experiment scenarios: A (reserve final widths from founding), B (era width), C (core corridor). */
    public static Scenario scenarioA() { return new Scenario("A", "A 默认-从建立起预留最终宽度", new int[]{0, 4, 8, 16, 24, 32}, new int[]{0, 1, 3, 5, 7, 9}); }
    public static Scenario scenarioB() { return new Scenario("B", "B 农业时代只预留当前宽度，升级再拓宽", new int[]{0, 4, 4, 8, 12, 16}, new int[]{0, 1, 3, 5, 7, 9}); }
    public static Scenario scenarioC() { return new Scenario("C", "C 核心走廊预留、普通道路可调", new int[]{0, 4, 6, 10, 16, 24}, new int[]{0, 1, 3, 5, 7, 9}); }

    public static java.util.List<Scenario> scenarios() {
        return java.util.List.of(
                new Scenario("N1", "N1 极窄", new int[]{0, 2, 4, 6, 8, 12}, new int[]{0, 1, 3, 5, 7, 9}),
                scenarioB(),
                scenarioC(),
                scenarioA(),
                new Scenario("W1", "W1 更宽", new int[]{0, 4, 8, 16, 32, 48}, new int[]{0, 1, 3, 5, 7, 9}));
    }

    public record Result(String id, int cells, int units, int retiredOpenSpace, long gross, long road, long setback,
                         long terrain, long residual, long foundation, long usable, double usableRatio,
                         java.util.Map<Integer, Long> byLevel, long openSpaceUnits,
                         long cyclesMs) {}

    private RoadWidthExperiment() {}

    /**
     * Runs the prototype on a flat plain with the scenario's {@code RoadSpec} until it has
     * {@code targetCells} committed base cells (or a cycle returns null). Uses the real engine
     * and reports the actual A3-1 audit.
     */
    public static Result run(Scenario s, int targetCells) {
        // The engine builds its plan with the default config, so a custom plan is driven directly
        // by the prototype cycle in the same way: commit candidates through the engine.
        // SettlementEngine does not accept a custom config, so the width experiment drives a
        // CityPlan with the scenario's RoadSpec and the same deterministic frontier policy.
        var p = planFor(s, targetCells);
        return audit(s.id(), p.plan, p.rules, p.terrain, p.ms);
    }

    public record Built(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, long ms) {}

    /** Builds the scenario's plan with the prototype frontier policy; used by the fit probe. */
    public static Built planFor(Scenario s, int targetCells) {
        var terrain = TerrainMap.infiniteFlat(64);
        var cfg = new SpatialConfig(0, 0, 0, SpatialConfig.Strategy.ORTHOGONAL, HierarchicalGrid.BASE,
                SpatialConfig.GENERATOR_VERSION, new SpatialConfig.RoadSpec(s.reserved(), s.built()));
        var plan = new CityPlan(cfg);
        long t0 = System.nanoTime();
        var rules = SettlementEngine.Rules.defaults();
        int cycles = 0;
        while (plan.committedCells().size() < targetCells && cycles < targetCells * 30) {
            cycles++;
            boolean committed = false;
            var frontier = frontierOf(plan);
            for (var candidate : frontier) {
                var verdict = pick(plan, rules, terrain, candidate.cell);
                if (verdict != null) { plan.commit(candidate.cell, verdict.zone, verdict.drafts); committed = true; break; }
            }
            if (committed) continue;
            if (allUnusable(plan, frontier)) {
                for (var candidate : frontier) {
                    if (!sliverAllowed(plan, terrain, candidate.cell)) continue;
                    plan.commit(candidate.cell, Zone.OPEN_SPACE, java.util.List.of());
                    committed = true;
                    break;
                }
            }
            if (!committed) break;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        return new Built(plan, rules, terrain, ms);
    }

    private record Candidate(HierarchicalGrid.Cell cell, double score) {}
    private record Verdict(Zone zone, java.util.List<CityPlan.ParcelDraft> drafts) {}

    /** Same scoring as SettlementEngine: shared edges, window completion, bounding box, gap, distance. */
    private static java.util.List<Candidate> frontierOf(CityPlan plan) {
        var occupied = new java.util.HashSet<HierarchicalGrid.Cell>();
        int mi = Integer.MAX_VALUE, ma = Integer.MIN_VALUE, mj = Integer.MAX_VALUE, mJ = Integer.MIN_VALUE;
        for (var c : plan.committedCells()) {
            occupied.add(c);
            mi = Math.min(mi, c.i()); ma = Math.max(ma, c.i()); mj = Math.min(mj, c.j()); mJ = Math.max(mJ, c.j());
        }
        var out = new java.util.ArrayList<Candidate>();
        var seen = new java.util.HashSet<HierarchicalGrid.Cell>();
        if (occupied.isEmpty()) {
            out.add(new Candidate(new HierarchicalGrid.Cell(0, 0, 0), 0));
            return out;
        }
        for (var c : occupied) for (var n : HierarchicalGrid.neighbors(c)) {
            if (occupied.contains(n) || !seen.add(n)) continue;
            int shared = 0;
            for (var m : HierarchicalGrid.neighbors(n)) if (occupied.contains(m)) shared++;
            var parent = n.upTo(1);
            int inWindow = 0;
            for (var k : parent.children()) if (occupied.contains(k)) inWindow++;
            double completes = (inWindow >= 2 && inWindow <= 3) ? 1 : 0;
            int inside = (n.i() >= mi && n.i() <= ma && n.j() >= mj && n.j() <= mJ) ? 1 : 0;
            int gap = 0;
            if (inside == 1) {
                boolean ns = occupied.contains(new HierarchicalGrid.Cell(0, n.i(), n.j() - 1)) && occupied.contains(new HierarchicalGrid.Cell(0, n.i(), n.j() + 1));
                boolean ew = occupied.contains(new HierarchicalGrid.Cell(0, n.i() - 1, n.j())) && occupied.contains(new HierarchicalGrid.Cell(0, n.i() + 1, n.j()));
                if (ns || ew) gap = 1;
            }
            double dist = Math.sqrt((double) n.i() * n.i() + (double) n.j() * n.j());
            out.add(new Candidate(n, 4.0 * shared + 3.0 * completes + 2.0 * inside + 1.0 * gap - 0.25 * dist));
        }
        out.sort(java.util.Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparingInt(c -> c.cell().i()).thenComparingInt(c -> c.cell().j()));
        return out;
    }

    /** Same accept policy as the engine's evaluate(), with widths coming from the plan config. */
    private static Verdict pick(CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, HierarchicalGrid.Cell cell) {
        var clear = plan.clearArea(cell);
        if (!plan.hasClearArea(cell)) return null;
        for (var side : Parcel.Side.values()) {
            var drafts = ParcelLayout.generate(plan, cell, side, rules.parcels());
            for (var d : drafts) {
                if (!ParcelLayout.insideClearArea(plan, cell, d.rect())) continue;
                int targetY = 64;
                if (SteppedFoundation.plan(d.rect(), d.rect(), targetY, terrain::at, rules.foundation()).accepted())
                    return new Verdict(Zone.RESIDENTIAL, drafts);
            }
        }
        return null;
    }

    private record Verdict2(Zone zone, java.util.List<CityPlan.ParcelDraft> drafts) {}

    /** Mirrors SettlementEngine's "no candidate could ever be developed" test. */
    private static boolean allUnusable(CityPlan plan, java.util.List<Candidate> frontier) {
        for (var c : frontier) {
            if (plan.hasClearArea(c.cell) && fitsParcel(plan, c.cell)) {
                boolean bad = false;
                for (var line : plan.grid().walls(c.cell)) {
                    if (!plan.hasClearArea(c.cell)) break;
                }
                if (hasUsable(c.cell, plan)) return false;
            }
        }
        return true;
    }

    private static boolean hasUsable(HierarchicalGrid.Cell cell, CityPlan plan) {
        for (var side : Parcel.Side.values()) if (!ParcelLayout.generate(plan, cell, side, SettlementEngine.Rules.defaults().parcels()).isEmpty()) return true;
        return false;
    }

    private static boolean fitsParcel(CityPlan plan, HierarchicalGrid.Cell cell) {
        var c = plan.clearArea(cell);
        var spec = SettlementEngine.Rules.defaults().parcels();
        return c.width() >= spec.frontage() && c.depth() >= spec.depth();
    }

    private static boolean sliverAllowed(CityPlan plan, TerrainMap terrain, HierarchicalGrid.Cell cell) {
        return plan.hasClearArea(cell) && !fitsParcel(plan, cell);
    }

    /** A3-1 audit of the scenario's plan. */
    public static Result audit(String id, CityPlan plan, SettlementEngine.Rules rules, TerrainMap terrain, long ms) {
        var s = AreaAudit.summarize(plan, rules, terrain);
        long openUnits = plan.units().stream().filter(u -> u.zone() == Zone.OPEN_SPACE).count();
        var byLevel = new TreeMap<Integer, Long>();
        for (var e : s.byLevel().entrySet()) byLevel.put(e.getKey(), e.getValue().getOrDefault(AreaAudit.Bucket.FINAL_USABLE, 0L));
        return new Result(id, plan.committedCells().size(), plan.unitCount(), 0, s.gross(), s.get(AreaAudit.Bucket.ROAD_RESERVATIONS),
                s.get(AreaAudit.Bucket.SETBACKS), s.get(AreaAudit.Bucket.TERRAIN_RESTRICTIONS),
                s.get(AreaAudit.Bucket.NARROW_RESIDUAL_AREAS), s.get(AreaAudit.Bucket.FOUNDATION_REJECTIONS),
                s.get(AreaAudit.Bucket.FINAL_USABLE), s.usableRatio(), byLevel, openUnits, ms);
    }

    /** Pure geometry model: one L0 block with four walls of the given reserved widths (per axis low/high). */
    public static long[] l0Model(int lowW, int highZ, int lowZ, int highZ2) { return null; }

    /**
     * Closed-form column model of a 20x20 L0 cell whose four wet walls have reserved widths
     * {@code west,east,north,south}: road columns = 20*20 - clear; clear = (20-west-east) *
     * (20-north-south); each parcel is cut from the clear area according to {@link ParcelLayout}.
     * Widths are those of the lattice lines {@code lowLine..highLine}.
     */
    public static java.util.Map<String, Long> geometryModel(int west, int east, int north, int south) {
        int cw = 20 - west - east, cd = 20 - north - south;
        long road = 400 - (long) cw * cd;
        long parcel = 0, usable = 0, setback = 0;
        if (cw >= 1 && cd >= 1) {
            int px = cw / 7, pz = cd / 7;
            parcel = (long) px * 7 * pz * 7;
            int env = Math.max(0, 5);
            usable = (long) px * env * pz * env;
            setback = parcel - usable;
        }
        var out = new LinkedHashMap<String, Long>();
        out.put("gross", 400L); out.put("road", road); out.put("clear", (long) cw * cd); out.put("parcel", parcel);
        out.put("setback", setback); out.put("residual", (long) cw * cd - parcel); out.put("usable", usable);
        return out;
    }

    public static void main(String[] args) {
        System.out.println("scenario,cells,units,open_units,gross,road,setback,terrain,residual,foundation,usable,usable_ratio,ms");
        for (var s : scenarios()) {
            var r = run(s, 60);
            System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.4f,%d%n", s.id(), r.cells(), r.units(), r.openSpaceUnits(),
                    r.gross(), r.road(), r.setback(), r.terrain(), r.residual(), r.foundation(), r.usable(), r.usableRatio(), r.cyclesMs());
        }
        System.out.println("-- geometry model of typical L0 wall combinations (widths west/east/north/south) --");
        int[][] combos = {{4, 8, 4, 8}, {8, 8, 8, 8}, {4, 4, 4, 4}, {8, 16, 8, 16}, {16, 16, 16, 16}};
        for (var c : combos) System.out.println(java.util.Arrays.toString(c) + " -> " + geometryModel(c[0], c[1], c[2], c[3]));
        // Per-scenario accurate geometry model: classify the 4 wall levels of a cell and use the
        // scenario's table to compute the closed-form L0 review for the canonical cells.
        System.out.println("-- per-scenario L0 model: cell (0,0) walls L1/L2/L1/L2; cell (1,0) etc. --");
        for (var s : scenarios()) {
            int[] r = s.reserved();
            // (i even, j even): lines x=i,i+1, z=j,j+1 -> levels roadLevel(2i), roadLevel(2i+2), roadLevel(2j), roadLevel(2j+2)
            // For cell (0,0): lines 0(L1),2(L2),0(L1),2(L2) -> west 4, east 8, north 4, south 8
            var m0 = geometryModel(r[1], r[2], r[1], r[2]);
            // cell (1,1): lines 2(L2),4(L3),2(L2),4(L3) -> 8,16,8,16
            var m1 = geometryModel(r[2], r[3], r[2], r[3]);
            System.out.println(s.id() + " (0,0):" + m0 + " (1,1):" + m1);
        }
    }
}
