package com.livingcity.web;

import com.livingcity.LivingCityMod;
import com.livingcity.data.CityData;
import com.livingcity.data.CityMapSnapshot;
import com.livingcity.data.CityRegistry;
import com.livingcity.data.CityRules.MapSettings;
import citysim.LandSuitability;
import citysim.DevelopmentRegion;
import citysim.TerrainWorkQueue;
import citysim.TerrainWorkQueue.Priority;
import citysim.MapBatch;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.HeightLimitView;
import net.minecraft.world.Heightmap;
import net.minecraft.world.gen.chunk.ChunkGenerator;
import net.minecraft.world.gen.chunk.FlatChunkGenerator;
import net.minecraft.world.gen.chunk.NoiseChunkGenerator;
import net.minecraft.world.gen.noise.NoiseConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.livingcity.web.TerrainAtlas.Key;

/** A world-owned producer. The HTTP reader supplies viewport interest and never does world sampling. */
public final class CityMapTerrain {
    private static final Map<MinecraftServer, CityMapTerrain> SERVICES = new ConcurrentHashMap<>();
    private static final int SAMPLE_QUEUE_LIMIT = 1024;
    private static final int SAVE_QUEUE_LIMIT = 256;
    private static final long VIEW_TTL = Duration.ofSeconds(8).toNanos();
    private static final int BORDER_STEP = 1;

    record TileInfo(int x, int z, int step, String version) {}
    record View(List<TileInfo> tiles, int requested, Status status) {}
    record Point(CityMapSnapshot.Tile ground, String source, int step, int connectedWaterCells, LandCell land) {}
    record LandCell(int x, int z, String classification, String reason, String source, String biome, long revision,
                    Double grade, Double roughness, Double localRelief, Double meanY, Double minY, Double maxY,
                    double completeness, double water, double lava, Double cost) {}
    record LandView(List<LandCell> cells, ConstructionTerrainCache.Metrics cache, TerrainWorkQueue.Metrics queue,
                    LandSuitability.Settings thresholds) {}
    record ImportState(boolean active, int scanned, int imported, int skipped, int painted, int paintPending, String stage) {}
    record Status(MapSettings settings, int maxWorkers, float mspt, int busy, boolean deferred,
                  boolean parallelSeed, int visibleReady, int visibleTotal, int borderLeft, ImportState history,
                  BatchStatus batch, Map<MapDiagnostics.Stage, MapDiagnostics.Measurement> profile) {}

    private record Interest(List<Key> keys, long expires) {}
    private record BorderBatch(int radius, List<Key> keys) {}
    private record Generator(ChunkGenerator generator, NoiseConfig noise, HeightLimitView height, int seaLevel) {
        CityMapSnapshot.Tile sample(int quartX, int quartZ) {
            int x = quartX * 4 + 2, z = quartZ * 4 + 2;
            int y = Math.max(height.getBottomY(), generator.getHeight(x, z, Heightmap.Type.WORLD_SURFACE_WG, height, noise) - 1);
            int floor = y > seaLevel ? y : generator.getHeight(x, z, Heightmap.Type.OCEAN_FLOOR_WG, height, noise) - 1;
            boolean water = y <= seaLevel && floor < y;
            String biome = generator.getBiomeSource().getBiome(x >> 2, y >> 2, z >> 2, noise.getMultiNoiseSampler())
                    .getKey().map(key -> key.getValue().getPath()).orElse("unknown");
            var tile = new CityMapSnapshot.Tile(y, biome, water, null, false);
            return water ? tile.withDepth(y - floor) : tile;
        }
    }

    private final ServerWorld world;
    final MapDiagnostics diagnostics = new MapDiagnostics(true);
    private final CityRegistry registry;
    private final TerrainAtlas atlas;
    private final Path regions;
    private final Generator generator;
    private final String generatorIdentity;
    private final boolean parallelSeed;
    private final ExecutorService workers = Executors.newFixedThreadPool(MapSettings.MAX_WORKERS, task -> {
        Thread thread = new Thread(task, "LivingCity terrain worker");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final AtomicInteger busy = new AtomicInteger();
    private final AtomicInteger renderBusy = new AtomicInteger();
    private final Set<Key> rendering = ConcurrentHashMap.newKeySet();
    private final Set<Key> changedTiles = ConcurrentHashMap.newKeySet();
    private record Route(citysim.SeaLanes.Cell from, citysim.SeaLanes.Cell to,boolean land) {}
    private record Navigation(int revision, List<citysim.SeaLanes.Cell> path) {}
    private final AtomicInteger surfaceRevision = new AtomicInteger();
    private final Map<Route, Navigation> seaRoutes = new ConcurrentHashMap<>();
    private final java.util.Queue<Route> toNavigate = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final Map<Long, CityMapSnapshot.Tile> seedCache = new LinkedHashMap<>(128, .75f, true);
    private record Capture(TerrainAtlas.Observation observation, Long revision) {}
    private final LinkedHashMap<Long, Capture> toSave = new LinkedHashMap<>();
    private final Map<Long, Long> dirtyLand = new ConcurrentHashMap<>();
    private final LinkedHashSet<Long> dirtyRequests = new LinkedHashSet<>();
    private final Set<Long> saving = ConcurrentHashMap.newKeySet();
    private long landChangeSequence;
    private record LandRequest(int x, int z, int width, int depth) {}

    // ---- Read-only pipeline diagnostics. Counters and a bounded trace only; no scheduling use. ----
    private static final int TRACE_LIMIT = 1024;
    private record TraceEvent(long tick, long chunk, String kind) {}
    private final ArrayDeque<TraceEvent> trace = new ArrayDeque<>(TRACE_LIMIT);
    private volatile long serverTick;
    private final java.util.concurrent.atomic.AtomicLong diagRequests = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagSkipsGround = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagSkipsDirty = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagAnalyzed = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagSampleUnloaded = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagPrepDropped = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagPrepCompleted = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagSampleSaved = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagLoads = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagUnloads = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagEdits = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagRetries = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong diagUnknownRefresh = new java.util.concurrent.atomic.AtomicLong();
    private static final class WaitNote {
        long requests;
        long lastTick;
        final java.util.LinkedHashMap<Long, Long> recent = new java.util.LinkedHashMap<>();
    }
    private final Map<Integer, WaitNote> waitNotes = new ConcurrentHashMap<>();
    private final Map<Long, long[]> editHeat = new ConcurrentHashMap<>();
    private static final int EDIT_HEAT_LIMIT = 4096;

    private void trace(long chunk, String kind) {
        synchronized (trace) {
            if (trace.size() >= TRACE_LIMIT) trace.removeFirst();
            trace.addLast(new TraceEvent(serverTick, chunk, kind));
        }
    }

    /** Records that core planning sampled a chunk whose terrain answer is still unknown. */
    private void noteTerrainWait(int x, int z) {
        var owner = registry.owner(x, z);
        if (owner == null) return;
        var note = waitNotes.computeIfAbsent(owner.id, ignored -> new WaitNote());
        long key = ChunkPos.toLong(x, z);
        synchronized (note) {
            note.requests++;
            note.lastTick = serverTick;
            if (note.recent.size() > 4096) note.recent.clear();
            note.recent.put(key, serverTick);
        }
    }
    private final TerrainWorkQueue<LandRequest, LandRequest> landWork = new TerrainWorkQueue<>();
    private final java.util.Queue<TerrainWorkQueue.Token<LandRequest, LandRequest>> landCompleted =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile LandSuitability.Settings landSettings;
    private volatile TerrainWorkQueue.Metrics landQueueStats = landWork.metrics();
    private int precomputeCity, precomputeCell;
    private boolean preferLand;
    private int workTick = -1;
    private long sharedDeadline;
    private final LinkedHashSet<Long> toSample = new LinkedHashSet<>();
    private final LinkedHashSet<Long> constructionSamples = new LinkedHashSet<>();
    private final LinkedHashSet<Long> toPrepare = new LinkedHashSet<>();
    private final LinkedHashSet<Key> toPaint = new LinkedHashSet<>();
    private final LinkedHashSet<Key> borderCheck = new LinkedHashSet<>();
    private Set<Key> borderTargets = Set.of();
    private Set<Long> nearby = Set.of();
    private volatile List<ChunkPos> playerChunks = List.of();
    private List<ChunkPos> surveyCenters = List.of();
    private long borderRevision = -1;
    private int borderRadius = -1;
    private final AtomicInteger borderJob = new AtomicInteger();
    private final AtomicReference<BorderBatch> newBorder = new AtomicReference<>();
    private volatile Interest interest = new Interest(List.of(), 0);
    private volatile MapSettings settings;
    private volatile float mspt;
    private volatile boolean deferred;
    private volatile boolean closed;
    private volatile int borderLeft;
    private volatile ImportJob importing;
    private static final int BATCH_CHUNKS = MapBatch.CHUNK_LIMIT;
    private static final long HOLD_FOR = TimeUnit.SECONDS.toNanos(15);
    private static final class BatchJob {
        final String id = java.util.UUID.randomUUID().toString();
        final MapBatch.Preset preset;
        final boolean pauseClock;
        volatile Set<ChunkPos> selected = Set.of();
        volatile MapBatch batch;
        volatile String error;
        volatile boolean cancelled;
        volatile boolean paused;
        boolean planning;
        BatchPlan plan;
        MapBatch.Token pending;
        BatchJob(MapBatch.Preset preset, boolean pauseClock) { this.preset = preset; this.pauseClock = pauseClock; }
    }
    private record BatchPlan(String scope, int x, int z, int width, int depth, int radius,
                             List<ChunkPos> centers, Set<MapBatch.Kind> kinds) {}
    record BatchStatus(String id, String state, MapBatch.Snapshot progress, String error, String preset, boolean pauseClock) {}
    private record BatchCompletion(BatchJob job, MapBatch.Token token, MapBatch.Outcome result) {}
    private final java.util.Queue<BatchCompletion> batchCompleted = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile BatchJob batchJob;
    private volatile BatchStatus batchStatus = new BatchStatus("", "idle", null, null, "NORMAL", false);
    private boolean preferBatch = true;
    private boolean preferVisible = true;

    private CityMapTerrain(MinecraftServer server) {
        world = server.getOverworld();
        registry = CityRegistry.get(server);
        var manager = world.getChunkManager();
        var chunkGenerator = manager.getChunkGenerator();
        parallelSeed = chunkGenerator.getClass() == NoiseChunkGenerator.class || chunkGenerator.getClass() == FlatChunkGenerator.class;
        generator = new Generator(chunkGenerator, manager.getNoiseConfig(),
                HeightLimitView.create(world.getBottomY(), world.getHeight()), world.getSeaLevel());
        generatorIdentity = world.getSeed() + ":" + net.minecraft.world.gen.chunk.ChunkGenerator.CODEC
                .encodeStart(net.minecraft.registry.RegistryOps.of(com.mojang.serialization.JsonOps.INSTANCE, world.getRegistryManager()), chunkGenerator)
                .result().map(Object::toString).orElseGet(() -> chunkGenerator.getClass().getName() + ":" + java.util.UUID.randomUUID());
        Path root = server.getSavePath(WorldSavePath.ROOT);
        atlas = new TerrainAtlas(root.resolve("data/livingcity-map/overworld-v2"), diagnostics);
        regions = root.resolve("region");
        settings = registry.rules().map();
        landSettings = registry.rules().land();
        atlas.construction.configure(landSettings);
    }

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(server -> get(server).tick(server));
        // Loading a chunk is not a change: the persisted terrain evaluation and the prepared
        // ground stand. Only an actual block change (surfaceChanged) invalidates them.
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
            var service = SERVICES.get(world.getServer());
            if (service != null && service.world == world) service.diagLoads.incrementAndGet();
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            var service = SERVICES.get(world.getServer());
            if (service != null && service.world == world) service.diagUnloads.incrementAndGet();
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            LiveCityMap.closeWorld(server);
            var service = SERVICES.remove(server);
            if (service != null) service.close();
        });
    }

    static CityMapTerrain get(MinecraftServer server) {
        return SERVICES.computeIfAbsent(server, CityMapTerrain::new);
    }

    public static void surfaceChanged(ServerWorld world, ChunkPos chunk) {
        var service = SERVICES.get(world.getServer());
        if (service != null && service.world == world && world.getServer().isOnThread()) service.changed(chunk.toLong());
    }

    private static final java.util.concurrent.atomic.AtomicLong PROPERTY_FLIPS = new java.util.concurrent.atomic.AtomicLong();

    /** Counts block-state flips that keep block and fluid unchanged (machines, redstone). */
    public static void surfacePropertyFlip(ServerWorld world) {
        var service = SERVICES.get(world.getServer());
        if (service != null && service.world == world) PROPERTY_FLIPS.incrementAndGet();
    }

    public static Boolean recordedDrySurface(ServerWorld world, int chunkX, int chunkZ) {
        var service = SERVICES.get(world.getServer());
        if (service == null || service.world != world) return null;
        var surface = service.atlas.known(chunkX, chunkZ);
        if (surface == null) return null;
        return surface.tiles().stream().anyMatch(tile -> !tile.water() && !tile.lava()
                && tile.material() != null && !tile.material().endsWith("_leaves") && !tile.material().endsWith("_log"));
    }

    /** Cheap hints only: no disk read, seed computation or chunk loading on the simulation path. */
    public static CityMapSnapshot.Tile cachedSurface(ServerWorld world, int x, int z) {
        var service = SERVICES.get(world.getServer());
        if (service == null || service.world != world) return null;
        var observed = service.atlas.known(x >> 4, z >> 4);
        if (observed != null) return observed.at(x, z);
        var key = Key.at(x >> 4, z >> 4, 1);
        var raster = service.atlas.ready(key);
        var pixel = raster == null ? null : raster.pixel(key, x, z);
        return pixel == null ? service.seed(x >> 2, z >> 2, false) : pixel.tile();
    }

    /** Main-thread query. A cache miss queues bounded work and remains unknown. */
    public static LandSuitability.Evaluation developmentLand(ServerWorld world, int x, int z, Priority priority) {
        if (world != world.getServer().getOverworld()) return null;
        var service = get(world.getServer());
        service.syncLandSettings();
        if (service.dirtyLand.containsKey(ChunkPos.toLong(x, z))) {
            service.requestLand(x, z, priority);
            service.noteTerrainWait(x, z);
            return null;
        }
        var result = service.atlas.construction.ready(x, z);
        if (result == null) {
            service.requestLand(x, z, priority);
            service.noteTerrainWait(x, z);
        } else if (result.classification() == LandSuitability.Classification.UNKNOWN) {
            // A cached UNKNOWN is retryable, not a verdict: schedule a bounded re-analysis.
            service.refreshUnknown(x, z);
            service.noteTerrainWait(x, z);
        }
        return result;
    }

    public static boolean ordinaryPlot(ServerWorld world, int x, int z, int blocksWide, int blocksDeep) {
        int left = Math.floorDiv(x, 16), top = Math.floorDiv(z, 16);
        int width = Math.floorDiv(x + blocksWide - 1, 16) - left + 1;
        int depth = Math.floorDiv(z + blocksDeep - 1, 16) - top + 1;
        for (int dz = 0; dz < depth; dz++) for (int dx = 0; dx < width; dx++) {
            var value = developmentLand(world, left + dx, top + dz, Priority.P0);
            if (value == null || !value.ordinary()) return false;
        }
        if (width == 1 && depth == 1) return true;
        var region = developmentRegion(world, left, top, width, depth, Priority.P0);
        return region != null && region.fits(width, depth);
    }

    public static boolean rejectedPlot(ServerWorld world, int x, int z, int blocksWide, int blocksDeep) {
        var service = get(world.getServer());
        service.syncLandSettings();
        for (int cz = z >> 4; cz <= (z + blocksDeep - 1) >> 4; cz++) {
            for (int cx = x >> 4; cx <= (x + blocksWide - 1) >> 4; cx++) {
                if (service.dirtyLand.containsKey(ChunkPos.toLong(cx, cz))) continue;
                var value = service.atlas.construction.ready(cx, cz);
                if (value != null && value.classification() != LandSuitability.Classification.UNKNOWN && !value.ordinary()) return true;
            }
        }
        return false;
    }

    public static double developmentCost(ServerWorld world, int x, int z) {
        var value = developmentLand(world, x, z, Priority.P1);
        if (value == null || !value.ordinary()) return Double.POSITIVE_INFINITY;
        int minX = Math.floorDiv(x, 8) * 8, minZ = Math.floorDiv(z, 8) * 8;
        var area = developmentRegion(world, minX, minZ, 8, 8);
        var region = area == null ? null : area.regionAt(new DevelopmentRegion.Cell(x, z));
        return value.cost() - (region == null ? 0 : Math.log1p(region.area()) * .25);
    }

    public static DevelopmentRegion developmentRegion(ServerWorld world, int x, int z, int width, int depth) {
        return developmentRegion(world, x, z, width, depth, Priority.P1);
    }

    private static DevelopmentRegion developmentRegion(ServerWorld world, int x, int z, int width, int depth, Priority priority) {
        if (width < 1 || depth < 1 || width > 33 || depth > 33) throw new IllegalArgumentException("Use a bounded region");
        var service = get(world.getServer());
        var result = service.atlas.construction.readyRegion(x, z, width, depth, service.landSettings.maxEdgeDifference());
        if (result == null) {
            var request = new LandRequest(x, z, width, depth);
            service.landWork.offer(request, request, priority);
        }
        return result;
    }

    /** Shares the current tick's available main-thread time with construction. */
    public static long workDeadline(MinecraftServer server, int sliceMs) {
        var service = get(server);
        long now = System.nanoTime();
        if (service.workTick != server.getTicks()) {
            service.workTick = server.getTicks();
            float mspt = server.getTickTime();
            var preset = service.activeBatchPreset();
            int guard = preset == null ? service.settings.guardMs()
                    : preset == MapBatch.Preset.NORMAL ? Math.min(49, service.settings.guardMs()) : 49;
            double available = Float.isFinite(mspt) ? Math.max(0, guard - mspt) : 0;
            int budget = preset == null ? 4 + Math.max(1, service.settings.budgetMs()) : preset.mainBudgetMs(mspt);
            service.sharedDeadline = now + (long) (Math.min(budget, available) * 1_000_000);
        }
        return Math.min(service.sharedDeadline, now + sliceMs * 1_000_000L);
    }

    public static void recordLoadWait(ServerWorld world, long start, int units) {
        var service = SERVICES.get(world.getServer());
        if (service != null && service.world == world) service.diagnostics.finish(MapDiagnostics.Stage.LOAD_WAIT, start, units);
    }

    private void requestLand(int x, int z, Priority priority) {
        if (Math.abs((long) x) >= TerrainAtlas.WORLD_LIMIT || Math.abs((long) z) >= TerrainAtlas.WORLD_LIMIT) return;
        var request = new LandRequest(x, z, 0, 0);
        long packed = ChunkPos.toLong(x, z);
        boolean fresh = !landWork.contains(request);
        landWork.offer(request, request, priority);
        if (fresh) {
            diagRequests.incrementAndGet();
            trace(packed, "request");
        }
        var chunk = world.getChunkManager().getWorldChunk(x, z);
        if (chunk != null && !registry.groundPreparation().isReady(chunk) && toPrepare.size() < SAMPLE_QUEUE_LIMIT) toPrepare.add(packed);
        if (dirtyLand.containsKey(packed) && toSample.size() < SAMPLE_QUEUE_LIMIT) toSample.add(packed);
    }

    private record LandRetry(LandRequest request, Priority priority, long atTick, int attempts) {}
    private final Map<Long, LandRetry> landRetries = new ConcurrentHashMap<>();

    /** Schedules a bounded, deduplicated retry for work whose prerequisites were not ready. */
    private void scheduleLandRetry(long packed, LandRequest request, int delayTicks) {
        var existing = landRetries.get(packed);
        int attempts = existing == null ? 0 : existing.attempts();
        if (attempts >= 5) return; // bounded; planning demand can still re-offer later
        if (existing == null && landRetries.size() >= 2048) return;
        landRetries.put(packed, new LandRetry(request, Priority.P1, serverTick + delayTicks, attempts + 1));
        diagRetries.incrementAndGet();
        trace(packed, "retry-scheduled");
    }

    private record UnknownRefresh(long atTick, int attempts) {}
    private final Map<Long, UnknownRefresh> unknownRefreshes = new ConcurrentHashMap<>();
    private static final int UNKNOWN_REFRESH_LIMIT = 5;

    /** Bounded, backoff re-analysis for chunks cached as UNKNOWN (never a permanent verdict). */
    private void refreshUnknown(int x, int z) {
        long key = ChunkPos.toLong(x, z);
        var current = unknownRefreshes.get(key);
        int attempts = current == null ? 0 : current.attempts();
        if (attempts >= UNKNOWN_REFRESH_LIMIT) return;
        if (current != null && serverTick < current.atTick()) return;
        if (current == null && unknownRefreshes.size() >= 2048) return;
        unknownRefreshes.put(key, new UnknownRefresh(serverTick + 100, attempts + 1));
        atlas.construction.invalidate(x, z);
        requestLand(x, z, Priority.P0);
        diagUnknownRefresh.incrementAndGet();
        trace(key, "unknown-refresh");
    }

    /** Re-offers due retries; bounded per tick, inside the same TPS-guarded region as dispatch. */
    private void sweepLandRetries(long deadline) {
        if (landRetries.isEmpty()) return;
        int checked = 0;
        var iterator = landRetries.entrySet().iterator();
        while (iterator.hasNext() && checked < 32 && System.nanoTime() < deadline) {
            var entry = iterator.next();
            checked++;
            if (serverTick < entry.getValue().atTick()) continue;
            iterator.remove();
            var retry = entry.getValue();
            if (!landWork.contains(retry.request())) {
                landWork.offer(retry.request(), retry.request(), retry.priority());
                trace(entry.getKey(), "retry-reoffer");
            }
        }
    }

    private void syncLandSettings() {
        var thresholds = registry.rules().land();
        if (!thresholds.equals(landSettings)) {
            landSettings = thresholds;
            atlas.construction.configure(thresholds);
        }
    }

    private void refillDirty() {
        for (int i = 0; i < 8 && !dirtyRequests.isEmpty(); i++) {
            long key = first(dirtyRequests);
            if (!dirtyLand.containsKey(key)) continue;
            dirtyRequests.add(key);
            if (toSample.size() < SAMPLE_QUEUE_LIMIT) toSample.add(key);
        }
    }

    private void precomputeLand() {
        var cities = List.copyOf(registry.cities());
        if (cities.isEmpty()) return;
        var city = cities.get(Math.floorMod(precomputeCity++, cities.size()));
        if (!city.isFounded()) return;
        var hall = city.townHallPos();
        // Fixed local windows are shared by every consumer and do not grow with city age.
        int radius = Math.min(8, settings.border());
        int side = radius * 2 + 1;
        for (int n = 0; n < 4; n++) {
            int cell = Math.floorMod(precomputeCell++, side * side);
            int x = (hall.getX() >> 4) - radius + cell % side;
            int z = (hall.getZ() >> 4) - radius + cell / side;
            if (atlas.construction.ready(x, z) == null) requestLand(x, z, Priority.P2);
        }
    }

    private boolean dispatchLand(long deadline) {
        if (System.nanoTime() >= deadline) return false;
        var preset = activeBatchPreset();
        int guard = preset == null || preset == MapBatch.Preset.NORMAL ? settings.guardMs() : 49;
        var task = landWork.poll(mspt, guard, busy.get(), settings.workers(),
                preset == null ? 1 : preset.backgroundLimit(settings.workers()));
        if (task == null) return false;
        diagnostics.finish(MapDiagnostics.Stage.QUEUE, landWork.queuedAt(task));
        var request = task.value();
        var thresholds = landSettings;
        long packed = ChunkPos.toLong(request.x(), request.z());
        trace(packed, "dispatch");
        boolean dirty = dirtyLand.containsKey(packed);
        var loaded = request.width() == 0 ? world.getChunkManager().getWorldChunk(request.x(), request.z()) : null;
        // Live preparation is only needed for the first capture of a chunk: once a persisted
        // observation carrying ground exists, analysis proceeds without waiting for the bounded
        // in-memory preparation, which may be evicted at any time.
        boolean groundDeferred = false;
        if (request.width() == 0 && !dirty && loaded != null && !registry.groundPreparation().isReady(loaded)) {
            var known = atlas.known(request.x(), request.z());
            groundDeferred = known == null || known.ground().isEmpty();
        }
        final boolean awaitingGround = groundDeferred;
        if (request.width() == 0 && (awaitingGround || dirty)) {
            if (awaitingGround) {
                diagSkipsGround.incrementAndGet();
                trace(packed, "skip-ground");
                scheduleLandRetry(packed, request, 40);
            } else {
                diagSkipsDirty.incrementAndGet();
                trace(packed, "skip-dirty");
                scheduleLandRetry(packed, request, 100);
            }
            landWork.complete(task);
            return false;
        }
        var token = request.width() == 0 ? atlas.construction.begin(request.x(), request.z()) : null;
        if (request.width() == 0 && !parallelSeed && atlas.known(request.x(), request.z()) == null) {
            for (int z = 0; z < 4 && System.nanoTime() < deadline; z++) {
                for (int x = 0; x < 4 && System.nanoTime() < deadline; x++) seed(request.x() * 4 + x, request.z() * 4 + z, true);
            }
        }
        submit(() -> {
            try {
                if (request.width() > 0) {
                    atlas.construction.regions(request.x(), request.z(), request.width(), request.depth(), thresholds.maxEdgeDifference());
                } else if (!awaitingGround && !dirtyLand.containsKey(ChunkPos.toLong(request.x(), request.z()))) {
                    diagAnalyzed.incrementAndGet();
                    trace(packed, "analyze");
                    var observed = atlas.observation(request.x(), request.z());
                    atlas.construction.analyze(token, observed,
                            (x, z) -> seed(x, z, parallelSeed), generator.seaLevel(), thresholds);
                    trace(packed, "analyzed");
                }
            } finally { landCompleted.add(task); }
        });
        return true;
    }

    private LandCell landCell(int x, int z) {
        var value = atlas.construction.ready(x, z);
        if (value == null) return new LandCell(x, z, "UNKNOWN", "INSUFFICIENT_COVERAGE", "UNKNOWN", "unknown", 0,
                null, null, null, null, null, null, 0, 0, 0, null);
        var p = value.profile();
        return new LandCell(x, z, value.classification().name(), value.reason().name(), value.source().name(),
                value.biome(), value.revision(), finite(p.grade()), finite(p.roughness()), finite(p.localRelief()),
                finite(p.meanDryHeight()), finite(p.minDryHeight()), finite(p.maxDryHeight()),
                p.validSamples() / 256.0, p.waterSamples() / 256.0, p.lavaSamples() / 256.0, finite(value.cost()));
    }

    private static Double finite(double value) { return Double.isFinite(value) ? value : null; }

    /** Read-only debug view. Turning it on never schedules analysis. */
    LandView landView(int x, int z, int width, int depth) {
        if (width < 1 || depth < 1 || width > 64 || depth > 64) throw new IllegalArgumentException("Land view exceeds 64 chunks");
        var cells = new ArrayList<LandCell>();
        for (int dz = 0; dz < depth; dz++) for (int dx = 0; dx < width; dx++) cells.add(landCell(x + dx, z + dz));
        return new LandView(cells, atlas.construction.metrics(), landQueueStats, landSettings);
    }

    List<DevelopmentRegion.Region> cachedRegions(int x, int z, int width, int depth) {
        var result = new ArrayList<DevelopmentRegion.Region>();
        for (int cz = Math.floorDiv(z, 8) * 8; cz < z + depth; cz += 8) {
            for (int cx = Math.floorDiv(x, 8) * 8; cx < x + width; cx += 8) {
                var area = atlas.construction.readyRegion(cx, cz, 8, 8, landSettings.maxEdgeDifference());
                if (area != null) result.addAll(area.regions());
            }
        }
        return List.copyOf(result);
    }

    /** Capture the service on the server thread. The returned work reads immutable map
     * records and the same background-safe vanilla generator used by the map renderer. */
    public static java.util.concurrent.Callable<List<Long>> constructionPreflight(ServerWorld world, List<Long> candidates, boolean shore) {
        var snapshot = List.copyOf(candidates);
        if (world != world.getServer().getOverworld()) return () -> snapshot;
        var service = get(world.getServer());
        service.syncLandSettings();
        var awaiting = new java.util.HashSet<Long>();
        for (long key : candidates) {
            var chunk = world.getChunkManager().getWorldChunk(CityData.xOf(key), CityData.zOf(key));
            if (chunk != null && !service.registry.groundPreparation().isReady(chunk)) awaiting.add(key);
        }
        return () -> rankConstruction(service.atlas, snapshot, shore,
                (x, z) -> service.seed(x, z, service.parallelSeed), service.generator.seaLevel(), service.landSettings,
                key -> awaiting.contains(key) || service.dirtyLand.containsKey(ChunkPos.toLong(CityData.xOf(key), CityData.zOf(key))));
    }

    private record ConstructionScore(int surface, double slope) {}

    static List<Long> rankConstruction(TerrainAtlas atlas, List<Long> candidates, boolean shore,
                                       java.util.function.BiFunction<Integer, Integer, CityMapSnapshot.Tile> seed)
            throws InterruptedException {
        return rankConstruction(atlas, candidates, shore, seed, 63, LandSuitability.Settings.defaults(), key -> false);
    }

    static List<Long> rankConstruction(TerrainAtlas atlas, List<Long> candidates, boolean shore,
                                       java.util.function.BiFunction<Integer, Integer, CityMapSnapshot.Tile> seed,
                                       int seaLevel, LandSuitability.Settings thresholds,
                                       java.util.function.LongPredicate unavailable) throws InterruptedException {
        var scores = new LinkedHashMap<Long, ConstructionScore>();
        for (long key : candidates) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            int x = CityData.xOf(key), z = CityData.zOf(key);
            int surface = 0;
            double slope = 0.5;
            if (unavailable.test(key)) {
                scores.put(key, new ConstructionScore(0, slope));
                continue;
            }
            try {
                var observed = atlas.constructionTerrain(x, z);
                if (!shore) {
                    var token = atlas.construction.begin(x, z);
                    var evaluation = atlas.construction.analyze(token, atlas.observation(x, z), seed, seaLevel, thresholds);
                    if (evaluation != null && evaluation.classification() != LandSuitability.Classification.UNKNOWN
                            && !evaluation.ordinary()) continue;
                    if (evaluation != null && evaluation.ordinary()) slope = evaluation.cost();
                }
                if (observed != null) {
                    surface = !observed.dry() ? 100 : shore && observed.water() ? -20 : -5;
                    if (shore) slope = observed.slopeCost();
                } else {
                    var tile = seed.apply(x * 4 + 2, z * 4 + 2);
                    if (tile != null) surface = tile.lava() ? 100 : tile.water() ? 20 : 0;
                }
                if (shore && surface < 100) {
                    for (int[] off : new int[][]{{-6,0},{6,0},{0,-6},{0,6}}) {
                        var tile = seed.apply(x * 4 + 2 + off[0], z * 4 + 2 + off[1]);
                        if (tile != null && tile.water()) { surface -= 10; break; }
                    }
                }
            } catch (IOException unreadable) { /* Unknown terrain remains a field-survey candidate. */ }
            scores.put(key, new ConstructionScore(surface, slope));
        }
        var order = Comparator.comparingInt(ConstructionScore::surface).thenComparingDouble(ConstructionScore::slope);
        return candidates.stream().filter(scores::containsKey).sorted(Comparator.comparing(scores::get, order)).toList();
    }

    public static void observeConstruction(ServerWorld world, List<Long> chunks) {
        if (world != world.getServer().getOverworld()) return;
        var service = get(world.getServer());
        for (long key : chunks) if (service.constructionSamples.size() < SAMPLE_QUEUE_LIMIT) {
            long packed = ChunkPos.toLong(CityData.xOf(key), CityData.zOf(key));
            service.constructionSamples.add(packed); service.toSample.add(packed);
        }
        // These chunks have a short ticket lease; capture them before the periodic
        // player-neighborhood refresh can consume the available map budget.
        var other = List.copyOf(service.toSample);
        service.toSample.clear(); service.toSample.addAll(service.constructionSamples);
        for (long key : other) if (service.toSample.size() < SAMPLE_QUEUE_LIMIT) service.toSample.add(key);
    }

    public static boolean constructionCaptured(ServerWorld world, Set<Long> chunks) {
        if (world != world.getServer().getOverworld()) return true;
        var service = get(world.getServer());
        return chunks.stream().noneMatch(key -> service.constructionSamples.contains(ChunkPos.toLong(CityData.xOf(key), CityData.zOf(key))));
    }

    public static List<citysim.SeaLanes.Cell> seaRoute(ServerWorld world, citysim.SeaLanes.Cell from, citysim.SeaLanes.Cell to) {
        return transportRoute(world,from,to,false);
    }
    public static List<citysim.SeaLanes.Cell> landRoute(ServerWorld world, citysim.SeaLanes.Cell from, citysim.SeaLanes.Cell to) {
        return transportRoute(world,from,to,true);
    }
    private static List<citysim.SeaLanes.Cell> transportRoute(ServerWorld world, citysim.SeaLanes.Cell from, citysim.SeaLanes.Cell to,boolean land) {
        var service = get(world.getServer());
        var key = new Route(from, to,land);
        var cached = service.seaRoutes.get(key);
        int revision = service.surfaceRevision.get();
        if (cached != null && cached.revision() == revision) return cached.path();
        if (service.toNavigate.size() >= 32) return null;
        if (world.getServer().isOnThread()) {
            for (int z = (Math.min(from.z(), to.z()) >> 2) - 1; z <= (Math.max(from.z(), to.z()) >> 2) + 1; z++) {
                for (int x = (Math.min(from.x(), to.x()) >> 2) - 1; x <= (Math.max(from.x(), to.x()) >> 2) + 1; x++) {
                    if (service.toSample.size() < SAMPLE_QUEUE_LIMIT && world.getChunkManager().getWorldChunk(x, z) != null) {
                        service.toSample.add(ChunkPos.toLong(x, z));
                    }
                }
            }
        }
        if (service.seaRoutes.size() > 512) service.seaRoutes.clear();
        service.seaRoutes.put(key, new Navigation(revision, null));
        service.toNavigate.add(key);
        return null;
    }

    private void changed(long chunk) {
        diagEdits.incrementAndGet();
        var heat = editHeat.get(chunk);
        if (heat == null) {
            if (editHeat.size() < EDIT_HEAT_LIMIT) {
                heat = new long[]{0, 0};
                editHeat.put(chunk, heat);
            }
        }
        if (heat != null) {
            synchronized (heat) {
                heat[0]++;
                heat[1] = serverTick;
            }
        }
        registry.groundPreparation().invalidate(chunk);
        // Invalidate even when the bounded observation queue is already full.
        if (!dirtyLand.containsKey(chunk)) atlas.construction.invalidate(ChunkPos.getPackedX(chunk), ChunkPos.getPackedZ(chunk));
        if (dirtyLand.size() < SAMPLE_QUEUE_LIMIT || dirtyLand.containsKey(chunk)) {
            dirtyLand.put(chunk, ++landChangeSequence);
            dirtyRequests.add(chunk);
            if (toSample.size() < SAMPLE_QUEUE_LIMIT) toSample.add(chunk);
        }
    }

    void configure(MapSettings next) {
        if (settings.radius() != next.radius()) surveyCenters = List.of();
        settings = next;
    }

    View view(int x, int z, int width, int height, int step) {
        var tiles = new ArrayList<Key>();
        for (int dz = 0; dz < height; dz++) {
            for (int dx = 0; dx < width; dx++) {
                var key = new Key(x + dx, z + dz, step);
                if (!key.insideWorld()) continue;
                tiles.add(key);
            }
        }
        double cx = (x + width / 2.0) * TerrainAtlas.CHUNKS, cz = (z + height / 2.0) * TerrainAtlas.CHUNKS;
        Comparator<Key> near = Comparator.comparingDouble(key -> Math.abs(key.minX() + key.span() / 2.0 - cx)
                + Math.abs(key.minZ() + key.span() / 2.0 - cz));
        tiles.sort(near);
        var requested = List.copyOf(tiles);
        atlas.keepVisible(requested);
        interest = new Interest(List.copyOf(requested), System.nanoTime() + VIEW_TTL);
        var ready = new ArrayList<TileInfo>();
        int fine = 0;
        for (Key key : requested) {
            var raster = atlas.ready(key);
            if (raster != null) {
                ready.add(new TileInfo(key.x(), key.z(), key.step(), raster.version()));
                if (key.step() == step) fine++;
            }
        }
        return new View(ready, tiles.size(), status(fine, tiles.size()));
    }

    byte[] png(Key key, String revision) {
        var raster = atlas.ready(key);
        return raster == null || !raster.version().equals(revision) ? null : raster.png();
    }

    Point point(int x, int z, int step) throws IOException {
        var exact = atlas.observation(x >> 4, z >> 4);
        if (exact != null) {
            boolean nearbySource = playerChunks.stream().anyMatch(center ->
                    Math.abs(center.x - (x >> 4)) <= settings.radius() && Math.abs(center.z - (z >> 4)) <= settings.radius());
            return new Point(exact.at(x, z), exact.live() && nearbySource ? "live" : "saved", 1, exact.waterAreaAt(x, z), landCell(x >> 4, z >> 4));
        }
        for (int layer = 1; layer <= Math.min(TerrainAtlas.MAX_STEP, step * 2); layer *= 2) {
            Key key = Key.at(x >> 4, z >> 4, layer);
            var raster = atlas.ready(key);
            var pixel = raster == null ? null : raster.pixel(key, x, z);
            if (pixel != null) return new Point(pixel.tile(), pixel.observed() ? "saved" : "seed", layer, 0, landCell(x >> 4, z >> 4));
        }
        return null;
    }

    Status status(int fine, int total) {
        var job = importing;
        return new Status(settings, MapSettings.MAX_WORKERS, mspt, busy.get(), deferred, parallelSeed,
                fine, total, borderLeft, job == null ? new ImportState(false, 0, 0, 0, 0, 0, "idle") : job.status(),
                batchStatus, diagnostics.snapshot());
    }

    /**
     * Server-thread read-only snapshot of the land sampling pipeline: queue sizes, the preparation
     * cursor, reset counters and a bounded event trace. No scheduling or planning behaviour is touched.
     */
    Map<String, Object> prepDiag(int watchX, int watchZ, boolean watch) {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("tick", serverTick);
        payload.put("toPrepare", toPrepare.size());
        payload.put("toPrepareHead", toPrepare.isEmpty() ? null
                : List.of(CityData.xOf(toPrepare.iterator().next()), CityData.zOf(toPrepare.iterator().next())));
        payload.put("toSample", toSample.size());
        payload.put("dirtyLand", dirtyLand.size());
        payload.put("landQueue", landQueueStats);
        var counters = new java.util.LinkedHashMap<String, Object>();
        counters.put("requests", diagRequests.get());
        counters.put("skipsGround", diagSkipsGround.get());
        counters.put("skipsDirty", diagSkipsDirty.get());
        counters.put("analyzed", diagAnalyzed.get());
        counters.put("sampleUnloaded", diagSampleUnloaded.get());
        counters.put("sampleSaved", diagSampleSaved.get());
        counters.put("prepDropped", diagPrepDropped.get());
        counters.put("prepCompleted", diagPrepCompleted.get());
        counters.put("loads", diagLoads.get());
        counters.put("unloads", diagUnloads.get());
        counters.put("edits", diagEdits.get());
        counters.put("retries", diagRetries.get());
        counters.put("unknownRefresh", diagUnknownRefresh.get());
        counters.put("propertyFlips", PROPERTY_FLIPS.get());
        payload.put("counters", counters);
        payload.put("prepare", registry.groundPreparation().diag());
        var cities = new ArrayList<Map<String, Object>>();
        for (var entry : waitNotes.entrySet()) {
            var note = entry.getValue();
            cities.add(Map.of("city", entry.getKey(), "requests", note.requests,
                    "recentChunks", note.recent.size(), "lastTick", note.lastTick));
        }
        payload.put("cities", cities);
        if (watch) {
            long key = ChunkPos.toLong(watchX, watchZ);
            var w = new java.util.LinkedHashMap<String, Object>();
            w.put("chunk", List.of(watchX, watchZ));
            w.put("inPrepare", toPrepare.contains(key));
            w.put("inSample", toSample.contains(key));
            w.put("queuedWork", landWork.contains(new LandRequest(watchX, watchZ, 0, 0)));
            w.put("dirtyRevision", dirtyLand.get(key));
            w.put("saving", saving.contains(key));
            var heat = editHeat.get(key);
            w.put("editCount", heat == null ? 0 : heat[0]);
            var evaluation = atlas.construction.ready(watchX, watchZ);
            w.put("known", atlas.known(watchX, watchZ) != null);
            w.put("evaluation", evaluation == null ? null : Map.of(
                    "classification", evaluation.classification().name(),
                    "reason", evaluation.reason().name(),
                    "source", evaluation.source().name(),
                    "revision", evaluation.revision()));
            var events = new ArrayList<Map<String, Object>>();
            synchronized (trace) {
                for (var event : trace) {
                    if (event.chunk() == key) events.add(Map.of("tick", event.tick(), "kind", event.kind()));
                }
            }
            w.put("trace", events);
            payload.put("watch", w);
        }
        var recent = new ArrayList<Map<String, Object>>();
        synchronized (trace) {
            int skip = Math.max(0, trace.size() - 48);
            int i = 0;
            for (var event : trace) {
                if (i++ < skip) continue;
                recent.add(Map.of("tick", event.tick(),
                        "chunk", List.of(CityData.xOf(event.chunk()), CityData.zOf(event.chunk())),
                        "kind", event.kind()));
            }
        }
        payload.put("recent", recent);
        var hot = new ArrayList<Map.Entry<Long, long[]>>(editHeat.entrySet());
        hot.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        var heatTop = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < hot.size() && i < 8; i++) {
            var entry = hot.get(i);
            heatTop.add(Map.of("chunk", List.of(CityData.xOf(entry.getKey()), CityData.zOf(entry.getKey())),
                    "edits", entry.getValue()[0], "lastTick", entry.getValue()[1]));
        }
        payload.put("editHeat", heatTop);
        return payload;
    }

    // ---- Debug & Testing Toolkit T3: read-only test state with stable codes. ----

    /** Machine-readable planning result code mapped from the planner's Chinese reason text. */
    private static Map<String, Object> planningState(com.livingcity.data.CityGridPlanning.Status status) {
        var m = new java.util.LinkedHashMap<String, Object>();
        String resultCode = switch (status.result()) {
            case "规划成功" -> "SUBMITTED";
            case "未运行" -> "NOT_RUN";
            default -> "NOT_SUBMITTED";
        };
        m.put("result", resultCode);
        m.put("reason", reasonCode(status.reason()));
        m.put("zh", status.result() + " · " + status.reason());
        return m;
    }

    private static String reasonCode(String reason) {
        if (reason == null || reason.isEmpty()) return "NONE";
        if (reason.contains("等待候选区块地形缓存")) return "WAITING_TERRAIN";
        if (reason.contains("计算预算")) return "BUDGET_EXHAUSTED";
        if (reason.contains("领地已达上限")) return "TERRITORY_CAP";
        if (reason.contains("其他城市领地")) return "OTHER_CITY_TERRITORY";
        if (reason.contains("国家保留区")) return "NATIONAL_RESERVE";
        if (reason.contains("已有足够待整备街区")) return "ENOUGH_BLOCKS";
        if (reason.contains("当前没有新增土地需求")) return "NO_DEMAND";
        if (reason.contains("既有街区可承接空间需求")) return "EXISTING_CAPACITY";
        if (reason.contains("没有空闲地块")) return "NO_FREE_LOT";
        if (reason.contains("备选土地")) return "ALTERNATIVE_LAND";
        if (reason.contains("重叠") || reason.contains("侵入")) return "OVERLAP";
        if (reason.contains("同向路段")) return "DUPLICATE_DIRECTION";
        if (reason.contains("世界边界")) return "WORLD_BORDER";
        if (reason.contains("地形禁止普通开发")) return "TERRAIN_REJECTED";
        if (reason.contains("水域") || reason.contains("岩浆")) return "WATER_OR_LAVA";
        if (reason.contains("纵坡") || reason.contains("高差") || reason.contains("高程")) return "GRADE_REJECTED";
        if (reason.contains("不连续")) return "EDGE_DISCONTINUITY";
        if (reason.contains("共享道路已经变更")) return "SHARED_ROAD_CHANGED";
        if (reason.contains("地形整备")) return "GRADING_CONFLICT";
        if (reason.contains("市政厅")) return "HALL_ISSUE";
        if (reason.contains("尚未实现")) return "STYLE_UNSUPPORTED";
        return "OTHER";
    }

    /** Machine-readable construction/delivery state mapped from its Chinese description. */
    private static Map<String, Object> constructionState(String zh, int projects) {
        var m = new java.util.LinkedHashMap<String, Object>();
        String code;
        if (zh.contains("核心回合等待选址")) code = "AWAITING_SITE";
        else if (zh.contains("等待空间需求")) code = "WAITING_SPACE_DEMAND";
        else if (zh.contains("等待建设需求")) code = "WAITING_DEMAND";
        else if (zh.contains("建筑已落成")) code = "BUILDINGS_COMPLETE";
        else if (zh.contains("没有合法临街地块")) code = "BLOCKED_NO_FRONTAGE";
        else if (zh.contains("等待道路围合")) code = "AWAITING_ROADS";
        else if (zh.contains("受阻")) code = "BLOCKED";
        else if (zh.contains("施工") || zh.contains("铺设") || zh.contains("整备")) code = "CONSTRUCTING";
        else code = "OTHER";
        m.put("state", code);
        m.put("projects", projects);
        m.put("zh", zh);
        return m;
    }

    /**
     * Server-thread read-only test state for automated verification: stable English codes plus the
     * Chinese display text. Assembles existing getters only; no simulation logic runs here.
     */
    Map<String, Object> testState() {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("protocol", 1);
        payload.put("world", world.getServer().getSaveProperties().getLevelName());
        payload.put("tick", serverTick);
        var clock = CityData.get(world.getServer()).clock();
        var clockMap = new java.util.LinkedHashMap<String, Object>();
        clockMap.put("speed", clock.speed());
        clockMap.put("effective", clock.running() ? clock.effectiveSpeed() : 0);
        clockMap.put("running", clock.running());
        clockMap.put("stepsRemaining", clock.stepsRemaining());
        payload.put("clock", clockMap);
        var rules = registry.rules();
        var rulesMap = new java.util.LinkedHashMap<String, Object>();
        rulesMap.put("territory", rules.territory());
        rulesMap.put("unlimited", rules.unlimited());
        rulesMap.put("construction", rules.construction());
        rulesMap.put("entities", rules.entities());
        payload.put("rules", rulesMap);
        var terrain = new java.util.LinkedHashMap<String, Object>();
        terrain.put("toPrepare", toPrepare.size());
        terrain.put("toSample", toSample.size());
        terrain.put("dirty", dirtyLand.size());
        terrain.put("queue", landQueueStats);
        var counters = new java.util.LinkedHashMap<String, Object>();
        counters.put("edits", diagEdits.get());
        counters.put("propertyFlips", PROPERTY_FLIPS.get());
        counters.put("requests", diagRequests.get());
        counters.put("analyzed", diagAnalyzed.get());
        counters.put("skipsGround", diagSkipsGround.get());
        counters.put("sampleUnloaded", diagSampleUnloaded.get());
        counters.put("retries", diagRetries.get());
        counters.put("unknownRefresh", diagUnknownRefresh.get());
        terrain.put("counters", counters);
        // Phase 4 audit: age/priority/load/city breakdown of every incomplete land task.
        var audit = landWork.audit();
        var buckets = new java.util.LinkedHashMap<String, Object>();
        int[] ages = new int[5]; // <1s, <10s, <60s, <10m, >=10m
        var perPriority = new java.util.LinkedHashMap<String, Object>();
        int flight = 0;
        for (var entry : audit) {
            if (entry.inFlight()) { flight++; continue; }
            long sec = entry.ageNanos() / 1_000_000_000L;
            ages[sec < 1 ? 0 : sec < 10 ? 1 : sec < 60 ? 2 : sec < 600 ? 3 : 4]++;
            var p = perPriority.computeIfAbsent(entry.priority().name(), k -> new int[2]);
            ((int[]) p)[0]++;
        }
        var ageHistogram = new java.util.LinkedHashMap<String, Object>();
        ageHistogram.put("<1s", ages[0]);
        ageHistogram.put("<10s", ages[1]);
        ageHistogram.put("<60s", ages[2]);
        ageHistogram.put("<10m", ages[3]);
        ageHistogram.put(">=10m", ages[4]);
        buckets.put("queuedAges", ageHistogram);
        buckets.put("perPriority", perPriority);
        buckets.put("inFlight", flight);
        buckets.put("background", landWork.background());
        buckets.put("coalescedTotal", landWork.metrics().coalesced());
        var oldestList = new java.util.ArrayList<Map<String, Object>>();
        var sorted = new java.util.ArrayList<>(audit);
        sorted.sort((a, b) -> Long.compare(b.ageNanos(), a.ageNanos()));
        for (int i = 0; i < sorted.size() && i < 8; i++) {
            var entry = sorted.get(i);
            var req = entry.key();
            var owner = registry.owner(req.x(), req.z());
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("chunk", List.of(req.x(), req.z()));
            m.put("priority", entry.priority().name());
            m.put("ageSec", entry.ageNanos() / 1_000_000_000L);
            m.put("inFlight", entry.inFlight());
            m.put("city", owner == null ? 0 : owner.id);
            m.put("loaded", world.getChunkManager().getWorldChunk(req.x(), req.z()) != null);
            oldestList.add(m);
        }
        buckets.put("oldest", oldestList);
        terrain.put("audit", buckets);
        payload.put("terrain", terrain);
        var vanilla = new java.util.HashMap<Integer, Integer>();
        for (var entity : world.iterateEntities()) {
            if (entity instanceof net.minecraft.entity.passive.VillagerEntity && entity.isAlive()) {
                var owner = registry.owner(entity.getBlockPos());
                if (owner != null) vanilla.merge(owner.id, 1, Integer::sum);
            }
        }
        var grid = registry.gridPlanning();
        var cities = new ArrayList<Map<String, Object>>();
        for (var city : registry.cities()) {
            if (!city.isFounded()) continue;
            var ledger = city.harness().city;
            var status = grid.status(city.id);
            var c = new java.util.LinkedHashMap<String, Object>();
            c.put("id", city.id);
            c.put("townHall", city.townHallPos().toShortString());
            c.put("population", ledger.population);
            c.put("beds", ledger.totalBeds());
            c.put("availableWorkers", ledger.workforce());
            c.put("vanillaVillagers", vanilla.getOrDefault(city.id, 0));
            c.put("citizenEntities", city.citizenEntityCount());
            c.put("pendingMaterialization", Math.max(0, ledger.materializationPool.size() - city.citizenEntityCount()));
            c.put("roads", status.roads());
            c.put("blocks", status.blocks());
            c.put("territory", city.land.chunkCount());
            c.put("reservedTerritory", reservedTerritory(city, grid));
            c.put("mayExpand", rules.mayExpand(city.land.chunkCount()));
            c.put("food", (long) ledger.foodPoints);
            c.put("timber", (long) ledger.timber);
            c.put("stone", (long) ledger.stone);
            c.put("planning", planningState(status));
            c.put("construction", constructionState(registry.deliveryCycle().status(city),
                    ledger.constructionProjects().size()));
            c.put("lastProgressTick", grid.lastAcceptedTick(city.id));
            c.put("development", registry.developmentStatus(city.id));
            cities.add(c);
        }
        payload.put("cities", cities);
        return payload;
    }

    /** Territory chunks not yet covered by any committed block ring (reserved-but-unbuilt land). */
    private int reservedTerritory(CityData city, com.livingcity.data.CityGridPlanning grid) {
        var chunks = city.land.chunkSnapshot();
        if (chunks.isEmpty()) return 0;
        var covered = new java.util.HashSet<Long>();
        for (var ring : grid.blockRingBounds(city.id)) {
            for (int cz = ring.z() >> 4; cz <= ring.maxZ() >> 4; cz++) {
                for (int cx = ring.x() >> 4; cx <= ring.maxX() >> 4; cx++) covered.add(CityData.xzKey(cx, cz));
            }
        }
        int reserved = 0;
        for (long key : chunks) if (!covered.contains(key)) reserved++;
        return reserved;
    }

    BatchStatus batchStatus() { return batchStatus; }

    boolean startBatch(String scope, int x, int z, int width, int depth, int radius,
                       Set<MapBatch.Kind> kinds, MapBatch.Preset preset, boolean pauseClock) {
        if (scope.equals("view") && width > 0 && depth > 0) scope = "rectangle";
        if (closed || batchActive(batchJob) || importing != null && importing.status().active()) return false;
        if (kinds.isEmpty() || radius < 0 || radius > 32) throw new IllegalArgumentException("Invalid batch scope");
        List<ChunkPos> centers = switch (scope) {
            case "known" -> List.of();
            case "view" -> interest.keys().stream().map(key -> new ChunkPos(key.minX(), key.minZ())).toList();
            case "cities" -> registry.claimedChunks(BATCH_CHUNKS);
            case "rectangle" -> {
                if (width < 1 || depth < 1 || (long) width * depth > BATCH_CHUNKS
                        || !inside(x, z) || !inside((long) x + width - 1, (long) z + depth - 1)) {
                    throw new IllegalArgumentException("Invalid batch rectangle");
                }
                yield List.of();
            }
            default -> throw new IllegalArgumentException("Unknown batch scope");
        };
        var job = new BatchJob(preset, pauseClock);
        job.plan = new BatchPlan(scope, x, z, width, depth, radius, centers, Set.copyOf(kinds));
        batchJob = job;
        refreshBatch(System.nanoTime());
        return true;
    }

    boolean controlBatch(String operation) {
        var job = batchJob;
        if (!batchActive(job)) {
            var history = importing;
            if (history == null || !history.status().active()) return false;
            switch (operation) {
                case "pause" -> { if (history.paused) return false; history.paused = true; }
                case "resume" -> { if (!history.paused) return false; history.paused = false; }
                case "cancel" -> history.cancelled = true;
                default -> { return false; }
            }
            return true;
        }
        long now = System.nanoTime();
        switch (operation) {
            case "pause" -> {
                if (job.paused) return false;
                job.paused = true;
                if (job.batch != null) job.batch.pause();
            }
            case "resume" -> {
                if (!job.paused) return false;
                job.paused = false;
                if (job.batch != null) job.batch.resume();
            }
            case "cancel" -> cancelBatch(job, now);
            default -> { return false; }
        }
        refreshBatch(now);
        return true;
    }

    private void cancelBatch(BatchJob job, long now) {
        job.cancelled = true;
        var batch = job.batch;
        if (batch != null) {
            batch.cancel(now);
            if (job.pending != null) batch.complete(job.pending, MapBatch.Outcome.SKIPPED, now);
        }
        job.pending = null;
    }

    private static boolean batchActive(BatchJob job) {
        return job != null && !job.cancelled && job.error == null
                && (job.batch == null || !job.batch.snapshot(System.nanoTime()).status().equals("done"));
    }

    private MapBatch.Preset activeBatchPreset() {
        var job = batchJob;
        return batchActive(job) && !job.paused ? job.preset : null;
    }

    private void refreshBatch(long now) {
        for (var completion = batchCompleted.poll(); completion != null; completion = batchCompleted.poll()) {
            var batch = completion.job().batch;
            if (batch != null) batch.complete(completion.token(), completion.result(), now);
        }
        var job = batchJob;
        if (job == null) return;
        var batch = job.batch;
        var progress = batch == null ? null : batch.snapshot(now);
        String state = job.cancelled ? "cancelled" : job.error != null ? "failed" : job.paused ? "paused"
                : progress == null ? "discovering" : progress.status();
        batchStatus = new BatchStatus(job.id, state, progress, job.error, job.preset.name(), job.pauseClock);
        var root = registry.byId(1);
        if (root != null) {
            var pauses = root.clock().pauses();
            if (job.pauseClock && batchActive(job) && !job.paused) pauses.acquire("map-batch", job.id, now, HOLD_FOR);
            else pauses.release("map-batch", job.id);
        }
    }

    private boolean dispatchBatch(long deadline) {
        var job = batchJob;
        if (!batchActive(job) || job.paused || System.nanoTime() >= deadline || !batchLoadAllows(job.preset)) return false;
        if (job.batch == null) {
            if (job.planning) return false;
            job.planning = true;
            var selection = job.plan;
            job.plan = null;
            submit(() -> {
                try {
                    var selected = selectBatch(selection);
                    if (job.cancelled || closed) return;
                    job.selected = Set.copyOf(selected);
                    job.batch = new MapBatch(job.id, batchWork(selected, selection.kinds()), job.preset, System.nanoTime());
                } catch (IOException | RuntimeException failure) {
                    job.error = failure instanceof IllegalArgumentException
                            ? "选择的批量范围超出上限。" : "无法读取地图索引。";
                    throw failure;
                }
            });
            return true;
        }
        var token = job.pending;
        if (token == null) token = job.batch.poll(System.nanoTime(), mspt, settings.guardMs(), settings.workers(), busy.get());
        if (token == null) return false;
        job.pending = token;
        var work = token.work();
        var tile = work.kind() == MapBatch.Kind.TILE ? new Key(work.x(), work.z(), 1) : null;
        if (tile != null && renderBusy.get() >= settings.seedWorkers()) return false;
        if (tile != null && !atlas.needsRender(tile)) {
            job.batch.complete(token, MapBatch.Outcome.SKIPPED);
            job.pending = null;
            return true;
        }
        if (!parallelSeed && !prepareBatchSeed(job, work, tile, deadline)) return false;
        if (tile != null && !rendering.add(tile)) return false;
        if (tile != null) renderBusy.incrementAndGet();
        job.pending = null;
        var dispatched = token;
        var thresholds = landSettings;
        submit(() -> {
            MapBatch.Outcome outcome = MapBatch.Outcome.FAILED;
            try {
                outcome = job.cancelled ? MapBatch.Outcome.SKIPPED : performBatch(job, work, tile, thresholds);
            } finally {
                if (tile != null) {
                    renderBusy.decrementAndGet();
                    rendering.remove(tile);
                }
                batchCompleted.add(new BatchCompletion(job, dispatched, outcome));
            }
        });
        return true;
    }

    private boolean batchLoadAllows(MapBatch.Preset preset) {
        return mspt < 49 && (preset != MapBatch.Preset.NORMAL || mspt < settings.guardMs());
    }

    private static boolean inside(long x, long z) {
        return x >= -TerrainAtlas.WORLD_LIMIT && x < TerrainAtlas.WORLD_LIMIT
                && z >= -TerrainAtlas.WORLD_LIMIT && z < TerrainAtlas.WORLD_LIMIT;
    }

    private static void addSelected(Set<ChunkPos> result, int x, int z) {
        if (inside(x, z) && result.add(new ChunkPos(x, z)) && result.size() > BATCH_CHUNKS) {
            throw new IllegalArgumentException("Batch chunk limit exceeded");
        }
    }

    private List<ChunkPos> selectBatch(BatchPlan plan) throws IOException {
        if (plan.scope().equals("known")) return atlas.knownChunks(BATCH_CHUNKS);
        Set<ChunkPos> result = new LinkedHashSet<>();
        switch (plan.scope()) {
            case "view" -> {
                for (var center : plan.centers()) {
                    for (int z = 0; z < TerrainAtlas.CHUNKS; z++) {
                        for (int x = 0; x < TerrainAtlas.CHUNKS; x++) addSelected(result, center.x + x, center.z + z);
                    }
                }
            }
            case "cities" -> {
                Set<ChunkPos> rows = new LinkedHashSet<>();
                for (var center : plan.centers()) {
                    for (int x = -plan.radius(); x <= plan.radius(); x++) addSelected(rows, center.x + x, center.z);
                }
                for (var center : rows) {
                    for (int z = -plan.radius(); z <= plan.radius(); z++) addSelected(result, center.x, center.z + z);
                }
            }
            case "rectangle" -> {
                for (int z = 0; z < plan.depth(); z++) {
                    for (int x = 0; x < plan.width(); x++) addSelected(result, plan.x() + x, plan.z() + z);
                }
            }
            default -> throw new IllegalArgumentException("Unknown batch scope");
        }
        return result.stream().sorted(Comparator.comparingInt((ChunkPos pos) -> pos.z).thenComparingInt(pos -> pos.x)).toList();
    }

    private static java.util.Iterator<MapBatch.Work> batchWork(List<ChunkPos> selected, Set<MapBatch.Kind> kinds) {
        var land = kinds.contains(MapBatch.Kind.LAND)
                ? selected.stream().map(pos -> new MapBatch.Work(MapBatch.Kind.LAND, pos.x, pos.z))
                : java.util.stream.Stream.<MapBatch.Work>empty();
        var tileKeys = selected.stream().map(pos -> Key.at(pos.x, pos.z, 1));
        var tiles = kinds.contains(MapBatch.Kind.TILE)
                ? tileKeys.distinct().map(key -> new MapBatch.Work(MapBatch.Kind.TILE, key.x(), key.z()))
                : java.util.stream.Stream.<MapBatch.Work>empty();
        var regionKeys = selected.stream().map(pos -> Key.at(pos.x, pos.z, 1));
        var areas = kinds.contains(MapBatch.Kind.REGION)
                ? regionKeys.distinct().map(key -> new MapBatch.Work(MapBatch.Kind.REGION,
                        key.minX(), key.minZ(), TerrainAtlas.CHUNKS, TerrainAtlas.CHUNKS))
                : java.util.stream.Stream.<MapBatch.Work>empty();
        return java.util.stream.Stream.concat(land, java.util.stream.Stream.concat(tiles, areas)).iterator();
    }

    private boolean prepareBatchSeed(BatchJob job, MapBatch.Work work, Key tile, long deadline) {
        if (tile != null) return dirtyTile(tile) || prepareSeed(tile, deadline);
        for (int z = 0; z < work.depth(); z++) {
            for (int x = 0; x < work.width(); x++) {
                int cx = work.x() + x, cz = work.z() + z;
                if (!job.selected.contains(new ChunkPos(cx, cz)) || dirtyLand.containsKey(ChunkPos.toLong(cx, cz))
                        || atlas.known(cx, cz) != null) continue;
                for (int dz = 0; dz < 4; dz++) {
                    for (int dx = 0; dx < 4; dx++) {
                        int sx = cx * 4 + dx, sz = cz * 4 + dz;
                        if (seed(sx, sz, false) != null) continue;
                        if (System.nanoTime() >= deadline) return false;
                        seed(sx, sz, true);
                    }
                }
            }
        }
        return true;
    }

    private boolean dirtyTile(Key tile) {
        for (int z = -1; z < TerrainAtlas.CHUNKS; z++) {
            for (int x = -1; x < TerrainAtlas.CHUNKS; x++) {
                if (dirtyLand.containsKey(ChunkPos.toLong(tile.minX() + x, tile.minZ() + z))) return true;
            }
        }
        return false;
    }

    private MapBatch.Outcome performBatch(BatchJob job, MapBatch.Work work, Key tile,
                                          LandSuitability.Settings thresholds) throws IOException {
        if (tile != null) {
            if (dirtyTile(tile)) return MapBatch.Outcome.SKIPPED;
            return atlas.render(tile, (x, z) -> seed(x, z, parallelSeed)) == null
                    ? MapBatch.Outcome.FAILED : MapBatch.Outcome.COMPLETED;
        }
        boolean sampled = false, deferredAnalysis = false;
        for (int z = 0; z < work.depth() && !job.cancelled; z++) {
            for (int x = 0; x < work.width() && !job.cancelled; x++) {
                int cx = work.x() + x, cz = work.z() + z;
                long key = ChunkPos.toLong(cx, cz);
                if (!job.selected.contains(new ChunkPos(cx, cz)) || dirtyLand.containsKey(key)) continue;
                var result = atlas.analyzeLand(cx, cz, (sx, sz) -> seed(sx, sz, parallelSeed),
                        generator.seaLevel(), thresholds, generatorIdentity);
                if (dirtyLand.containsKey(key)) atlas.construction.invalidate(cx, cz);
                else if (result != null) sampled = true;
                else deferredAnalysis = true;
            }
        }
        if (job.cancelled) return MapBatch.Outcome.SKIPPED;
        if (deferredAnalysis) return MapBatch.Outcome.FAILED;
        if (!sampled) return MapBatch.Outcome.SKIPPED;
        if (work.kind() == MapBatch.Kind.REGION && atlas.construction.regions(work.x(), work.z(), work.width(),
                work.depth(), thresholds.maxEdgeDifference()) == null) return MapBatch.Outcome.FAILED;
        return MapBatch.Outcome.COMPLETED;
    }

    boolean startImport(ChunkPos center) {
        var previous = importing;
        if (batchActive(batchJob) || previous != null && previous.status().active()) return false;
        importing = new ImportJob(center);
        return true;
    }

    void cancelImport() {
        var job = importing;
        if (job != null) job.cancelled = true;
    }

    private void tick(MinecraftServer server) {
        serverTick = server.getTicks();
        configure(registry.rules().map());
        syncLandSettings();
        for (var completed = landCompleted.poll(); completed != null; completed = landCompleted.poll()) landWork.complete(completed);
        landQueueStats = landWork.metrics();
        refreshBatch(System.nanoTime());
        mspt = server.getTickTime();
        boolean validLoad = Float.isFinite(mspt);
        deferred = mspt >= settings.guardMs() || !validLoad;
        if (!validLoad) mspt = settings.guardMs();
        if (interest.expires <= System.nanoTime()) atlas.keepVisible(List.of());
        var preset = activeBatchPreset();
        boolean batchAllowed = preset != null && batchLoadAllows(preset);
        if (closed || !validLoad || deferred && !batchAllowed
                || !batchAllowed && settings.budgetMs() == 0 && !landWork.hasUrgent() && constructionSamples.isEmpty()) return;
        long deadline = workDeadline(server, preset == null ? Math.max(1, settings.budgetMs()) : preset.mainBudgetMs(mspt));
        refillDirty();
        if (server.getTicks() % 10 == 0) {
            playerChunks = world.getPlayers().stream().map(player -> player.getChunkPos()).distinct().toList();
            if (!surveyCenters.equals(playerChunks) || server.getTicks() % 40 == 0) requestNearby();
            if (settings.budgetMs() > 0 && mspt < settings.guardMs() * .9) {
                queueBorder();
                precomputeLand();
            }
        }
        captureNearby(deadline);
        var border = newBorder.getAndSet(null);
        if (border != null && border.radius() == settings.border()) {
            Set<Key> desired = Set.copyOf(border.keys());
            borderCheck.retainAll(desired);
            for (Key key : border.keys()) if (!borderTargets.contains(key)) borderCheck.add(key);
            borderTargets = desired;
        }
        for (Key key : changedTiles) {
            if (toPaint.size() >= SAMPLE_QUEUE_LIMIT) break;
            changedTiles.remove(key);
            toPaint.add(key);
        }
        sweepLandRetries(deadline);
        dispatch(deadline);
        borderLeft = borderCheck.size();
        refreshBatch(System.nanoTime());
    }

    private void requestNearby() {
        surveyCenters = playerChunks;
        var requested = new LinkedHashSet<Long>();
        int radius = settings.radius();
        for (int distance = 0; distance <= radius && requested.size() < SAMPLE_QUEUE_LIMIT; distance++) {
            for (ChunkPos center : surveyCenters) {
                for (int dz = -distance; dz <= distance; dz++) {
                    for (int dx = -distance; dx <= distance; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) == distance && requested.size() < SAMPLE_QUEUE_LIMIT) {
                            requested.add(ChunkPos.toLong(center.x + dx, center.z + dz));
                        }
                    }
                }
            }
        }
        nearby = requested;
        toSample.removeIf(key -> !nearby.contains(key) && !dirtyLand.containsKey(key));
        toSample.addAll(constructionSamples);
        toSample.addAll(nearby);
    }

    private void captureNearby(long deadline) {
        // Advancing one stable preparation first prevents a stream of map captures starving it.
        if (System.nanoTime() < deadline && !toPrepare.isEmpty()) {
            long key = toPrepare.iterator().next();
            var pos = new ChunkPos(key);
            var chunk = world.getChunkManager().getWorldChunk(pos.x, pos.z);
            if (chunk == null) {
                toPrepare.remove(key);
                diagPrepDropped.incrementAndGet();
                trace(key, "prep-drop");
            } else if (registry.groundPreparation().advance(chunk, Math.min(deadline, System.nanoTime() + 300_000))) {
                toPrepare.remove(key);
                diagPrepCompleted.incrementAndGet();
                trace(key, "prep-done");
                if (toSample.size() < SAMPLE_QUEUE_LIMIT) toSample.add(key);
            }
        }
        int sampled = 0, examined = 0;
        while (sampled < 3 && examined < 12 && System.nanoTime() < deadline
                && toSave.size() < SAVE_QUEUE_LIMIT && !toSample.isEmpty()) {
            long key = first(toSample);
            examined++;
            var pos = new ChunkPos(key);
            var chunk = world.getChunkManager().getWorldChunk(pos.x, pos.z);
            if (chunk == null) {
                // An unloaded chunk must not consume the sampling quota; it returns through the
                // player-neighbourhood refresh once it is loaded again.
                constructionSamples.remove(key);
                diagSampleUnloaded.incrementAndGet();
                trace(key, "sample-unloaded");
                continue;
            }
            sampled++;
            List<CityMapSnapshot.Tile> measured;
            try (var timing = diagnostics.measure(MapDiagnostics.Stage.SURFACE, 256)) { measured = CityMapSnapshot.terrain(chunk); }
            var ground = registry.groundPreparation().snapshot(chunk);
            constructionSamples.remove(key);
            var known = atlas.known(pos.x, pos.z);
            if (shouldCapture(known, measured, ground, dirtyLand.containsKey(key), saving.contains(key))) {
                toSave.put(key, new Capture(new TerrainAtlas.Observation(pos.x, pos.z, world.getTime(), true, measured, List.of(), ground), dirtyLand.get(key)));
                diagSampleSaved.incrementAndGet();
                trace(key, "sample-saved");
            } else if (!ground.isEmpty()) dirtyLand.remove(key);
            if (ground.isEmpty()) trace(key, "sample-ground-empty");
            if (ground.isEmpty() && toPrepare.size() < SAMPLE_QUEUE_LIMIT
                    && (nearCity(pos.x, pos.z) || dirtyLand.containsKey(key))) toPrepare.add(key);
        }
    }

    static boolean shouldCapture(TerrainAtlas.Observation known, List<CityMapSnapshot.Tile> measured,
                                 List<CityMapSnapshot.Tile> ground, boolean dirty, boolean saving) {
        // A matching older atlas image cannot cancel a newer edit that has yet to be saved.
        return dirty || saving || known == null || !known.tiles().equals(measured)
                || !ground.isEmpty() && !ground.equals(known.ground());
    }

    private boolean nearCity(int x, int z) {
        return registry.owner(x, z) != null || registry.owner(x - 1, z) != null || registry.owner(x + 1, z) != null
                || registry.owner(x, z - 1) != null || registry.owner(x, z + 1) != null;
    }

    private void queueBorder() {
        int radius = settings.border();
        if (radius == 0) {
            borderCheck.clear();
            borderTargets = Set.of();
            borderRadius = 0;
            return;
        }
        if ((radius == borderRadius && registry.landRevision() == borderRevision) || borderJob.get() != 0
                || busy.get() >= settings.workers()) return;
        borderRadius = radius;
        borderRevision = registry.landRevision();
        var bounds = registry.boundaries();
        borderJob.incrementAndGet();
        submit(() -> {
            try {
                var keys = new LinkedHashSet<Key>();
                for (ChunkPos edge : bounds) {
                    Key from = Key.at(edge.x - radius, edge.z - radius, BORDER_STEP);
                    Key to = Key.at(edge.x + radius, edge.z + radius, BORDER_STEP);
                    for (int z = from.z(); z <= to.z(); z++) {
                        for (int x = from.x(); x <= to.x(); x++) {
                            Key key = new Key(x, z, BORDER_STEP);
                            if (key.insideWorld()) keys.add(key);
                        }
                    }
                }
                newBorder.set(new BorderBatch(radius, List.copyOf(keys)));
            } finally {
                borderJob.decrementAndGet();
            }
        });
    }

    private void dispatch(long deadline) {
        boolean batchTurn = activeBatchPreset() != null;
        boolean visibleTurn = batchTurn && preferVisible;
        for (int attempts = 0; attempts < settings.workers() && busy.get() < settings.workers()
                && System.nanoTime() < deadline; attempts++) {
            if (preferLand && (!batchTurn || landWork.hasUrgent()) && dispatchLand(deadline)) {
                preferLand = false;
                continue;
            }
            var writable = toSave.keySet().stream().filter(key -> !saving.contains(key)).findFirst();
            if (writable.isPresent()) {
                long key = writable.get();
                var sample = toSave.remove(key);
                saving.add(key);
                preferLand = true;
                submit(() -> {
                    try {
                        saveObservation(sample.observation());
                        // The surface was captured at this revision, so the dirty flag can clear
                        // even when the ground could not be attached (an evicted preparation is
                        // not evidence the chunk is still stale).
                        if (sample.revision() != null) dirtyLand.remove(key, sample.revision());
                    } finally { saving.remove(key); }
                });
                continue;
            }
            if ((!batchTurn || landWork.hasUrgent()) && dispatchLand(deadline)) continue;
            if (visibleTurn && renderBusy.get() < settings.seedWorkers()) {
                visibleTurn = false;
                var visible = interest;
                if (visible.expires > System.nanoTime() && queueVisible(visible.keys, deadline)) {
                    preferVisible = false;
                    continue;
                }
            }
            if (batchTurn && preferBatch && dispatchBatch(deadline)) {
                preferBatch = false;
                preferVisible = true;
                continue;
            }
            preferBatch = true;
            if (batchTurn && !deferred && dispatchLand(deadline)) continue;
            if (batchTurn && dispatchBatch(deadline)) {
                preferBatch = false;
                preferVisible = true;
                continue;
            }
            if (mspt >= settings.guardMs() * .9 || settings.budgetMs() == 0) break;
            var navigation = toNavigate.poll();
            if (navigation != null) {
                int revision = surfaceRevision.get();
                submit(() -> {
                    var path = citysim.SeaLanes.findRoute(navigation.from(), navigation.to(), citysim.PortTrade.MAX_ROUTE_TILES, cell -> {
                        try {
                            var observed = atlas.observation(cell.x() >> 2, cell.z() >> 2);
                            var estimate = observed!=null?observed.at(cell.x()*4+2,cell.z()*4+2):seed(cell.x(), cell.z(), parallelSeed);
                            return estimate!=null && (navigation.land()?!estimate.water()&&!estimate.lava()&&estimate.y()<generator.seaLevel()+160:estimate.water());
                        } catch (IOException unreadable) { return false; }
                    });
                    seaRoutes.put(navigation, new Navigation(revision, path));
                });
                continue;
            }
            if (renderBusy.get() < settings.seedWorkers()) {
                var visible = interest;
                if (visible.expires > System.nanoTime() && queueVisible(visible.keys, deadline)) continue;
            }
            var job = importing;
            if (job != null && job.dispatch(deadline)) continue;
            if (renderBusy.get() < settings.seedWorkers()) {
                if (queuePaint(borderCheck, deadline) || queuePaint(toPaint, deadline)) continue;
            }
            break;
        }
    }

    private boolean queueVisible(List<Key> keys, long deadline) {
        for (Key key : keys) {
            if (atlas.needsRender(key) && !rendering.contains(key)) return render(key, deadline);
        }
        return false;
    }

    private boolean queuePaint(LinkedHashSet<Key> queue, long deadline) {
        var keys = queue.iterator();
        for (int i = 0; i < 24 && keys.hasNext(); i++) {
            Key key = keys.next();
            if (!atlas.needsRender(key) || rendering.contains(key)) {
                keys.remove();
                continue;
            }
            if (!render(key, deadline)) return false;
            keys.remove();
            return true;
        }
        return false;
    }

    private boolean render(Key key, long deadline) {
        if (!parallelSeed && !prepareSeed(key, deadline)) return false;
        if (!rendering.add(key)) return false;
        renderBusy.incrementAndGet();
        var job = importing;
        submit(() -> {
            try {
                var raster = atlas.render(key, (x, z) -> seed(x, z, parallelSeed));
                if (raster != null && job != null) job.painted(key);
            } catch (IOException error) {
                if (job != null && job.exhausted && job.pendingPaint.contains(key)) job.failed = true;
                throw error;
            } finally {
                renderBusy.decrementAndGet();
                rendering.remove(key);
            }
        });
        return true;
    }

    private void saveObservation(TerrainAtlas.Observation surface) throws IOException {
        if (!atlas.put(surface)) return;
        surfaceRevision.incrementAndGet();
        if (changedTiles.size() < SAMPLE_QUEUE_LIMIT) {
            changedTiles.addAll(TerrainAtlas.affected(surface.x(), surface.z()));
        }
    }

    private boolean prepareSeed(Key key, long deadline) {
        int side = TerrainAtlas.PIXELS / 4;
        for (int z = -1; z < side; z++) {
            for (int x = -1; x < side; x++) {
                int cx = clamp(key.minX() * 4 + x);
                int cz = clamp(key.minZ() * 4 + z);
                if (seed(cx, cz, false) == null) {
                    if (System.nanoTime() >= deadline) return false;
                    seed(cx, cz, true);
                }
            }
        }
        return true;
    }

    private static int clamp(int v) { return Math.max(-TerrainAtlas.WORLD_LIMIT * 4, Math.min(TerrainAtlas.WORLD_LIMIT * 4 - 1, v)); }

    private CityMapSnapshot.Tile seed(int x, int z, boolean allowed) {
        long key = ChunkPos.toLong(x, z);
        synchronized (seedCache) {
            var known = seedCache.get(key);
            if (known != null || !allowed) return known;
        }
        CityMapSnapshot.Tile sample;
        try (var timing = diagnostics.measure(MapDiagnostics.Stage.SEED)) { sample = generator.sample(x, z); }
        synchronized (seedCache) {
            seedCache.put(key, sample);
            if (seedCache.size() > 16384) seedCache.remove(seedCache.keySet().iterator().next());
        }
        return sample;
    }

    @FunctionalInterface
    private interface Work { void run() throws Exception; }

    private void submit(Work work) {
        busy.incrementAndGet();
        long queuedAt = diagnostics.start();
        workers.execute(() -> {
            diagnostics.finish(MapDiagnostics.Stage.POOL_WAIT, queuedAt);
            try {
                work.run();
            } catch (Exception error) {
                if (!closed) LivingCityMod.LOGGER.warn("LivingCity terrain job failed", error);
            } finally {
                busy.decrementAndGet();
            }
        });
    }

    private static long first(LinkedHashSet<Long> keys) {
        var iterator = keys.iterator();
        long result = iterator.next();
        iterator.remove();
        return result;
    }

    private void close() {
        closed = true;
        var batch = batchJob;
        if (batchActive(batch)) cancelBatch(batch, System.nanoTime());
        refreshBatch(System.nanoTime());
        cancelImport();
        var remaining = List.copyOf(toSave.values());
        toSave.clear();
        workers.shutdown();
        try {
            if (workers.awaitTermination(2500, TimeUnit.MILLISECONDS)) {
                for (var sample : remaining) atlas.put(sample.observation());
            } else workers.shutdownNow();
        } catch (IOException unavailableCache) {
            LivingCityMod.LOGGER.warn("LivingCity map cache could not finish saving", unavailableCache);
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    static boolean paintImportBatch(TerrainAtlas atlas, Set<Key> pendingPaint, Set<Key> rendering,
                                    java.util.function.Consumer<Key> painted, java.util.function.Predicate<Key> render) {
        var pending = pendingPaint.iterator();
        for (int i = 0; i < 24 && pending.hasNext(); i++) {
            Key key = pending.next();
            if (!atlas.needsRender(key)) painted.accept(key);
            else if (!rendering.contains(key)) return render.test(key);
        }
        return false;
    }

    private final class ImportJob {
        private final ChunkPos center;
        private final AtomicInteger scanned = new AtomicInteger(), saved = new AtomicInteger(), skipped = new AtomicInteger();
        private final AtomicInteger painted = new AtomicInteger();
        private final Set<Key> pendingPaint = ConcurrentHashMap.newKeySet();
        private final AtomicInteger jobs = new AtomicInteger();
        private volatile SavedMapTerrain reader;
        private volatile boolean cancelled, exhausted, failed, paused;

        ImportJob(ChunkPos center) { this.center = center; }

        ImportState status() {
            boolean reading = !exhausted || jobs.get() > 0;
            int pending = pendingPaint.size();
            boolean active = !cancelled && !failed && (reading || pending > 0);
            String state = failed ? "failed" : cancelled ? "cancelled" : !active ? "done" : paused ? "paused"
                    : reader == null ? "index" : reading ? "reading" : "painting";
            return new ImportState(active, scanned.get(), saved.get(), skipped.get(), painted.get(), pending, state);
        }

        boolean dispatch(long deadline) {
            if (cancelled || failed || paused) return false;
            if (exhausted) {
                return jobs.get() == 0 && renderBusy.get() < settings.seedWorkers() && paint(deadline);
            }
            if (reader == null && jobs.get() != 0) return false;
            jobs.incrementAndGet();
            submit(() -> {
                try {
                    if (reader == null) {
                        reader = new SavedMapTerrain(regions, center);
                        return;
                    }
                    var batch = reader.take(6);
                    if (batch.isEmpty()) exhausted = true;
                    var storage = world.getChunkManager().threadedAnvilChunkStorage;
                    for (ChunkPos coordinate : batch) {
                        if (cancelled || closed) break;
                        TerrainAtlas.Observation surface;
                        try {
                            var tag = storage.getNbt(coordinate).get(2, TimeUnit.SECONDS).orElse(null);
                            surface = tag == null ? null : SavedMapTerrain.sample(coordinate, tag, generator.height.getHeight());
                        } catch (Exception invalidChunk) {
                            surface = null;
                        }
                        if (surface == null) skipped.incrementAndGet();
                        else {
                            if (atlas.put(surface)) surfaceRevision.incrementAndGet();
                            pendingPaint.addAll(TerrainAtlas.affected(surface.x(), surface.z()));
                            saved.incrementAndGet();
                        }
                        scanned.incrementAndGet();
                    }
                } catch (IOException failure) {
                    failed = true;
                    throw failure;
                } finally {
                    jobs.decrementAndGet();
                }
            });
            return true;
        }

        private boolean paint(long deadline) {
            return paintImportBatch(atlas, pendingPaint, rendering, this::painted, key -> render(key, deadline));
        }

        private void painted(Key key) {
            if (exhausted && jobs.get() == 0 && pendingPaint.remove(key)) painted.incrementAndGet();
        }
    }
}
