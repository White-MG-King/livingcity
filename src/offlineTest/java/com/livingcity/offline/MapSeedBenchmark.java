package com.livingcity.offline;

import com.livingcity.data.CityMapSnapshot.Tile;
import com.livingcity.web.MapDiagnostics;
import net.minecraft.registry.BuiltinRegistries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.world.HeightLimitView;
import net.minecraft.world.Heightmap;
import net.minecraft.world.gen.WorldPresets;
import net.minecraft.world.gen.chunk.ChunkGeneratorSettings;
import net.minecraft.world.gen.chunk.NoiseChunkGenerator;
import net.minecraft.world.gen.noise.NoiseConfig;

import java.util.Locale;

/** Compares the production seed-estimate operations without starting or modifying a Minecraft world. */
public final class MapSeedBenchmark {
    private static final int CHUNKS = 64;
    private static final long SEED = 268628;
    private static volatile Object sink;

    private MapSeedBenchmark() {}

    public static void main(String[] args) {
        VanillaSeedSampler.prepare();
        var registries = BuiltinRegistries.createWrapperLookup();
        var generator = (NoiseChunkGenerator) registries.getWrapperOrThrow(RegistryKeys.WORLD_PRESET)
                .getOrThrow(WorldPresets.DEFAULT).value().getOverworld().orElseThrow().chunkGenerator();
        var settings = generator.getSettings().value();
        var height = HeightLimitView.create(settings.generationShapeConfig().minimumY(), settings.generationShapeConfig().height());
        var estimates = new Estimates(generator, NoiseConfig.create(registries.createRegistryLookup(),
                ChunkGeneratorSettings.OVERWORLD, SEED), height, settings.seaLevel());
        var offline = new VanillaSeedSampler(SEED);
        int aboveSea = 0, batchDifferences = 0;
        for (int index = 0; index < CHUNKS; index++) {
            int cx = chunkX(index), cz = chunkZ(index);
            var batch = offline.surfaceChunk(cx, cz);
            for (int i = 0; i < 16; i++) {
                int x = cx * 4 + i % 4, z = cz * 4 + i / 4;
                var before = estimates.sample(x, z, false);
                var after = estimates.sample(x, z, true);
                if (!before.equals(after)) throw new AssertionError("Seed estimate changed at " + x + "," + z);
                if (before.y() > settings.seaLevel()) aboveSea++;
                var tile = batch.get(i);
                // The offline batch exposes no floor depth. Compare only the fields it actually returns.
                if (tile.y() != before.y() || tile.water() != before.water() || !tile.biome().equals(before.biome())) {
                    batchDifferences++;
                }
            }
        }
        System.out.printf("Vanilla Overworld seed %d, %d chunks × 16 columns, %d above sea level.%n", SEED, CHUNKS, aboveSea);
        System.out.printf("Seed regression: legacy and floor-skip estimates identical; offline batch differences %d/%d.%n",
                batchDifferences, CHUNKS * 16);
        for (int round = 0; round <= 3; round++) {
            boolean report = round > 0;
            if (report) System.out.println("Seed round " + round);
            if (round % 2 == 0) {
                measure("dev.3 seed", report, () -> columns(estimates, false));
                measure("floor-skip seed", report, () -> columns(estimates, true));
            } else {
                measure("floor-skip seed", report, () -> columns(estimates, true));
                measure("dev.3 seed", report, () -> columns(estimates, false));
            }
            measure("offline batch seed", report, () -> {
                for (int i = 0; i < CHUNKS; i++) sink = offline.surfaceChunk(chunkX(i), chunkZ(i));
            });
        }
    }

    private static int chunkX(int index) { return (index % 8 - 4) * 13; }
    private static int chunkZ(int index) { return (index / 8 - 4) * 17; }

    private static void columns(Estimates estimates, boolean skipFloor) {
        for (int index = 0; index < CHUNKS; index++) {
            int x = chunkX(index) * 4, z = chunkZ(index) * 4;
            for (int i = 0; i < 16; i++) sink = estimates.sample(x + i % 4, z + i / 4, skipFloor);
        }
    }

    private static void measure(String label, boolean report, Runnable work) {
        var diagnostics = new MapDiagnostics(true);
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.SEED, CHUNKS)) {
            work.run();
        }
        if (!report) return;
        var result = diagnostics.snapshot().get(MapDiagnostics.Stage.SEED);
        var cpu = result.cpuNanos() == null ? "unavailable" : String.format(Locale.ROOT, "%.2f ms/chunk",
                result.cpuNanos() / 1e6 / CHUNKS);
        var bytes = result.allocatedBytes() == null ? "unavailable" : (result.allocatedBytes() / CHUNKS) + " B/chunk";
        System.out.printf(Locale.ROOT, "%s: %.2f ms/chunk, %.1f chunks/s, CPU %s, allocated %s%n",
                label, result.wallNanos() / 1e6 / CHUNKS, result.unitsPerSecond(), cpu, bytes);
    }

    private record Estimates(NoiseChunkGenerator generator, NoiseConfig noise, HeightLimitView height, int sea) {
        Tile sample(int quartX, int quartZ, boolean skipFloor) {
            int x = quartX * 4 + 2, z = quartZ * 4 + 2;
            int y = Math.max(height.getBottomY(), generator.getHeight(
                    x, z, Heightmap.Type.WORLD_SURFACE_WG, height, noise) - 1);
            int floor = skipFloor && y > sea ? y : generator.getHeight(
                    x, z, Heightmap.Type.OCEAN_FLOOR_WG, height, noise) - 1;
            boolean water = y <= sea && floor < y;
            String biome = generator.getBiomeSource().getBiome(quartX, y >> 2, quartZ, noise.getMultiNoiseSampler())
                    .getKey().map(key -> key.getValue().getPath()).orElse("unknown");
            var tile = new Tile(y, biome, water, null, false);
            return water ? tile.withDepth(y - floor) : tile;
        }
    }
}
