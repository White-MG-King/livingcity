package com.livingcity.web;

import com.livingcity.data.CityData;
import com.livingcity.data.CityMapSnapshot;
import com.livingcity.data.CityMapSnapshot.Tile;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.util.collection.PackedIntegerArray;
import net.minecraft.util.math.ChunkPos;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class TerrainAtlasTest {
    public static void run() throws IOException {
        testSavedPlants();
        testSeedGrid();
        testShading();
        testWaterDepth();
        testVisibleCache();
        testInterruptedRefresh();
        testConstructionRanking();
        testConstructionCacheBound();
        testLandRefresh();
        var origin = new citysim.SeaLanes.Cell(0, 0);
        var goal = new citysim.SeaLanes.Cell(3, 0);
        var route = citysim.SeaLanes.findRoute(origin, goal, 8, cell -> cell.z() == 1 || cell.z() == 0 && cell.x() != 1);
        require(route.size() == 6 && route.get(0).equals(origin) && route.get(5).equals(goal), "Lazy sea route crossed land");
        System.out.println("ATLAS PASS: per-block saved surface, plants, 4x4 seed grid, gold, shading, tile boundaries, visible cache retention and atomic refresh");
    }

    private static void testConstructionRanking() throws IOException {
        var directory = Files.createTempDirectory("livingcity-construction-test-");
        var atlas = new TerrainAtlas(directory);
        atlas.put(constructionSurface(0, 1, 1, false));
        atlas.put(constructionSurface(1, 1, 0, false));
        atlas.put(constructionSurface(2, 1, 2, true));
        long steep = CityData.xzKey(0, 0);
        long flat = CityData.xzKey(1, 0);
        long coast = CityData.xzKey(2, 0);
        long unknown = CityData.xzKey(3, 0);
        var candidates = List.of(steep, coast, unknown, flat);
        var original = atlas.constructionTerrain(0, 0);
        try {
            require(CityMapTerrain.rankConstruction(atlas, candidates, false, (x, z) -> null)
                    .equals(List.of(flat, unknown)), "Ordinary preflight accepted extreme terrain or lost its unknown survey fallback");
            require(CityMapTerrain.rankConstruction(atlas, candidates, true, (x, z) -> null).get(0) == coast,
                    "Construction ordering lost its port preference");
            require(atlas.constructionTerrain(0, 0) == original, "Warm preflight recomputed the terrain profile");
            require(atlas.constructionTerrain(3, 0) == null, "Missing map data received a terrain profile");
            long seedDry = CityData.xzKey(4, 0);
            require(CityMapTerrain.rankConstruction(atlas, List.of(unknown, seedDry), false,
                    (x, z) -> new Tile(63, "ocean", x == 14, null, false)).equals(List.of(seedDry, unknown)),
                    "Missing observations lost their seed fallback");
            require(atlas.put(constructionSurface(0, 2, 0, false)), "New observation was rejected");
            require(atlas.constructionTerrain(0, 0) != original, "Replacement reused the previous profile");
            require(!atlas.put(constructionSurface(0, 1, 1, false)), "Older observation replaced current terrain");
            var reopened = new TerrainAtlas(directory);
            require(CityMapTerrain.rankConstruction(reopened, candidates, false, (x, z) -> null)
                    .equals(List.of(steep, flat, unknown)), "Disk lookup reused a superseded observation");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Construction ranking interrupted", interrupted);
        }
    }

    private static void testConstructionCacheBound() {
        var cache = new ConstructionTerrainCache(2);
        var first = constructionSurface(0, 1, 0, false);
        var second = constructionSurface(1, 1, 0, false);
        var third = constructionSurface(2, 1, 0, false);
        var original = cache.summary(first);
        var evicted = cache.summary(second);
        require(cache.summary(first) == original, "Terrain cache did not reuse the same observation");
        cache.summary(third);
        require(cache.summary(first) == original && cache.summary(second) != evicted,
                "Terrain cache did not evict its least recently used observation");
        var retained = cache.summary(first);
        for (int version = 2; version <= 10; version++) {
            cache.summary(constructionSurface(1, version, 0, false));
        }
        require(cache.summary(first) == retained, "Revisions of one chunk evicted another chunk");
        var canopy = new TerrainAtlas.Observation(0, 0, 2, true,
                java.util.Collections.nCopies(256, new Tile(90, "forest", false, "oak_leaves", false)));
        require(!cache.summary(canopy).profile().hasGrade(), "Canopy elevations supplied a terrain grade");
    }

    private static void testLandRefresh() throws IOException {
        var path = Files.createTempDirectory("livingcity-land-refresh-");
        var atlas = new TerrainAtlas(path);
        var steep = constructionSurface(0, 1, 2, false);
        atlas.put(steep);
        atlas.construction.invalidate(0, 0);
        try {
            var candidates = List.of(CityData.xzKey(0, 0));
            require(CityMapTerrain.rankConstruction(atlas, candidates, false, (x, z) -> null, 63,
                    citysim.LandSuitability.Settings.defaults(), key -> true).equals(candidates),
                    "Dirty terrain was excluded using its old observation");
            require(atlas.construction.ready(0, 0) == null, "Preflight republished a dirty observation");
        } catch (InterruptedException failure) { throw new AssertionError(failure); }
        var ground = java.util.Collections.nCopies(256, new Tile(64, "forest", false, "grass_block", false));
        var canopy = java.util.Collections.nCopies(256, new Tile(85, "forest", false, "oak_leaves", false));
        var snapshot = new TerrainAtlas.Observation(0, 0, 2, true, canopy, List.of(), ground);
        require(atlas.put(snapshot), "Ground snapshot did not replace a legacy observation");
        var reopened = new TerrainAtlas(path);
        var saved = reopened.observation(0, 0);
        require(saved.ground().equals(ground) && saved.tiles().equals(canopy), "Ground and canopy did not survive disk reload");
        require(reopened.construction.analyze(0, 0, saved, (x, z) -> null, 63,
                citysim.LandSuitability.Settings.defaults()).ordinary(), "Forest ground was blocked by its tree canopy");
        require(!CityMapTerrain.shouldCapture(saved, canopy, ground, false, false), "Unchanged clean surface was resaved");
        require(CityMapTerrain.shouldCapture(saved, canopy, ground, true, false)
                && CityMapTerrain.shouldCapture(saved, canopy, ground, false, true),
                "Restoring ground during an in-flight save lost the final snapshot");
        var json = new com.google.gson.Gson().toJson(new CityMapTerrain.LandCell(0, 0, "UNKNOWN", "INSUFFICIENT_COVERAGE",
                "UNKNOWN", "unknown", 0, null, null, null, null, null, null, 0, 0, 0, null));
        require(!json.contains("NaN") && !json.contains("Infinity"), "Unknown terrain broke the HTTP response");
    }

    private static TerrainAtlas.Observation constructionSurface(int chunkX, long tick, int grade, boolean water) {
        var tiles = new ArrayList<Tile>(256);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                boolean wet = water && x < 4;
                tiles.add(new Tile(wet ? 63 : 64 + grade * x, "plains", wet, wet ? "water" : "grass_block", false));
            }
        }
        return new TerrainAtlas.Observation(chunkX, 0, tick, true, tiles);
    }

    private static void testWaterDepth() throws IOException {
        var atlas = new TerrainAtlas(Files.createTempDirectory("livingcity-depth-test-"));
        var raster = atlas.render(new TerrainAtlas.Key(0, 0, 1), (x, z) -> new Tile(63, "ocean", true, null, false).withDepth(x < 1 ? 5 : x == 1 ? 10 : 11));
        var image = ImageIO.read(new ByteArrayInputStream(raster.png()));
        int shallow = image.getRGB(2, 10) >> 16 & 255;
        int coastal = image.getRGB(6, 10) >> 16 & 255;
        int deep = image.getRGB(10, 10) >> 16 & 255;
        require(shallow > coastal && coastal > deep, "Water depth did not darken at 5/10 boundaries");
    }

    private static void testSavedPlants() {
        NbtList palette = new NbtList();
        for (String name : List.of("grass_block", "grass", "tall_grass", "gold_block")) {
            var entry = new NbtCompound();
            entry.putString("Name", "minecraft:" + name);
            palette.add(entry);
        }
        var blocks = new PackedIntegerArray(4, 4096);
        blocks.set(1 + 2 * 16 + 256, 1);
        blocks.set(2 + 2 * 16 + 256, 2);
        blocks.set(2 + 2 * 16 + 512, 2);
        blocks.set(3 + 2 * 16 + 768, 3);
        var states = new NbtCompound();
        states.put("palette", palette);
        states.putLongArray("data", blocks.getData());
        var section = new NbtCompound();
        section.putByte("Y", (byte) 0);
        section.put("block_states", states);
        var biome = new NbtCompound();
        var biomePalette = new NbtList();
        biomePalette.add(NbtString.of("minecraft:plains"));
        biome.put("palette", biomePalette);
        section.put("biomes", biome);
        var sections = new NbtList();
        sections.add(section);
        var heights = new PackedIntegerArray(9, 256);
        for (int i = 0; i < 256; i++) heights.set(i, 1);
        heights.set(2 * 16 + 1, 2);
        heights.set(2 * 16 + 2, 3);
        heights.set(2 * 16 + 3, 4);
        var heightmaps = new NbtCompound();
        heightmaps.putLongArray("WORLD_SURFACE", heights.getData());
        var chunk = new NbtCompound();
        chunk.putString("Status", "minecraft:full");
        chunk.put("sections", sections);
        chunk.put("Heightmaps", heightmaps);
        var surface = SavedMapTerrain.sample(new ChunkPos(0, 0), chunk, 384);
        require(surface != null && surface.tiles().size() == 256, "Saved surface lost individual columns");
        require(surface.at(1, 2).y() == 0 && surface.at(2, 2).y() == 0, "Small plants changed map height");
        require(surface.at(3, 2).y() == 3 && surface.at(3, 2).material().equals("gold_block"), "Gold column was filtered");
        require(!CityMapSnapshot.ignoredMapPlant(Blocks.OAK_LEAVES.getDefaultState()), "Tree canopy was filtered");
    }

    private static void testSeedGrid() throws IOException {
        var atlas = new TerrainAtlas(Files.createTempDirectory("livingcity-seed-test-"));
        var calls = new HashSet<Long>();
        var raster = atlas.render(new TerrainAtlas.Key(0, 0, 1), (x, z) -> {
            calls.add(ChunkPos.toLong(x, z));
            return new Tile(64, x == 1 ? "desert" : "plains", false, null, false);
        });
        var image = ImageIO.read(new ByteArrayInputStream(raster.png()));
        require(image.getWidth() == 128 && image.getHeight() == 128, "Wrong full resolution raster size");
        require(calls.size() == 33 * 33 && calls.contains(ChunkPos.toLong(31, 31)), "Seed grid skipped four-block cells");
        require(image.getRGB(4, 8) == image.getRGB(7, 8) && image.getRGB(3, 8) != image.getRGB(4, 8), "Seed cells lost fixed 4x4 scale");
    }

    private static void testShading() throws IOException {
        var atlas = new TerrainAtlas(Files.createTempDirectory("livingcity-shading-test-"));
        for (int cx = 7; cx <= 8; cx++) {
            var tiles = new ArrayList<Tile>();
            for (int z = 0; z < 16; z++) {
                for (int dx = 0; dx < 16; dx++) {
                    int x = cx * 16 + dx;
                    int y = x >= 126 && x <= 128 && z >= 5 && z <= 7 ? 65 : 64;
                    if (x >= 132 && x <= 134 && z >= 5 && z <= 7) y = 63;
                    tiles.add(new Tile(y, "plains", false, "grass_block", false, 0x80a060));
                }
            }
            atlas.put(new TerrainAtlas.Observation(cx, 0, 1, true, tiles));
        }
        var left = new TerrainAtlas.Key(0, 0, 1);
        var right = new TerrainAtlas.Key(1, 0, 1);
        var a = atlas.render(left, (x, z) -> new Tile(64, "plains", false, null, false));
        var b = atlas.render(right, (x, z) -> new Tile(64, "plains", false, null, false));
        var first = ImageIO.read(new ByteArrayInputStream(a.png()));
        var second = ImageIO.read(new ByteArrayInputStream(b.png()));
        int flat = first.getRGB(125, 4) & 255;
        require((first.getRGB(127, 5) & 255) > flat, "Raised northern edge did not brighten");
        require(first.getRGB(127, 5) == second.getRGB(0, 5), "Shadow changed across the tile seam");
        require((second.getRGB(5, 5) & 255) < flat, "Depressed northern edge did not darken");
        var old = atlas.observation(7, 0);
        var changed = new ArrayList<>(old.tiles());
        changed.set(5 * 16 + 15, new Tile(66, "plains", false, "grass_block", false, 0x80a060));
        atlas.put(new TerrainAtlas.Observation(7, 0, 2, true, changed));
        require(atlas.ready(left) == a && atlas.ready(right) == b && atlas.needsRender(left) && atlas.needsRender(right),
                "An edit removed the old display image or failed to queue neighbouring shadows");
        var refreshed = atlas.render(left, (x, z) -> new Tile(64, "plains", false, null, false));
        require(refreshed != a && atlas.ready(left) == refreshed && !atlas.needsRender(left)
                && atlas.ready(right) == b && atlas.needsRender(right), "Refresh was not published independently for each tile");
    }

    private static void testVisibleCache() throws IOException {
        var atlas = new TerrainAtlas(Files.createTempDirectory("livingcity-visible-test-"), 4);
        var visible = java.util.stream.IntStream.range(0, 6).mapToObj(x -> new TerrainAtlas.Key(x, 0, 1)).toList();
        atlas.keepVisible(visible);
        for (var key : visible) atlas.render(key, (x, z) -> new Tile(64, "plains", false, null, false));
        for (var key : visible) require(atlas.ready(key) != null, "A visible tile was evicted by the fixed cache limit");
        var offscreen = new TerrainAtlas.Key(20, 0, 1);
        atlas.render(offscreen, (x, z) -> new Tile(64, "plains", false, null, false));
        require(atlas.ready(offscreen) == null, "Offscreen render displaced a pinned view");
        for (var key : visible) require(atlas.ready(key) != null, "Offscreen work created a visible hole");
        atlas.keepVisible(List.of(visible.get(0)));
        require(atlas.ready(visible.get(0)) != null && visible.stream().filter(k -> atlas.ready(k) != null).count() == 4,
                "Moving the view failed to release offscreen cache entries");
        atlas.keepVisible(List.of(offscreen));
        require(atlas.render(offscreen, (x, z) -> { throw new AssertionError("saved raster unnecessarily recomputed"); }) != null,
                "Evicted raster was not available from disk");
    }

    private static void testInterruptedRefresh() throws IOException {
        var atlas = new TerrainAtlas(Files.createTempDirectory("livingcity-refresh-test-"));
        var key = new TerrainAtlas.Key(0, 0, 1);
        require(atlas.ready(key) == null && atlas.needsRender(key), "An unrendered import tile was considered complete");
        var old = atlas.render(key, (x, z) -> new Tile(64, "plains", false, null, false));
        require(old != null && !atlas.needsRender(key), "A clean rendered import tile still needed rendering");
        var ground = java.util.Collections.nCopies(256, new Tile(64, "plains", false, "grass_block", false));
        atlas.put(new TerrainAtlas.Observation(0, 0, 1, true, ground));
        require(atlas.ready(key) == old && atlas.needsRender(key),
                "A dirty import tile was considered complete while its previous raster remained available");
        var pending = java.util.concurrent.ConcurrentHashMap.<TerrainAtlas.Key>newKeySet();
        pending.add(key);
        var completed = new ArrayList<TerrainAtlas.Key>();
        java.util.function.Consumer<TerrainAtlas.Key> painted = tile -> {
            if (pending.remove(tile)) completed.add(tile);
        };
        var requested = new ArrayList<TerrainAtlas.Key>();
        require(CityMapTerrain.paintImportBatch(atlas, pending, java.util.Set.of(), painted, requested::add)
                        && requested.equals(List.of(key)) && pending.contains(key) && completed.isEmpty(),
                "Import failed to schedule the dirty tile or counted its previous raster as complete");
        require(atlas.render(key, (x, z) -> null) == null && atlas.ready(key) == old && atlas.needsRender(key),
                "Incomplete refresh removed the display fallback");
        var changed = new java.util.concurrent.atomic.AtomicBoolean();
        var interrupted = atlas.render(key, (x, z) -> {
            if (changed.compareAndSet(false, true)) try {
                atlas.put(new TerrainAtlas.Observation(0, 0, 2, true,
                        java.util.Collections.nCopies(256, new Tile(65, "plains", false, "gold_block", false))));
            } catch (IOException error) { throw new java.io.UncheckedIOException(error); }
            return new Tile(64, "plains", false, null, false);
        });
        require(interrupted == null && atlas.ready(key) == old && atlas.needsRender(key),
                "A stale in-flight refresh replaced the old display image");
        var latest = atlas.render(key, (x, z) -> new Tile(64, "plains", false, null, false));
        require(latest != null && latest != old && atlas.ready(key) == latest && !atlas.needsRender(key),
                "Completed refresh was not swapped in");
        require(!CityMapTerrain.paintImportBatch(atlas, pending, java.util.Set.of(), painted, requested::add)
                        && requested.equals(List.of(key)) && pending.isEmpty() && completed.equals(List.of(key)),
                "Import failed to count the refreshed tile or scheduled a redundant render");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
