package com.livingcity.web;

import citysim.LandSuitability.Settings;
import citysim.LandSuitability.Source;
import com.livingcity.data.CityMapSnapshot.Tile;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

public final class LandAnalysisCacheTest {
    private static final Settings SETTINGS = Settings.defaults();
    private static final Tile GRASS = new Tile(64, "plains", false, "grass_block", false);
    private static final Tile CANOPY = new Tile(89, "forest", false, "oak_leaves", false);
    private static final BiFunction<Integer, Integer, Tile> NO_SEED = (x, z) -> null;

    public static void run() {
        testObservations();
        testSeed();
        testRegions();
        testConcurrentPublication();
        System.out.println("LAND CACHE PASS: source, revisions, seed fallback, concurrent analysis, region scope and eviction");
    }

    private static void testObservations() {
        var cache = new ConstructionTerrainCache(4);
        var old = observed(0, 0, 1, CANOPY);
        var oldToken = cache.begin(0, 0);
        var unknown = cache.analyze(oldToken, old, NO_SEED, 63, SETTINGS);
        require(unknown.source() == Source.OBSERVED && !unknown.profile().hasGrade(),
                "Legacy canopy was measured as dry ground");

        var newGround = new TerrainAtlas.Observation(0, 0, 2, true,
                Collections.nCopies(256, CANOPY), List.of(), Collections.nCopies(256, GRASS));
        var current = cache.analyze(0, 0, newGround, NO_SEED, 63, SETTINGS);
        require(current != null && current.ordinary() && current.revision() > unknown.revision(),
                "New observed ground did not replace the older evaluation");
        require(cache.analyze(oldToken, old, NO_SEED, 63, SETTINGS) == null, "Old inputs replaced newer results");
        require(cache.ready(0, 0) == current, "Ready lookup missed a published evaluation");
        require(cache.analyze(0, 0, newGround, NO_SEED, 63, SETTINGS) == current,
                "Snapshot identity failed to reuse the evaluation");

        var resized = new Settings(SETTINGS.maxWaterFraction(), SETTINGS.maxHeightAboveSea(),
                SETTINGS.maxGrade(), SETTINGS.maxRoughness(), SETTINGS.maxLocalRelief(),
                SETTINGS.maxEdgeDifference() + 1);
        var beforeSettings = cache.begin(0, 0);
        cache.configure(resized);
        require(cache.ready(0, 0) == null && cache.analyze(beforeSettings, newGround, NO_SEED, 63, SETTINGS) == null,
                "Settings change retained old work or ready results");
    }

    private static void testSeed() {
        var cache = new ConstructionTerrainCache(2);
        var calls = new AtomicInteger();
        require(cache.analyze(1, 1, null, NO_SEED, 63, SETTINGS) == null,
                "Incomplete seed input was published");
        var seeded = cache.analyze(1, 1, null, (x, z) -> {
            require(x >= 4 && x <= 7 && z >= 4 && z <= 7, "Seed lookup left the chunk grid");
            calls.incrementAndGet();
            return GRASS;
        }, 63, SETTINGS);
        require(calls.get() == 16 && seeded.source() == Source.SEED && seeded.biome().equals("plains"),
                "Seed input was sampled at the wrong resolution or labeled as observed");
        require(cache.analyze(1, 1, null, NO_SEED, 63, SETTINGS) == seeded,
                "Complete seed analysis was not reused");
    }

    private static void testRegions() {
        var cache = new ConstructionTerrainCache(2);
        cache.analyze(0, 0, observed(0, 0, 1, GRASS), NO_SEED, 63, SETTINGS);
        cache.analyze(10, 10, observed(10, 10, 1, GRASS), NO_SEED, 63, SETTINGS);
        int edge = SETTINGS.maxEdgeDifference();
        require(cache.readyRegion(0, 0, 1, 1, edge) == null, "Ready region lookup computed a cold region");
        var first = cache.regions(0, 0, 1, 1, edge);
        require(cache.readyRegion(0, 0, 1, 1, edge) == first, "Ready region lookup missed the cached result");
        var distant = cache.regions(10, 10, 1, 1, edge);
        require(first.fits(1, 1) && distant.fits(1, 1), "Ready land did not form development regions");
        require(cache.regions(0, 0, 1, 1, edge) == first, "Unchanged region was rebuilt");

        cache.invalidate(-1, 0);
        var afterHalo = cache.regions(0, 0, 1, 1, edge);
        require(afterHalo != first && cache.regions(10, 10, 1, 1, edge) == distant,
                "Halo invalidation missed the near region or rebuilt a distant region");
        require(cache.ready(10, 10) != null, "Distant land was cleared by local invalidation");
        cache.analyze(11, 10, observed(11, 10, 1, GRASS), NO_SEED, 63, SETTINGS);
        require(cache.ready(0, 0) == null && cache.metrics().evictions() == 1,
                "Chunk cache did not enforce capacity");
        require(cache.regions(0, 0, 1, 1, edge) != afterHalo && !cache.regions(0, 0, 1, 1, edge).fits(1, 1),
                "Evicted land remained available through the region cache");

        var bounded = new ConstructionTerrainCache(1);
        var original = bounded.regions(0, 0, 1, 1, edge);
        for (int x = 1; x <= 32; x++) bounded.regions(x, 0, 1, 1, edge);
        require(bounded.regions(0, 0, 1, 1, edge) != original, "Region cache exceeded capacity");
    }

    private static void testConcurrentPublication() {
        var cache = new ConstructionTerrainCache(4);
        var workers = Executors.newFixedThreadPool(2);
        var computing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var token = cache.begin(0, 0);
        try {
            var stale = workers.submit(() -> cache.analyze(token, null, (x, z) -> {
                computing.countDown();
                await(release);
                return GRASS;
            }, 63, SETTINGS));
            await(computing);
            var shared = workers.submit(() -> cache.analyze(0, 0, null, NO_SEED, 63, SETTINGS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.metrics().hits() == 0 && System.nanoTime() < deadline) Thread.yield();
            require(cache.metrics().hits() == 1 && cache.metrics().computations() == 1,
                    "Concurrent identical inputs did not share a computation");
            cache.invalidate(0, 0);
            var current = cache.analyze(0, 0, observed(0, 0, 2, GRASS), NO_SEED, 63, SETTINGS);
            release.countDown();
            require(stale.get(5, TimeUnit.SECONDS) == null && shared.get(5, TimeUnit.SECONDS) == null
                    && cache.ready(0, 0) == current, "Invalidated analysis overwrote the current evaluation");
        } catch (Exception failure) {
            throw new AssertionError("Concurrent land analysis failed", failure);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    private static TerrainAtlas.Observation observed(int x, int z, long tick, Tile tile) {
        return new TerrainAtlas.Observation(x, z, tick, true, Collections.nCopies(256, tile));
    }

    private static void await(CountDownLatch latch) {
        try {
            require(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for land analysis");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for land analysis", interrupted);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
