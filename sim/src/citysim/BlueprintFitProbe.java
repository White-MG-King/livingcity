package citysim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stage A.3 / A3-3: real-blueprint fit check. For each road-width scenario plan (the same
 * runs as A3-2), work out which of the 13 bundled blueprints fit at least one parcel's
 * buildable envelope (parcel eroded by the parcel spec setback; rotation allowed), and report
 * the worst-case: a current default parcel (7x7 eroded to 5x5).
 */
public final class BlueprintFitProbe {
    public static void main(String[] args) throws IOException {
        Path dir = Path.of("src/main/resources/data/livingcity/blueprints");
        var blueprints = BlueprintSizes.load(dir);
        System.out.println("loaded blueprints: " + blueprints.size());
        System.out.println("id,footprint,facing,minSide,maxSide");
        for (var b : blueprints) System.out.println(b.id() + "," + b.footprint() + "," + b.facing() + "," + b.minSide() + "," + b.maxSide());
        // Which blueprints fit a 7x7 parcel buildable envelope (7-2*1 = 5x5)? And 9x9 -> 7x7, 16x16 -> 14x14?
        int setback = 1;
        System.out.println("-- fit per envelope (parcel WxD -> buildable envelope, rotation allowed) --");
        int[][] envs = {{7, 7}, {9, 7}, {9, 9}, {16, 16}, {24, 24}, {7, 9}, {24, 7}, {30, 30}};
        for (var e : envs) {
            int ew = e[0] - 2 * setback, ed = e[1] - 2 * setback;
            var fit = new ArrayList<String>();
            for (var b : blueprints) if (b.fits(ew, ed)) fit.add(b.id());
            System.out.println(e[0] + "x" + e[1] + " parcel -> envelope " + ew + "x" + ed + " -> " + fit.size() + " blueprints: " + fit);
        }
        // For each scenario at 60 cells: parcel buildable envelope distribution and fit report.
        var rules = SettlementEngine.Rules.defaults();
        var terrain = TerrainMap.infiniteFlat(64);
        for (var s : RoadWidthExperiment.scenarios()) {
            // rerun scenario and inspect plan (RoadWidthExperiment.run discards the plan, so rebuild there via planFor).
            var built = RoadWidthExperiment.planFor(s, 60);
            var plan = built.plan();
            var sizes = new java.util.TreeMap<String, Integer>();
            for (var u : plan.units()) for (var p : u.parcels()) sizes.merge(p.width() + "x" + p.depth(), 1, Integer::sum);
            var fit = BlueprintSizes.fit(plan, setback, blueprints);
            System.out.printf(Locale.ROOT, "%s: units=%d parcels=%d unitsWithFittingParcel=%d%n", s.id(), fit.units(), fit.parcels(), fit.unitsWithFittingParcel());
            System.out.println("   parcel sizes: " + sizes);
            System.out.println("   fits: " + fit.blueprintHits());
        }
    }
}
