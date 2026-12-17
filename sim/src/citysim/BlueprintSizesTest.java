package citysim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage A.3 / A3-3 unit test: parse the 13 real bundled blueprints and check their footprints,
 * entrance facing, rotation, and which fit given buildable envelopes.
 */
public final class BlueprintSizesTest {
    private static int passed, failed;

    public static void main(String[] args) throws IOException {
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

    private static void run() throws IOException {
        var list = BlueprintSizes.load(Path.of("src/main/resources/data/livingcity/blueprints"));
        check(list.size() == 13, "13 blueprints parsed, got " + list.size());
        var byId = new java.util.HashMap<String, BlueprintSizes.Blueprint>();
        for (var b : list) byId.put(b.id(), b);
        check(byId.containsKey("house_small_test") && byId.get("house_small_test").width() == 7 && byId.get("house_small_test").depth() == 9,
                "house_small_test footprint 7x9");
        check(byId.containsKey("large_industrial_test") && byId.get("large_industrial_test").width() == 24 && byId.get("large_industrial_test").depth() == 24,
                "large_industrial_test footprint 24x24");
        check(byId.containsKey("port") && byId.get("port").width() == 20 && byId.get("port").depth() == 16, "port footprint 20x16");
        check(byId.get("chapel").facing().equals("EAST"), "chapel entrance on EAST edge");
        check(byId.get("house_small_test").facing().equals("SOUTH"), "house_small_test entrance on SOUTH edge");
        check(byId.get("house_4bed_combo").facing().equals("EAST"), "house_4bed_combo entrance EAST");
        check(!byId.get("quarry").entranceOnEdge() && byId.get("quarry").entranceX() < 0 && !byId.get("quarry").hasBlocks(), "quarry: ledger-only, no entrance, no blocks, 16x16 placeholder footprint");
        // Rotation: any footprint can be rotated 90 degrees.
        check(byId.get("port").fits(16, 20), "port 20x16 fits a 16x20 envelope when rotated");
        check(!byId.get("port").fits(16, 16), "port does not fit 16x16");
        check(byId.get("house_small_test").fits(7, 9), "house_small_test fits 7x9 envelope exactly");
        check(!byId.get("house_small_test").fits(5, 5), "house_small_test does not fit the default 5x5 buildable envelope");
        // Fit counts for standard envelopes.
        int fit7x7Parcel = 0; // 7x7 parcel -> 5x5 envelope
        int fit16x16Parcel = 0; // -> 14x14
        int fit24x24Parcel = 0; // -> 22x22
        for (var b : list) {
            if (b.fits(5, 5)) fit7x7Parcel++;
            if (b.fits(14, 14)) fit16x16Parcel++;
            if (b.fits(22, 22)) fit24x24Parcel++;
        }
        check(fit7x7Parcel == 0, "no real blueprint fits default 7x7 parcel after setback 1 (5x5)");
        check(fit16x16Parcel == 5, "5 blueprints fit a 16x16 parcel (14x14 envelope), got " + fit16x16Parcel);
        check(fit24x24Parcel == 12, "12 blueprints fit a 24x24 parcel (22x22 envelope), got " + fit24x24Parcel);
        // With a 30x30 parcel (28x28) all 13 fit.
        int all = 0;
        for (var b : list) if (b.fits(28, 28)) all++;
        check(all == 13, "all 13 fit a 30x30 parcel (28x28 envelope)");
    }
}
