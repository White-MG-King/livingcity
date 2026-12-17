package citysim;

/**
 * Stage A.3 / A3-8: multi-civilisation parameters (interface only). Values are presets a future
 * civilisation AI can pick; nothing in the planner reads them yet except through explicit tests
 * (e.g. {@link SettlementTraits#usableAt60Cells()}).
 */
public final class TraitsTest {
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

    private static void run() {
        var values = SettlementTraits.values();
        check(values.length == 3, "three trait presets (agrarian, merchant, industrial)");
        for (var t : values) {
            check(t.reserved().length == 6 && t.built().length == 6, t.name() + " has 6-level RoadSpec arrays");
            check(t.reserved()[1] >= 1 && t.reserved()[1] <= t.reserved()[5], t.name() + " reserved widths monotonic in level");
            boolean inside = true;
            for (int i = 1; i <= 5; i++) if (t.built()[i] > t.reserved()[i]) inside = false;
            check(inside, t.name() + " built <= reserved for all levels");
            check(t.plotScale() > 0 && t.trafficDemand() >= 0 && t.trafficDemand() <= 1
                    && t.industrialisation() >= 0 && t.industrialisation() <= 1 && t.landPrice() >= 0 && t.landPrice() <= 1,
                    t.name() + " reserved traits in [0,1]");
        }
        // usable at 60 cells reflects the road width preset (narrower -> more usable, per A3-2).
        long agrarian = SettlementTraits.AGRARIAN.usableAt60Cells();
        long merchant = SettlementTraits.MERCHANT.usableAt60Cells();
        long industrial = SettlementTraits.INDUSTRIAL.usableAt60Cells();
        System.out.println("  60-cell usable: agrarian=" + agrarian + " merchant=" + merchant + " industrial=" + industrial);
        check(agrarian > merchant && merchant >= industrial, "agrarian >= merchant >= industrial at 60 cells (narrower roads > wider)");
        check(agriculturalPresetMatchesB(), "agrarian preset matches road-width scenario B table");
        check(merchantPresetMatchesC(), "merchant preset matches road-width scenario C table");
        check(industrialPresetMatchesA(), "industrial preset matches road-width default table A");
    }

    private static boolean agriculturalPresetMatchesB() {
        int[] r = RoadWidthExperiment.scenarioB().reserved(), b = RoadWidthExperiment.scenarioB().built();
        int[] tr = SettlementTraits.AGRARIAN.reserved(), tb = SettlementTraits.AGRARIAN.built();
        for (int i = 0; i < 6; i++) if (r[i] != tr[i] || b[i] != tb[i]) return false;
        return true;
    }

    private static boolean merchantPresetMatchesC() {
        int[] r = RoadWidthExperiment.scenarioC().reserved(), b = RoadWidthExperiment.scenarioC().built();
        int[] tr = SettlementTraits.MERCHANT.reserved(), tb = SettlementTraits.MERCHANT.built();
        for (int i = 0; i < 6; i++) if (r[i] != tr[i] || b[i] != tb[i]) return false;
        return true;
    }

    private static boolean industrialPresetMatchesA() {
        int[] r = RoadWidthExperiment.scenarioA().reserved(), b = RoadWidthExperiment.scenarioA().built();
        int[] tr = SettlementTraits.INDUSTRIAL.reserved(), tb = SettlementTraits.INDUSTRIAL.built();
        for (int i = 0; i < 6; i++) if (r[i] != tr[i] || b[i] != tb[i]) return false;
        return true;
    }
}
