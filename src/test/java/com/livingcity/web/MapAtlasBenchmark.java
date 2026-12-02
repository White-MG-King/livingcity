package com.livingcity.web;

import citysim.LandSuitability.Settings;
import citysim.LandSuitability.Source;
import com.livingcity.data.CityMapSnapshot.Tile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Compares the dev.3 and current map stage using identical fixtures, PNGs and real temporary files. */
public final class MapAtlasBenchmark {
    private static final int TILES = 16;
    private static volatile Object sink;

    private MapAtlasBenchmark() {}

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("livingcity-atlas-bench-");
        try {
            verify(directory);
            for (int round = 0; round <= 3; round++) {
                boolean report = round != 0;
                if (report) System.out.println("Atlas round " + round + " (" + TILES + " tiles)");
                if (round % 2 == 0) {
                    legacy(directory.resolve("old-" + round), report);
                    current(directory.resolve("new-" + round), report);
                } else {
                    current(directory.resolve("new-" + round), report);
                    legacy(directory.resolve("old-" + round), report);
                }
            }
        } finally {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void legacy(Path directory, boolean report) throws Exception {
        var atlas = new Dev3TerrainAtlas(directory);
        var keys = java.util.stream.IntStream.range(0, TILES)
                .mapToObj(i -> new Dev3TerrainAtlas.Key(i, -2, 1)).toList();
        timed("dev.3 surface persist", TILES, report, () -> {
            for (var key : keys) atlas.put(new Dev3TerrainAtlas.Observation(key.minX(), key.minZ(), 1, true, observed()));
        });
        var drawing = new Dev3TerrainAtlas(directory);
        timed("dev.3 cold raster", TILES, report, () -> {
            for (var key : keys) sink = drawing.render(key, MapAtlasBenchmark::seed);
        });
        var disk = new Dev3TerrainAtlas(directory);
        timed("dev.3 disk raster", TILES, report, () -> {
            for (var key : keys) sink = disk.render(key, (x, z) -> null);
        });
        timed("dev.3 memory raster", TILES * 1000, report, () -> {
            for (int i = 0; i < 1000; i++) for (var key : keys) sink = disk.ready(key);
        });
    }

    private static void current(Path directory, boolean report) throws Exception {
        var atlas = new TerrainAtlas(directory);
        var keys = java.util.stream.IntStream.range(0, TILES).mapToObj(i -> new TerrainAtlas.Key(i, -2, 1)).toList();
        timed("current surface persist", TILES, report, () -> {
            for (var key : keys) atlas.put(new TerrainAtlas.Observation(key.minX(), key.minZ(), 1, true, observed()));
        });
        var diagnostics = new MapDiagnostics(true);
        var drawing = new TerrainAtlas(directory, diagnostics);
        timed("current cold raster", TILES, report, () -> {
            for (var key : keys) sink = drawing.render(key, MapAtlasBenchmark::seed);
        });
        if (report) {
            for (var stage : MapDiagnostics.Stage.values()) {
                var sample = diagnostics.snapshot().get(stage);
                if (sample != null) print("  cold " + stage, TILES, sample);
            }
        }
        var disk = new TerrainAtlas(directory);
        timed("current disk raster", TILES, report, () -> {
            for (var key : keys) sink = disk.render(key, (x, z) -> null);
        });
        timed("current memory raster", TILES * 1000, report, () -> {
            for (int i = 0; i < 1000; i++) for (var key : keys) sink = disk.ready(key);
        });
    }

    private static void timed(String label, int units, boolean report, Work work) throws Exception {
        var diagnostics = new MapDiagnostics(true);
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.RASTER, units)) {
            work.run();
        }
        if (report) print(label, units, diagnostics.snapshot().get(MapDiagnostics.Stage.RASTER));
    }

    private static void print(String label, int units, MapDiagnostics.Measurement measurement) {
        String cpu = measurement.cpuNanos() == null ? "unavailable"
                : String.format(Locale.ROOT, "%.1f us/op", measurement.cpuNanos() / 1000.0 / units);
        String bytes = measurement.allocatedBytes() == null ? "unavailable"
                : Long.toString(measurement.allocatedBytes() / units) + " B/op";
        System.out.printf(Locale.ROOT, "%s: %.1f us/op, %.1f ops/s, CPU %s, allocated %s%n", label,
                measurement.wallNanos() / 1000.0 / units, units * 1e9 / measurement.wallNanos(), cpu, bytes);
    }

    private static void verify(Path directory) throws Exception {
        var key = new TerrainAtlas.Key(-2, 1, 1);
        var oldKey = new Dev3TerrainAtlas.Key(key.x(), key.z(), key.step());
        var before = new Dev3TerrainAtlas(directory.resolve("verify-old"));
        var path = directory.resolve("verify-new");
        var after = new TerrainAtlas(path);
        before.put(new Dev3TerrainAtlas.Observation(key.minX(), key.minZ(), 1, true, observed()));
        after.put(new TerrainAtlas.Observation(key.minX(), key.minZ(), 1, true, observed()));
        var old = before.render(oldKey, MapAtlasBenchmark::seed);
        var calls = new AtomicInteger();
        var current = after.render(key, (x, z) -> {
            calls.incrementAndGet();
            return seed(x, z);
        });
        require(calls.get() == 33 * 33 - 16, "Seed columns were repeated or skipped");
        require(Arrays.equals(old.png(), current.png()), "PNG changed at negative coordinates with an observed chunk");
        for (int i = 0; i < old.pixels().length; i++) {
            require(old.pixels()[i].tile().equals(current.pixels()[i].tile())
                    && old.pixels()[i].observed() == current.pixels()[i].observed(), "Raster summary pixels changed");
        }
        var reopened = new TerrainAtlas(path).render(key, (x, z) -> {
            throw new AssertionError("Saved raster should bypass seed sampling");
        });
        require(Arrays.equals(current.png(), reopened.png()), "Raster changed during disk rehydration");
        var superseded = Collections.nCopies(256, seed(2, 3));
        require(!after.put(new TerrainAtlas.Observation(key.minX(), key.minZ(), 0, true, superseded))
                && !after.put(new TerrainAtlas.Observation(key.minX(), key.minZ(), 1, false, superseded))
                && after.observation(key.minX(), key.minZ()).tiles().equals(observed()),
                "An older or same-tick disk observation replaced live terrain");
        verifyIndex(path);
        verifyLand(directory.resolve("verify-land"));
        verifyStale(directory.resolve("verify-stale"), key);
        var timing = new MapDiagnostics();
        require(timing.snapshot().isEmpty(), "Unmeasured stages appeared in diagnostics");
        var scope = timing.measure(MapDiagnostics.Stage.RASTER, 4);
        scope.close();
        scope.close();
        var measurement = timing.snapshot().get(MapDiagnostics.Stage.RASTER);
        require(measurement.operations() == 1 && measurement.units() == 4
                && measurement.cpuNanos() == null && measurement.allocatedBytes() == null,
                "Wall-only measurement counted a repeat or invented CPU or allocations");
        System.out.println("ATLAS VERIFY: identical mixed-source PNGs, persisted index and land reuse, seed memoization and stale write rejection");
    }

    private static void verifyIndex(Path path) throws IOException {
        Files.writeString(path.resolve("surface").resolve("-1.0").resolve("invalid.json.gz"), "ignored");
        var atlas = new TerrainAtlas(path);
        var all = atlas.knownChunks(64);
        require(all.size() == 64 && all.get(0).x == -16 && all.get(0).z == 8
                && all.get(63).x == -9 && all.get(63).z == 15,
                "Index missed raster coverage, counted a duplicate observation or accepted a malformed filename");
        try {
            atlas.knownChunks(63);
            throw new AssertionError("Index accepted more unique chunks than its limit");
        } catch (IOException expected) { }
    }

    private static void verifyLand(Path path) throws IOException {
        var settings = Settings.defaults();
        var atlas = new TerrainAtlas(path);
        var initial = atlas.analyzeLand(0, 0, (x, z) -> new Tile(64, "plains", false, null, false), 63, settings, "seed-a");
        require(initial.source() == Source.SEED && initial.ordinary(), "Seed data was not classified");
        for (int i = 1; i <= 4096; i++) atlas.construction.begin(i, 0);
        require(atlas.construction.ready(0, 0) == null, "Memory cache did not evict a batch result");
        var restored = atlas.analyzeLand(0, 0, (x, z) -> {
            throw new AssertionError("Persisted seed analysis sampled again after memory eviction");
        }, 63, settings, "seed-a");
        require(restored.profile().equals(initial.profile()) && restored.revision() > initial.revision(),
                "Persisted evaluation changed the terrain features or the current revision order");

        var resampled = new TerrainAtlas(path).analyzeLand(0, 0,
                (x, z) -> new Tile(250, "plains", false, null, false), 63, settings, "seed-b");
        require(resampled.profile().maxDryHeight() == 250 && !resampled.ordinary(),
                "A new generator identity reused an outdated seed evaluation");
        atlas.put(new TerrainAtlas.Observation(0, 0, 1, true, observed()));
        var landPath = path.resolve("land/0.0/0.0.json.gz");
        require(!Files.exists(landPath), "A new saved observation left the prior derived file in place");
        var observedLand = atlas.analyzeLand(0, 0, (x, z) -> null, 63, settings, "seed-b");
        require(observedLand.source() == Source.OBSERVED && !observedLand.profile().hasGrade(),
                "Insufficient observed terrain was not preserved");
        var reopened = new TerrainAtlas(path);
        var disk = reopened.analyzeLand(0, 0, (x, z) -> null, 63, settings, "seed-b");
        require(disk.profile().equals(observedLand.profile()) && disk.cost() == Double.POSITIVE_INFINITY
                && reopened.construction.metrics().computations() == 0,
                "NaN and infinity did not round-trip in the private derived cache");
        Files.writeString(landPath, "corrupted");
        var repaired = new TerrainAtlas(path);
        require(repaired.analyzeLand(0, 0, (x, z) -> null, 63, settings, "seed-b").source() == Source.OBSERVED
                && repaired.construction.metrics().computations() == 1, "Corrupt analysis did not recalculate");
    }

    private static void verifyStale(Path path, TerrainAtlas.Key key) throws Exception {
        var atlas = new TerrainAtlas(path);
        var firstSample = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var job = new FutureTask<>(() -> atlas.render(key, (x, z) -> {
            firstSample.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Could not resume stale render");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return seed(x, z);
        }));
        Thread worker = new Thread(job, "atlas benchmark stale render");
        worker.setDaemon(true);
        worker.start();
        try {
            require(firstSample.await(10, TimeUnit.SECONDS), "Render never started");
            require(atlas.render(key, MapAtlasBenchmark::seed) == null, "Concurrent duplicate render was started");
            require(atlas.put(new TerrainAtlas.Observation(key.minX(), key.minZ(), 1, true, observed())),
                    "Failed to store an observation during rendering");
        } finally {
            resume.countDown();
        }
        require(job.get(10, TimeUnit.SECONDS) == null && atlas.ready(key) == null,
                "Stale render was published after an observation changed");
        require(atlas.render(key, MapAtlasBenchmark::seed) != null, "A failed render prevented retry");
    }

    private static Tile seed(int x, int z) {
        int n = Math.floorMod(37 * x + 19 * z, 47);
        return new Tile(44 + n, n < 15 ? "ocean" : "forest", n < 15, null, false,
                null, n < 15 ? (n + 1) : null);
    }

    private static List<Tile> observed() {
        return Collections.nCopies(256, new Tile(68, "forest", false, "oak_leaves", false));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Work { void run() throws Exception; }
}
