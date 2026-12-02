package com.livingcity.web;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.livingcity.data.CityMapSnapshot.Tile;
import citysim.LandSuitability.Evaluation;
import citysim.LandSuitability.Settings;
import citysim.LandSuitability.Source;
import citysim.MapBatch;
import citysim.SeaLanes;
import net.minecraft.util.math.ChunkPos;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Disk access and raster work run in the atlas worker pool. Readers only access published memory entries. */
final class TerrainAtlas {
    static final int WORLD_LIMIT = 1_875_000;
    static final int MAX_STEP = 1;
    static final int CHUNKS = 8;
    static final int PIXELS = CHUNKS * 16;
    private static final int SUMMARY_SIDE = PIXELS / 4;
    private static final int CHUNK_MEMO_SIDE = CHUNKS + 1;
    private static final int SAMPLE_MEMO_SIDE = SUMMARY_SIDE + 1;
    private static final Gson JSON = new Gson();
    private static final Gson LAND_JSON = new GsonBuilder().serializeSpecialFloatingPointValues().create();
    private static final int LAND_FORMAT = 1;
    private static final int OBSERVATION_CACHE = 1024;
    private static final int IMAGE_CACHE = 1024;
    private static final String CACHE_SUFFIX = ".json.gz";

    record Key(int x, int z, int step) {
        int span() { return CHUNKS * step; }
        int minX() { return x * span(); }
        int minZ() { return z * span(); }
        boolean insideWorld() {
            long left = (long) x * span(), top = (long) z * span();
            return left < WORLD_LIMIT && left + span() > -WORLD_LIMIT
                    && top < WORLD_LIMIT && top + span() > -WORLD_LIMIT;
        }
        static Key at(int chunkX, int chunkZ, int step) {
            return new Key(Math.floorDiv(chunkX, CHUNKS * step), Math.floorDiv(chunkZ, CHUNKS * step), step);
        }
    }
    record Observation(int x, int z, long tick, boolean live, List<Tile> tiles, List<Integer> waterRegions, List<Tile> ground) {
        Observation {
            tiles = List.copyOf(tiles);
            waterRegions = waterRegions == null ? List.of() : List.copyOf(waterRegions);
            ground = ground == null ? List.of() : List.copyOf(ground);
        }
        Observation(int x, int z, long tick, boolean live, List<Tile> tiles, List<Integer> waterRegions) {
            this(x, z, tick, live, tiles, waterRegions, List.of());
        }
        Observation(int x, int z, long tick, boolean live, List<Tile> tiles) {
            this(x, z, tick, live, tiles, List.of());
        }
        Tile at(int blockX, int blockZ) { return tiles.get((blockZ & 15) * 16 + (blockX & 15)); }
        int waterAreaAt(int blockX, int blockZ) {
            int bit = 1 << (((blockZ & 15) >> 2) * 4 + ((blockX & 15) >> 2));
            for (int region : waterRegions) if ((region & bit) != 0) return Integer.bitCount(region);
            return 0;
        }
        Observation withNavigation() {
            int water = 0;
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) if (at(x * 4 + 2, z * 4 + 2).water()) water |= 1 << (z * 4 + x);
            }
            return new Observation(x, z, tick, live, tiles, SeaLanes.localWaterRegions(water), ground);
        }
    }
    record Pixel(Tile tile, boolean observed) {}
    private record StoredLand(int format, Settings settings, int seaLevel, String fingerprint, Evaluation evaluation) {}
    private static final int RENDER_FORMAT = 2;
    record Raster(String version, Pixel[] pixels, byte[] png, int format) {
        Pixel pixel(Key key, int blockX, int blockZ) {
            int x = Math.floorDiv(blockX - (key.minX() << 4), 4);
            int z = Math.floorDiv(blockZ - (key.minZ() << 4), 4);
            return x < 0 || z < 0 || x >= SUMMARY_SIDE || z >= SUMMARY_SIDE ? null : pixels[z * SUMMARY_SIDE + x];
        }
    }
    static final class RenderJob {
        boolean stale;
    }

    private final Object io = new Object();
    final ConstructionTerrainCache construction;
    private final Path directory;
    private final int imageCache;
    private final MapDiagnostics diagnostics;
    private final Map<Key, Raster> images = new LinkedHashMap<>(256, .75f, true);
    private final Map<Long, Optional<Observation>> observed = new LinkedHashMap<>(256, .75f, true);
    private final Map<Key, RenderJob> rendering = new LinkedHashMap<>();
    private final Set<Key> dirty = ConcurrentHashMap.newKeySet();
    private Set<Key> visible = Set.of(); // guarded by images; viewport comes from the HTTP reader

    TerrainAtlas(Path directory) { this(directory, IMAGE_CACHE, new MapDiagnostics()); }
    TerrainAtlas(Path directory, MapDiagnostics diagnostics) { this(directory, IMAGE_CACHE, diagnostics); }
    TerrainAtlas(Path directory, int imageCache) {
        this(directory, imageCache, new MapDiagnostics());
    }
    TerrainAtlas(Path directory, int imageCache, MapDiagnostics diagnostics) {
        if (imageCache < 1) throw new IllegalArgumentException("Image cache must be positive");
        this.directory = directory;
        this.imageCache = imageCache;
        this.diagnostics = java.util.Objects.requireNonNull(diagnostics);
        this.construction = new ConstructionTerrainCache(4096, diagnostics);
    }

    Raster ready(Key key) {
        synchronized (images) { return images.get(key); }
    }

    boolean needsRender(Key key) { return dirty.contains(key) || ready(key) == null; }

    /** Keep the requested full-resolution view resident, evicting offscreen images first. */
    void keepVisible(List<Key> keys) {
        var next = Set.copyOf(keys);
        synchronized (images) {
            if (visible.equals(next)) return;
            visible = next;
            trimImages();
        }
    }

    ConstructionTerrainCache.Summary constructionTerrain(int x, int z) throws IOException {
        var surface = observation(x, z);
        return surface == null ? null : construction.summary(surface);
    }

    Observation known(int x, int z) {
        synchronized (observed) { return observed.getOrDefault(ChunkPos.toLong(x, z), Optional.empty()).orElse(null); }
    }

    /** Worker-only index of persisted coordinates. File contents and the atlas I/O monitor are not needed. */
    List<ChunkPos> knownChunks(int limit) throws IOException {
        if (limit < 1 || limit > MapBatch.CHUNK_LIMIT) throw new IllegalArgumentException("Invalid chunk index limit");
        Set<ChunkPos> chunks = new HashSet<>();
        scanCoordinates(directory.resolve("surface"), 1, limit, chunks);
        scanCoordinates(directory.resolve("tiles").resolve("1"), CHUNKS, limit, chunks);
        return chunks.stream().sorted(Comparator.comparingInt((ChunkPos pos) -> pos.z).thenComparingInt(pos -> pos.x)).toList();
    }

    private static void scanCoordinates(Path root, int scale, int limit, Set<ChunkPos> chunks) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var shards = Files.newDirectoryStream(root)) {
            for (Path shard : shards) {
                if (!Files.isDirectory(shard, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var files = Files.newDirectoryStream(shard, "*" + CACHE_SUFFIX)) {
                    for (Path file : files) {
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                        ChunkPos position = coordinate(file.getFileName().toString());
                        if (position == null || !shard.getFileName().toString()
                                .equals((position.x >> 5) + "." + (position.z >> 5))) continue;
                        long minX = (long) position.x * scale, minZ = (long) position.z * scale;
                        if (minX < -WORLD_LIMIT || minZ < -WORLD_LIMIT
                                || minX + scale > WORLD_LIMIT || minZ + scale > WORLD_LIMIT) continue;
                        for (int z = 0; z < scale; z++) {
                            for (int x = 0; x < scale; x++) {
                                var chunk = new ChunkPos((int) minX + x, (int) minZ + z);
                                if (chunks.size() == limit && !chunks.contains(chunk)) {
                                    throw new IOException("Map index exceeds " + limit + " chunks");
                                }
                                chunks.add(chunk);
                            }
                        }
                    }
                }
            }
        }
    }

    private static ChunkPos coordinate(String name) {
        int separator = name.indexOf('.');
        int end = name.length() - CACHE_SUFFIX.length();
        if (separator <= 0 || separator + 1 >= end) return null;
        try {
            return new ChunkPos(Integer.parseInt(name, 0, separator, 10),
                    Integer.parseInt(name, separator + 1, end, 10));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /** Worker-only analysis with a derived result that can outlive the bounded memory cache. */
    Evaluation analyzeLand(int x, int z, BiFunction<Integer, Integer, Tile> seed, int seaLevel,
                           Settings settings, String generatorIdentity) throws IOException {
        java.util.Objects.requireNonNull(generatorIdentity);
        var warm = construction.readyLand(x, z, seaLevel, settings, generatorIdentity);
        if (warm != null) return warm;
        Path path = landPath(x, z);
        ConstructionTerrainCache.Token token;
        Observation surface;
        StoredLand saved;
        synchronized (io) {
            token = construction.begin(x, z);
            surface = observation(x, z);
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                saved = read(path, StoredLand.class, LAND_JSON);
            }
        }

        String fingerprint = surface == null ? generatorIdentity : observationFingerprint(surface);
        Source source = surface == null ? Source.SEED : Source.OBSERVED;
        Evaluation stored = saved != null && saved.format() == LAND_FORMAT && saved.seaLevel() == seaLevel
                && settings.equals(saved.settings()) && fingerprint.equals(saved.fingerprint())
                && usable(saved.evaluation(), source) ? saved.evaluation() : null;
        var result = construction.analyze(token, surface, seed, seaLevel, settings, generatorIdentity, stored);
        if (result == null) return null;
        if (stored != null) {
            return construction.markPersisted(token, result, settings) ? result : null;
        }

        byte[] persisted;
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.SERIALIZE)) {
            persisted = serialize(new StoredLand(LAND_FORMAT, settings, seaLevel, fingerprint, result), LAND_JSON);
        }
        synchronized (io) {
            if (!construction.isCurrent(token, result, settings)) return null;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                replace(path, persisted);
            }
            return construction.markPersisted(token, result, settings) ? result : null;
        }
    }

    private static boolean usable(Evaluation evaluation, Source source) {
        return evaluation != null && evaluation.source() == source && evaluation.profile() != null
                && evaluation.classification() != null && evaluation.reason() != null;
    }

    private static String observationFingerprint(Observation surface) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (var out = new OutputStreamWriter(new DigestOutputStream(OutputStream.nullOutputStream(), digest),
                StandardCharsets.UTF_8)) {
            JSON.toJson(surface, out);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    boolean put(Observation surface) throws IOException {
        surface = surface.withNavigation();
        if (!replaces(observation(surface.x, surface.z), surface)) return false;
        byte[] persisted;
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.SERIALIZE)) {
            persisted = serialize(surface);
        }
        synchronized (io) {
            // A newer surface may have committed while this one was compressed.
            if (!replaces(observation(surface.x, surface.z), surface)) return false;
            // North and north-west samples also shade the tile immediately south/east of an edited chunk.
            for (Key key : affected(surface.x, surface.z)) {
                RenderJob job = rendering.get(key);
                if (job != null) job.stale = true;
                // A stale raster is still a valid display fallback until its replacement is ready.
                synchronized (images) { if (images.containsKey(key)) dirty.add(key); }
                try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                    Files.deleteIfExists(rasterPath(key));
                }
            }
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                Files.deleteIfExists(landPath(surface.x, surface.z));
                replace(surfacePath(surface.x, surface.z), persisted);
            }
            rememberObservation(surface.x, surface.z, surface);
            construction.invalidate(surface.x, surface.z);
            return true;
        }
    }

    private static boolean replaces(Observation old, Observation next) {
        return old == null || (next.tick >= old.tick && (next.live || !old.live || next.tick != old.tick)
                && (!old.tiles.equals(next.tiles) || !old.ground.equals(next.ground)));
    }

    Raster render(Key key, BiFunction<Integer, Integer, Tile> seed) throws IOException {
        RenderJob job = new RenderJob();
        synchronized (io) {
            if (rendering.containsKey(key)) return null;
            Raster cached;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                cached = read(rasterPath(key), Raster.class);
            }
            if (cached != null && cached.format() == RENDER_FORMAT) {
                rememberImage(key, cached);
                dirty.remove(key);
                return cached;
            }
            rendering.put(key, job);
        }
        try {
            // The four-block halo supplies the very same neighbours on both sides of a tile boundary.
            int stride = PIXELS + 4;
            Pixel[] pixels = new Pixel[stride * stride];
            Pixel[] estimates = new Pixel[SAMPLE_MEMO_SIDE * SAMPLE_MEMO_SIDE];
            boolean[] sampled = new boolean[estimates.length];
            boolean complete = true;
            Observation[] chunkMemo = new Observation[CHUNK_MEMO_SIDE * CHUNK_MEMO_SIDE];
            boolean[] lookedUp = new boolean[chunkMemo.length];
            int minX = key.minX() << 4, minZ = key.minZ() << 4;
            for (int z = -4; z < PIXELS; z++) {
                for (int x = -4; x < PIXELS; x++) {
                    int blockX = minX + x;
                    int blockZ = minZ + z;
                    int chunkX = blockX >> 4, chunkZ = blockZ >> 4;
                    if (chunkX < -WORLD_LIMIT || chunkX >= WORLD_LIMIT || chunkZ < -WORLD_LIMIT || chunkZ >= WORLD_LIMIT) continue;
                    int chunk = ((z >> 4) + 1) * CHUNK_MEMO_SIDE + (x >> 4) + 1;
                    if (!lookedUp[chunk]) {
                        chunkMemo[chunk] = observation(chunkX, chunkZ);
                        lookedUp[chunk] = true;
                    }
                    Observation surface = chunkMemo[chunk];
                    if (surface != null) {
                        pixels[(z + 4) * stride + x + 4] = new Pixel(surface.at(blockX, blockZ), true);
                        continue;
                    }
                    int quartX = blockX >> 2, quartZ = blockZ >> 2;
                    int cell = ((z + 4) >> 2) * SAMPLE_MEMO_SIDE + ((x + 4) >> 2);
                    if (!sampled[cell]) {
                        Tile estimate = seed.apply(quartX, quartZ);
                        estimates[cell] = estimate == null ? null : new Pixel(estimate, false);
                        sampled[cell] = true;
                    }
                    Pixel sample = estimates[cell];
                    if (sample == null) complete = false;
                    else pixels[(z + 4) * stride + x + 4] = sample;
                }
            }
            if (!complete) return null;
            Pixel[] summary = new Pixel[SUMMARY_SIDE * SUMMARY_SIDE];
            for (int z = 0; z < SUMMARY_SIDE; z++) {
                for (int x = 0; x < SUMMARY_SIDE; x++) summary[z * SUMMARY_SIDE + x] = pixels[(z * 4 + 6) * stride + x * 4 + 6];
            }
            BufferedImage image;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.RASTER)) {
                image = paint(pixels);
            }
            Raster raster;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.ENCODE)) {
                raster = new Raster(UUID.randomUUID().toString(), summary, encodePng(image), RENDER_FORMAT);
            }
            byte[] persisted;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.SERIALIZE)) {
                persisted = serialize(raster);
            }
            synchronized (io) {
                if (job.stale) return null;
                try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                    replace(rasterPath(key), persisted);
                }
                rememberImage(key, raster);
                dirty.remove(key);
            }
            return raster;
        } finally {
            synchronized (io) { rendering.remove(key, job); }
        }
    }

    static java.util.Set<Key> affected(int chunkX, int chunkZ) {
        return java.util.Set.copyOf(List.of(Key.at(chunkX, chunkZ, 1), Key.at(chunkX + 1, chunkZ, 1),
                Key.at(chunkX, chunkZ + 1, 1), Key.at(chunkX + 1, chunkZ + 1, 1)));
    }

    Observation observation(int x, int z) throws IOException {
        long key = ChunkPos.toLong(x, z);
        synchronized (observed) {
            var cached = observed.get(key);
            if (cached != null) return cached.orElse(null);
        }
        synchronized (io) {
            synchronized (observed) {
                var cached = observed.get(key);
                if (cached != null) return cached.orElse(null);
            }
            Observation result;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.IO)) {
                result = read(surfacePath(x, z), Observation.class);
            }
            rememberObservation(x, z, result);
            return result;
        }
    }

    private void rememberObservation(int x, int z, Observation surface) {
        synchronized (observed) {
            observed.put(ChunkPos.toLong(x, z), Optional.ofNullable(surface));
            if (observed.size() > OBSERVATION_CACHE) observed.remove(observed.keySet().iterator().next());
        }
    }

    private void rememberImage(Key key, Raster image) {
        synchronized (images) {
            images.put(key, image);
            trimImages();
        }
    }

    private void trimImages() {
        int limit = Math.max(imageCache, visible.size());
        var keys = images.keySet().iterator();
        while (images.size() > limit && keys.hasNext()) {
            Key key = keys.next();
            if (!visible.contains(key)) { keys.remove(); dirty.remove(key); }
        }
    }

    private Path surfacePath(int x, int z) {
        return directory.resolve("surface").resolve((x >> 5) + "." + (z >> 5))
                .resolve(x + "." + z + ".json.gz");
    }

    private Path landPath(int x, int z) {
        return directory.resolve("land").resolve((x >> 5) + "." + (z >> 5)).resolve(x + "." + z + CACHE_SUFFIX);
    }

    private Path rasterPath(Key key) {
        return directory.resolve("tiles").resolve(Integer.toString(key.step)).resolve((key.x >> 5) + "." + (key.z >> 5))
                .resolve(key.x + "." + key.z + ".json.gz");
    }

    private static <T> T read(Path path, Class<T> type) throws IOException {
        return read(path, type, JSON);
    }

    private static <T> T read(Path path, Class<T> type, Gson encoding) throws IOException {
        if (!Files.isRegularFile(path)) return null;
        try (var in = new InputStreamReader(new GZIPInputStream(Files.newInputStream(path)), StandardCharsets.UTF_8)) {
            return encoding.fromJson(in, type);
        } catch (IOException | RuntimeException invalidCache) {
            Files.deleteIfExists(path);
            return null;
        }
    }

    static void replace(Path path, byte[] data) throws IOException {
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "livingcity-", ".tmp");
        try {
            Files.write(temp, data);
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unavailable) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static byte[] serialize(Object value) throws IOException {
        return serialize(value, JSON);
    }

    private static byte[] serialize(Object value, Gson encoding) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new OutputStreamWriter(new GZIPOutputStream(bytes), StandardCharsets.UTF_8)) {
            encoding.toJson(value, out);
        }
        return bytes.toByteArray();
    }

    private static BufferedImage paint(Pixel[] pixels) {
        var image = new BufferedImage(PIXELS, PIXELS, BufferedImage.TYPE_INT_ARGB);
        int[] colors = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int stride = PIXELS + 4;
        for (int z = 0; z < PIXELS; z++) {
            for (int x = 0; x < PIXELS; x++) {
                Pixel pixel = pixels[(z + 4) * stride + x + 4];
                if (pixel == null) continue;
                Tile tile = pixel.tile;
                int delta = pixel.observed ? 1 : 4;
                int north = height(pixels, x, z - delta, tile.y());
                int northwest = height(pixels, x - delta, z - delta, tile.y());
                int shade = 18 * (Integer.compare(tile.y(), north) + Integer.compare(tile.y(), northwest));
                if (tile.water() || tile.lava()) shade /= 4;
                int base = color(tile);
                int red = (base >> 16) & 255, green = (base >> 8) & 255, blue = base & 255;
                if (!pixel.observed) {
                    red = (red * 4 + 236) / 5;
                    green = (green * 4 + 238) / 5;
                    blue = (blue * 4 + 228) / 5;
                }
                colors[z * PIXELS + x] = 0xff000000 | (channel(red + shade) << 16)
                        | (channel(green + shade) << 8) | channel(blue + shade);
            }
        }
        return image;
    }

    private static byte[] encodePng(BufferedImage image) throws IOException {
        var png = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(png)) {
            ImageIO.write(image, "png", output);
        }
        return png.toByteArray();
    }

    private static int height(Pixel[] pixels, int x, int z, int fallback) {
        Pixel sample = pixels[(z + 4) * (PIXELS + 4) + x + 4];
        return sample == null ? fallback : sample.tile.y();
    }

    private static int channel(int v) { return Math.max(0, Math.min(255, v)); }

    private static int color(Tile tile) {
        if (tile.lava()) return 0xbd6743;
        if (tile.water()) {
            if (tile.waterDepth() == null) return 0x7fa8bc;
            return tile.waterDepth() <= 5 ? 0x8ac6d9 : tile.waterDepth() <= 10 ? 0x4c91b7 : 0x285a8b;
        }
        if (tile.color() != null && tile.color() != 0) return tile.color();
        String material = tile.material();
        if (material != null) {
            if (material.endsWith("_leaves")) return 0x77966f;
            if (material.startsWith("snow") || material.endsWith("ice")) return 0xdce6e6;
            if (material.endsWith("sand") || material.endsWith("sandstone")) return 0xdecca1;
            if (material.contains("stone") || material.equals("gravel") || material.equals("deepslate")) return 0xb8b5a7;
            if (material.endsWith("planks") || material.endsWith("_log")) return 0xb18d5e;
            if (material.equals("grass_block") || material.equals("moss_block")) return 0xb9ca94;
            if (material.contains("dirt") || material.equals("podzol")) return 0xbcad8a;
        }
        String biome = tile.biome();
        if (biome.contains("snow") || biome.contains("frozen")) return 0xdbe4e5;
        if (biome.contains("forest") || biome.contains("taiga") || biome.contains("jungle")) return 0x98ad8b;
        if (biome.contains("desert") || biome.contains("badlands") || biome.contains("beach")) return 0xdcc99e;
        return 0xc9d3a3;
    }
}
