package citysim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stage A.3 / A3-2b: upgrade capability and blueprint fit for every road-width scenario, driven
 * by the real {@link SettlementEngine} (A/B/C/N1/W1 RoadSpec through the extra constructor).
 *
 * <p>Part 1: grow 60 cells with no demand; then demand 24x24 (large_industrial_test footprint)
 * and grow up to 60 more cycles; report promotions, resulting levels and largest buildable
 * parcel envelope. Part 2: fit the 13 real blueprints against every parcel's buildable envelope.
 */
public final class RoadWidthUpgradeProbe {
    public static void main(String[] args) throws IOException {
        var blueprints = BlueprintSizes.load(Path.of("src/main/resources/data/livingcity/blueprints"));
        var rules = SettlementEngine.Rules.defaults();
        System.out.println("scenario,cells_before,promotions,levels,units,parcels,usable_before,usable_after,max_parcel_usable,blueprints_fitting_units,parcels_with_fit");
        for (var s : RoadWidthExperiment.scenarios()) {
            var cfg = new SpatialConfig(0, 0, 0, SpatialConfig.Strategy.ORTHOGONAL, HierarchicalGrid.BASE,
                    SpatialConfig.GENERATOR_VERSION, new SpatialConfig.RoadSpec(s.reserved(), s.built()));
            var terrain = TerrainMap.infiniteFlat(64);
            var e = new SettlementEngine(terrain, new SettlementEngine.Territory(), rules, cfg);
            int before = 0;
            var fe = e.frontier(1);
            System.out.println("DEBUG " + s.id() + " plan=" + e.plan().config().roadSpec().reserved(2) + " frontier(60 before)=" + fe.size() + " cfg=" + e.plan().config().roadSpec());
            while (e.plan().committedCells().size() < 60 && before < 200) { if (e.cycle() == null) { before++; if (before > 5) break; } else before = 0; }
            var sBefore = AreaAudit.summarize(e.plan(), rules, terrain);
            int cellsBefore = e.plan().committedCells().size();
            e.demand(new SettlementEngine.Demand(24, 24, Zone.RESIDENTIAL));
            int guard = 0;
            while (guard < 80 && e.plan().committedCells().size() < cellsBefore + 60) { if (e.cycle() == null) guard++; }
            var sAfter = AreaAudit.summarize(e.plan(), rules, terrain);
            int maxUsable = 0;
            for (var p : e.plan().parcels()) {
                int ew = p.width() - 2 * rules.parcels().setback(), ed = p.depth() - 2 * rules.parcels().setback();
                if (ew > 0 && ed > 0) maxUsable = Math.max(maxUsable, ew * ed);
            }
            var fit = BlueprintSizes.fit(e.plan(), rules.parcels().setback(), blueprints);
            int fittingUnits = 0, parcelsWithFit = 0;
            for (var u : e.plan().units()) {
                boolean any = false;
                for (var p : u.parcels()) {
                    int ew = p.width() - 2 * rules.parcels().setback(), ed = p.depth() - 2 * rules.parcels().setback();
                    for (var b : blueprints) if (ew > 0 && ed > 0 && b.fits(ew, ed)) { any = true; parcelsWithFit++; break; }
                }
                if (any) fittingUnits++;
            }
            var levels = new java.util.TreeMap<Integer, Integer>();
            for (var u : e.plan().units()) levels.merge(u.level(), 1, Integer::sum);
            System.out.printf(Locale.ROOT, "%s,%d,%d,%s,%d,%d,%d,%d,%d,%d,%d%n", s.id(), cellsBefore, e.stats().promotions, levels,
                    e.plan().unitCount(), e.plan().parcels().size(), sBefore.get(AreaAudit.Bucket.FINAL_USABLE),
                    sAfter.get(AreaAudit.Bucket.FINAL_USABLE), maxUsable, fittingUnits, parcelsWithFit);
        }
    }
}
