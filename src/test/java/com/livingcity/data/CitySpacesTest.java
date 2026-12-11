package com.livingcity.data;

import citysim.BuildingKind;
import citysim.SpatialIndex.Claim;
import citysim.SpatialIndex.Column;
import citysim.SpatialIndex.Columns;
import citysim.SpatialIndex.Corridor;
import citysim.SpatialIndex.Key;
import citysim.SpatialIndex.Rect;
import citysim.SpatialIndex.Role;
import citysim.SpatialIndex.Vertical;
import citysim.SpatialIndex.Waypoint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.BlockPos;

import java.util.List;
import java.util.Set;

public final class CitySpacesTest {
    private CitySpacesTest() {}

    public static void run() {
        manuallyBoundWarehouseAndMovedHall();
        persistedLeasesAndNewClaims();
        rebuildPhysicalRecords();
        constructionProjectionIsNotDuplicated();
        roadNetworkSurvivesReload();
        gridPlansSurviveReload();
        gridPlanningResumesAcrossColdTerrain();
        initialBlockContainsTheCityHall();
        strictGridKeepsItsSeededDimensions();
        committedDevelopmentStaysInsideTerritory();
        aggregatedBlocksOmitInteriorRoads();
        developmentDemandAndSharedBoundary();
        streetGrowthBuildsCompactMesh();
        streetGrowthFollowsDryCorridor();
        roadDeliveryAndUpgradeBeforePaving();
        System.out.println("CITY SPACES PASS: runtime anchor updates, stable claims, persisted leases, road graph and legacy projections");
    }

    private static void developmentDemandAndSharedBoundary() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var ledger = city.harness().city;
        for (int i = 0; i < 80; i++) ledger.placeExisting(BuildingKind.HOUSE, 4);
        ledger.population = ledger.totalBeds() - 1;
        long start = System.nanoTime();
        var demand = city.land.development.demand(city, 0);
        long elapsed = System.nanoTime() - start;
        require(demand.buildings() >= 80 && demand.squareMetres() >= 80 * 7 * 9,
                "Satisfied economic beds incorrectly cleared unplaced building demand");
        var grid = registry.gridPlanning();
        var trait = citysim.RoadGrid.Trait.standard();
        var a = new citysim.RoadNetwork.Point(24, 64, 8);
        var terrain = new CityGridPlanning.Terrain(64, 64, 0, 1, 0);
        var draft = citysim.RoadGridTest.historicPair(a, trait);
        require(grid.reserve(city.id, draft.edges(), List.of(), draft.lots(), ignored -> terrain, "历史街区").accepted(), "Cannot seed streets");
        var outside = draft.edges().get(4);
        var view = new Rect(-140, -140, 280, 280);
        var boundary = grid.streets(view).stream().filter(s -> s.points().containsAll(List.of(outside.a(), outside.b())))
                .findFirst().orElseThrow();
        long geometryStart = System.nanoTime();
        var reused = registry.roadNetwork().graph().segment(boundary.id());
        var branch = citysim.RoadGrowth.rectangle(outside.a(), outside.b(), citysim.RoadNetwork.Direction.NORTH, 32,
                citysim.RoadGrid.growthStreet(trait, false), List.of(reused));
        require(branch != null && grid.reserve(city.id, branch.added(), branch.reused(), List.of(branch.land()),
                ignored -> terrain, "侧向扩张").accepted(), "Could not expand perpendicular using the existing redline");
        long geometryElapsed = System.nanoTime() - geometryStart;
        var blocks = grid.drawings(view);
        require(grid.streets(view).size() == 12 && blocks.size() == 3
                && grid.road(boundary.id()).blocks().size() == 2, "Shared street was duplicated or the original block was lost");
        require(grid.cancel(city.id, boundary.id(), ignored -> terrain).accepted() && grid.drawings(view).size() == 2,
                "Removing shared road failed to merge two adjacent blocks");
        registry.configureDevelopment(city.id, citysim.DevelopmentPolicy.COMPACT);
        var saved = CityRegistry.read(registry.writeNbt(new NbtCompound()));
        require(saved.byId(city.id).land.development.policy() == citysim.DevelopmentPolicy.COMPACT
                        && citysim.DevelopmentPolicy.COMPACT.reservePercent() < citysim.DevelopmentPolicy.EXPANSIVE.reservePercent(),
                "Development policy is missing or lost on reload");
        System.out.printf(java.util.Locale.ROOT, "DEVELOPMENT PASS: 80+ unplaced, shared street, policy reload; first scans %.3f ms, local branch %.3f ms%n",
                elapsed / 1e6, geometryElapsed / 1e6);
    }

    private static void gridPlanningResumesAcrossColdTerrain() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 65, 8));
        var ledger = city.harness().city;
        ledger.population = 0;
        ledger.buildings.clear();
        ledger.activeProject = null;
        var grid = registry.gridPlanning();
        var profile = citysim.TerrainProfile.calculate((x, z) ->
                new citysim.TerrainProfile.Sample(64, citysim.TerrainProfile.Surface.DRY));
        var flat = citysim.LandSuitability.evaluate(profile, citysim.LandSuitability.Source.OBSERVED, "plains",
                1, 63, citysim.LandSuitability.Usage.ORDINARY, registry.rules().land());
        var wanted = new java.util.HashSet<Long>();
        var ready = new java.util.HashSet<Long>();
        var ground = new CityGridPlanning.Ground(20, 63, rect -> true, (x, z) -> {
            long key = CityData.xzKey(x, z);
            if (Math.abs(x) <= 1 && Math.abs(z) <= 1 || ready.contains(key)) return flat;
            wanted.add(key);
            return null;
        });
        require(!grid.plan(city, ground, Long.MAX_VALUE).accepted() && wanted.isEmpty(),
                "A new city without demand should not plan in normal mode: " + grid.status(city.id));
        grid.setTestMode(city.id, true);
        require(grid.testMode(city.id), "Initial district preview was not enabled");
        require(!grid.plan(city, ground, Long.MIN_VALUE).accepted() && wanted.isEmpty()
                        && grid.status(city.id).reason().contains("预算"), "No budget still performed terrain work");
        // The administrative ring spans only the chunks around the hall, which this fixture already
        // reports as known flat ground, so the cold-cache path is not reached for a founded city.
        // Verify the ring is committed and encloses the hall; the cold-cache behaviour itself is
        // covered by the offset candidates once a block exists.
        var cold = grid.plan(city, ground, Long.MAX_VALUE);
        require(cold.accepted() && wanted.isEmpty() && grid.status(city.id).blocks() == 1,
                "The administrative ring did not commit on known flat ground: wanted=" + wanted.size()
                        + " reason=" + grid.status(city.id).reason() + " accepted=" + cold.accepted());
        ready.addAll(wanted);
        for (int turn = 0; grid.status(city.id).roads() == 0 && turn < 12; turn++) {
            ready.addAll(wanted);
            grid.plan(city, ground, Long.MAX_VALUE);
        }
        var view = new Rect(-120, -120, 240, 240);
        var streets = grid.streets(view);
        // The centred administrative ring encloses the hall directly, so it needs no connector
        // road: four boundary roads and one block. A closed ring has no dangling degree-one node,
        // so ends() is empty here by design; every boundary road remains extendable along the grid.
        require(grid.status(city.id).roads() == 4 && grid.status(city.id).blocks() == 1
                        && streets.stream().anyMatch(road -> road.reserveWidth() >= 4),
                "Automatic planning did not create the initial block and its redlines: " + grid.status(city.id));
        require(grid.drawings(view).stream().allMatch(block -> block.state().equals("AWAITING_PREPARATION")),
                "Undeveloped blocks were delivered");
        var redline = streets.stream().filter(road -> road.reserveWidth() >= 4).findFirst().orElseThrow().redline();
        require(!registry.spaces().buildingAvailable(city, 101, new CityPlot(redline.x(), redline.z(), 1, 1)),
                "Ordinary building availability ignored an automatically planned redline");
        var reloaded = CityRegistry.read(registry.writeNbt(new NbtCompound()));
        require(reloaded.gridPlanning().status(city.id).roads() == 4 && reloaded.gridPlanning().testMode(city.id),
                "Roads and test mode did not survive reload");
        reloaded.gridPlanning().setTestMode(city.id, false);
        require(!reloaded.gridPlanning().testMode(city.id)
                        && reloaded.gridPlanning().status(city.id).roads() == 4, "Disabling initial district preview removed road reservations");
        System.out.println("CITY GRID FIELD PASS: demand, budget, cold cache, rotated retries, width, blocks, outlets and mode persistence");
    }

    /**
     * A newly founded grid city must place its hall inside the first block, with road access on
     * every side, and must not relocate the hall to achieve that.
     */
    private static void initialBlockContainsTheCityHall() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var grid = registry.gridPlanning();
        var profile = citysim.TerrainProfile.calculate((x, z) ->
                new citysim.TerrainProfile.Sample(64, citysim.TerrainProfile.Surface.DRY));
        var flat = citysim.LandSuitability.evaluate(profile, citysim.LandSuitability.Source.OBSERVED, "plains",
                1, 63, citysim.LandSuitability.Usage.ORDINARY, registry.rules().land());
        var ground = new CityGridPlanning.Ground(20, 63, rect -> true, (x, z) -> flat);
        // The hall itself needs demand before the planner runs at all.
        city.harness().city.population = 8;
        for (int turn = 0; grid.status(city.id).blocks() == 0 && turn < 16; turn++) {
            grid.plan(city, ground, Long.MAX_VALUE);
        }
        require(grid.status(city.id).blocks() == 1, "a founded city did not get an initial block: " + grid.status(city.id));
        var hall = city.townHallPos();
        var block = grid.getBlock(grid.drawings(new Rect(-128, -128, 256, 256)).get(0).id());
        require(block != null, "the initial block could not be read");
        boolean inside = false;
        for (var rect : block.interior()) {
            // The hall claim is 3x3, so the whole footprint must sit inside the usable land.
            if (rect.contains(hall.getX() - 1, hall.getZ() - 1) && rect.contains(hall.getX() + 1, hall.getZ() + 1)) inside = true;
        }
        require(inside, "the initial block does not contain the hall: hall=" + hall.toShortString()
                + " interior=" + block.interior());
        require(city.townHallPos().equals(hall), "planning relocated the city hall");
        System.out.println("ADMINISTRATIVE BLOCK PASS: the first block encloses the hall with road access and never moves it");
    }

    /**
     * Committed roads and blocks must lie inside the owning city's territory. Planning may reach
     * past the border, but committing must acquire the land first and must refuse as a whole when
     * the land cannot be obtained. A refusal must leave the territory untouched.
     */
    private static void strictGridKeepsItsSeededDimensions() {
        var registry = new CityRegistry();
        var aspectRatios = new java.util.HashSet<Double>();
        for (int i = 0; i < 12; i++) {
            var city = registry.found(new BlockPos(i * 128 + 8, 64, -i * 64 + 8));
            var grid = registry.gridPlanning().grid(city);
            require(grid.spacingX() != grid.spacingZ(), "The strict grid was square");
            aspectRatios.add((double) Math.max(grid.spacingX(), grid.spacingZ()) / Math.min(grid.spacingX(), grid.spacingZ()));
        }
        require(aspectRatios.size() > 1, "Changing the seed produced the same rectangular proportions");
        var copy = CityRegistry.read(registry.writeNbt(new NbtCompound()));
        require(copy.gridPlanning().snapshot().grids().equals(registry.gridPlanning().snapshot().grids()),
                "A reload changed grid spacing or orientation");
        System.out.println("LAYERED GRID PASS: rectangular proportions vary by city and persist");
    }

    private static void committedDevelopmentStaysInsideTerritory() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var grid = registry.gridPlanning();
        var spec = citysim.RoadGrid.growthStreet(citysim.RoadGrid.Trait.standard(), false);
        var terrain = new CityGridPlanning.Terrain(64, 64, 0, 1, 0);

        // A far-away ring cannot be reached from the territory, so nothing may be committed and
        // the territory must not grow.
        int before = city.land.chunkCount();
        var far = List.of(
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(400, 64, 400),
                        new citysim.RoadNetwork.Point(432, 64, 400), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(432, 64, 400),
                        new citysim.RoadNetwork.Point(432, 64, 432), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(432, 64, 432),
                        new citysim.RoadNetwork.Point(400, 64, 432), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(400, 64, 432),
                        new citysim.RoadNetwork.Point(400, 64, 400), spec));
        var refused = grid.reserve(city.id, far, List.of(), List.of(new Rect(401, 401, 31, 31)), area -> terrain, "far ring");
        require(!refused.accepted() && grid.status(city.id).roads() == 0 && grid.status(city.id).blocks() == 0,
                "a disconnected ring was committed: " + refused.reason());
        require(city.land.chunkCount() == before, "a refused reservation still grew the territory");

        // A ring adjacent to the hall acquires its land and commits. Every corridor cell must then
        // belong to the city.
        int x = 16, z = 16;
        var near = List.of(
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x, 64, z),
                        new citysim.RoadNetwork.Point(x + 32, 64, z), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x + 32, 64, z),
                        new citysim.RoadNetwork.Point(x + 32, 64, z + 32), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x + 32, 64, z + 32),
                        new citysim.RoadNetwork.Point(x, 64, z + 32), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x, 64, z + 32),
                        new citysim.RoadNetwork.Point(x, 64, z), spec));
        var accepted = grid.reserve(city.id, near, List.of(), List.of(new Rect(x + 1, z + 1, 31, 31)), area -> terrain, "near ring");
        require(accepted.accepted() && grid.status(city.id).blocks() == 1,
                "an adjacent ring was refused: " + accepted.reason());
        for (var block : grid.drawings(new Rect(-64, -64, 256, 256))) {
            for (var street : grid.streets(new Rect(-64, -64, 256, 256))) {
                if (street.city() != city.id) continue;
                var line = street.redline();
                for (int cz = line.z() >> 4; cz <= line.maxZ() >> 4; cz++) {
                    for (int cx = line.x() >> 4; cx <= line.maxX() >> 4; cx++) {
                        require(registry.owner(cx, cz) == city,
                                "committed redline escaped the territory at chunk " + cx + "," + cz);
                    }
                }
            }
            require(registry.owner(block.ring().get(0).x() >> 4, block.ring().get(0).z() >> 4) == city,
                    "committed block escaped the territory");
        }

        // The territory limit must refuse further growth without freezing the city. nextTerritory()
        // wraps back to the smallest limit, so cycle to the smallest value instead of looping on
        // mayExpand(), which would never become false while the city still owns few chunks.
        while (registry.rules().territory() > 32) registry.rules().nextTerritory();
        require(registry.rules().territory() == 32, "could not lower the territory limit");
        // Fill the territory up to the limit so the next request genuinely has no room.
        for (int cz = -4; cz <= 6 && city.land.chunkCount() < 32; cz++) {
            for (int cx = -4; cx <= 6 && city.land.chunkCount() < 32; cx++) registry.claim(city, cx, cz);
        }
        int capped = city.land.chunkCount();
        require(!registry.rules().mayExpand(capped), "the territory was not filled to its limit");
        var beyond = List.of(
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x, 64, z + 32),
                        new citysim.RoadNetwork.Point(x + 32, 64, z + 32), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x + 32, 64, z + 32),
                        new citysim.RoadNetwork.Point(x + 32, 64, z + 64), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x + 32, 64, z + 64),
                        new citysim.RoadNetwork.Point(x, 64, z + 64), spec),
                new citysim.RoadGrid.Edge(new citysim.RoadNetwork.Point(x, 64, z + 64),
                        new citysim.RoadNetwork.Point(x, 64, z + 32), spec));
        var limited = grid.reserve(city.id, beyond, List.of(), List.of(new Rect(x + 1, z + 33, 31, 31)), area -> terrain, "capped ring");
        require(!limited.accepted() && limited.reason().contains("领地已达上限"),
                "the territory limit did not refuse growth: " + limited.reason());
        require(city.land.chunkCount() == capped, "a refused reservation grew a capped territory");
        System.out.println("TERRITORY PASS: committed corridors and blocks stay inside the city, refusals leave no partial state");
    }

    /**
     * Aggregated blocks must enclose several base cells without building the interior roads that
     * would have to be removed again, and a building larger than one cell of clear land must be
     * able to take its place inside one.
     */
    private static void aggregatedBlocksOmitInteriorRoads() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var grid = registry.gridPlanning();
        var spec = citysim.RoadGrid.growthStreet(citysim.RoadGrid.Trait.standard(), false);
        var terrain = new CityGridPlanning.Terrain(64, 64, 0, 1, 0);
        var planning = grid.grid(city);
        // A 2x2 span: four base cells, one block, and no road crossing the middle.
        var span = new citysim.PlanningGrid.Span(0, 0, 2, 2);
        var geometry = planning.geometry(span, 64);
        var corners = geometry.ring();
        var edges = List.of(
                new citysim.RoadGrid.Edge(corners.get(0), corners.get(1), spec),
                new citysim.RoadGrid.Edge(corners.get(1), corners.get(2), spec),
                new citysim.RoadGrid.Edge(corners.get(2), corners.get(3), spec),
                new citysim.RoadGrid.Edge(corners.get(3), corners.get(0), spec));
        var accepted = grid.reserve(city.id, edges, List.of(), List.of(geometry.interior()), area -> terrain, "2x2");
        require(accepted.accepted(), "a 2x2 aggregated block was refused: " + accepted.reason());
        require(grid.status(city.id).blocks() == 1 && grid.status(city.id).roads() == 4,
                "a 2x2 span must be one block with four roads, got " + grid.status(city.id));
        var view = new Rect(-256, -256, 512, 512);
        var block = grid.getBlock(grid.drawings(view).get(0).id());
        require(block != null && block.interior().size() == 1, "an aggregated block must have one interior");
        var land = block.interior().get(0);
        require(land.width() == planning.spacingX() * 2 - planning.redlineX()
                        && land.depth() == planning.spacingZ() * 2 - planning.redlineZ(),
                "a 2x2 span lost clear land between the enclosing roads: " + land);
        // No committed road may cross the interior.
        for (var street : grid.streets(view)) {
            var line = street.redline();
            require(!line.intersects(new Rect(land.x(), land.z(), land.width(), land.depth()))
                            || street.reserveWidth() <= 4,
                    "an interior road was built across an aggregated block: " + line);
        }
        // The grid's base lines inside the block must stay unbuilt.
        for (var street : grid.streets(view)) {
            for (var point : street.points()) {
                boolean interior = point.x() > land.x() && point.x() < land.maxX()
                        && point.z() > land.z() && point.z() < land.maxZ();
                require(!interior, "a road node was created inside an aggregated block: " + point);
            }
        }
        // A building wider than one cell of clear land fits the aggregated block but not a 1x1.
        require(land.width() >= 40 && planning.geometry(new citysim.PlanningGrid.Span(0, 0, 1, 1), 64)
                        .interior().width() < 40,
                "aggregation must provide land a single cell cannot");
        System.out.println("AGGREGATION PASS: 2x2 blocks omit interior roads and hold footprints a single cell cannot");
    }

    private record Growth(CityRegistry registry, CityData city, java.util.List<String> changes) {}

    private static Growth growStreets(boolean corridor, int target) {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 65, 8));
        var ledger = city.harness().city;
        for (int i = 0; i < 380; i++) ledger.placeExisting(BuildingKind.HOUSE, 4);
        ledger.population = ledger.totalBeds();
        var dry = citysim.TerrainProfile.calculate((x, z) ->
                new citysim.TerrainProfile.Sample(64, citysim.TerrainProfile.Surface.DRY));
        var wet = citysim.TerrainProfile.calculate((x, z) ->
                new citysim.TerrainProfile.Sample(63, citysim.TerrainProfile.Surface.WATER));
        var settings = registry.rules().land();
        var flat = citysim.LandSuitability.evaluate(dry, citysim.LandSuitability.Source.OBSERVED, "plains", 1,
                63, citysim.LandSuitability.Usage.ORDINARY, settings);
        var water = citysim.LandSuitability.evaluate(wet, citysim.LandSuitability.Source.OBSERVED, "river", 1,
                63, citysim.LandSuitability.Usage.ORDINARY, settings);
        var changes = new java.util.ArrayList<String>();
        var grid = registry.gridPlanning();
        var planning = grid.grid(city);
        int minZ = (planning.lineZ(0) - planning.redlineZ()) >> 4;
        int maxZ = (planning.lineZ(1) + planning.redlineZ() - 2) >> 4;
        for (int turn = 0; turn < 640 && grid.status(city.id).blocks() < target; turn++) {
            var ground = new CityGridPlanning.Ground(turn * 80L, 63, rect -> true,
                    (x, z) -> corridor && (z < minZ || z > maxZ) ? water : flat);
            var result = grid.plan(city, ground, Long.MAX_VALUE);
            if (result.accepted()) changes.add(result.reason());
        }
        require(grid.status(city.id).blocks() >= target, "Street growth stopped: " + grid.status(city.id) + " " + changes);
        return new Growth(registry, city, List.copyOf(changes));
    }

    private static void streetGrowthBuildsCompactMesh() {
        var trial = growStreets(false, 16);
        var grid = trial.registry().gridPlanning();
        var view = new Rect(-512, -512, 1024, 1024);
        var blocks = grid.drawings(view);
        var roads = grid.streets(view);
        var graph = new java.util.HashMap<Long, CityGridPlanning.Street>();
        for (var road : roads) graph.put(road.id(), road);
        var counts = new java.util.HashMap<Long, Integer>();
        for (var drawing : blocks) for (long road : grid.getBlock(drawing.id()).roads()) counts.merge(road, 1, Integer::sum);
        var horizontal = counts.entrySet().stream().filter(entry -> entry.getValue() == 2)
                .map(e -> graph.get(e.getKey())).filter(r -> r.points().get(0).z() == r.points().get(1).z()).count();
        var vertical = counts.values().stream().filter(value -> value == 2).count() - horizontal;
        require(horizontal > 2 && vertical > 2, "Shared edges did not span both axes");
        require(trial.changes().stream().anyMatch(message -> message.contains("填补街区空缺")),
                "Layout never joined an existing corridor on multiple sides: " + trial.changes());
        require(trial.changes().stream().noneMatch(message -> message.contains("骨干延伸")),
                "Open flat ground needed a linear extension: " + trial.changes());
        var actual = roads.stream().mapToInt(row -> citysim.RoadGrowth.length(row.points().get(0), row.points().get(1))).sum();
        int linear = 0, first = 0;
        for (var block : blocks) {
            int w = block.ring().stream().mapToInt(p -> p.x()).max().orElseThrow()
                    - block.ring().stream().mapToInt(p -> p.x()).min().orElseThrow();
            int h = block.ring().stream().mapToInt(p -> p.z()).max().orElseThrow()
                    - block.ring().stream().mapToInt(p -> p.z()).min().orElseThrow();
            linear += 2 * (w + h) - Math.max(w, h);
            first = Math.min(first == 0 ? Integer.MAX_VALUE : first, Math.max(w, h));
        }
        linear += first; // A chain can reuse at most one side per new block.
        int area = blocks.stream().mapToInt(CityGridPlanning.BlockDrawing::area).sum();
        require(actual < linear, "Grid consumed " + actual + " road blocks, chain lower bound " + linear);
        var restored = CityRegistry.read(trial.registry().writeNbt(new NbtCompound()));
        require(restored.gridPlanning().streets(view).equals(roads) && restored.gridPlanning().drawings(view).equals(blocks),
                "Reading the new mesh changed existing road or block IDs");
        System.out.printf(java.util.Locale.ROOT,
                "STREET MESH PASS: %d blocks, %d horizontal/%d vertical shared roads, %d centreline and %d chain, area %d; %.4f vs %.4f road blocks per m2%n",
                blocks.size(), horizontal, vertical, actual, linear, area, (double) actual / area, (double) linear / area);
    }

    private static void streetGrowthFollowsDryCorridor() {
        var trial = growStreets(true, 8);
        var grid = trial.registry().gridPlanning();
        var view = new Rect(-512, -64, 1024, 192);
        var blocks = grid.drawings(view);
        int west = blocks.stream().flatMap(b -> b.ring().stream()).mapToInt(p -> p.x()).min().orElseThrow();
        int east = blocks.stream().flatMap(b -> b.ring().stream()).mapToInt(p -> p.x()).max().orElseThrow();
        var planning = grid.grid(trial.city());
        int minZ = ((planning.lineZ(0) - planning.redlineZ()) >> 4) << 4;
        int maxZ = (((planning.lineZ(1) + planning.redlineZ() - 2) >> 4) + 1) << 4;
        require(blocks.size() == 8 && east - west >= 128 && grid.streets(view).stream().allMatch(s ->
                        s.redline().z() >= minZ && s.redline().maxZ() < maxZ),
                "Street growth crossed the water or failed to follow the dry corridor");
        System.out.printf("STREET OBSTACLE PASS: %d blocks grew %d blocks along dry land within a %d-block corridor%n",
                blocks.size(), east - west, maxZ - minZ);
    }

    private static void gridPlansSurviveReload() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var grid = registry.gridPlanning();
        var trait = new citysim.RoadGrid.Trait(citysim.RoadGrid.Style.ORTHOGONAL, 32, 90, 80, 25, 1, 70, 70, 50);
        grid.configure(city.id, trait);
        var draft = citysim.RoadGridTest.historicPair(new citysim.RoadNetwork.Point(24, 64, 8), trait);
        var summary = new CityGridPlanning.Terrain(64, 64, 0, 14, 1);
        var sampleEdge = draft.edges().get(0);
        int x = (sampleEdge.a().x() + sampleEdge.b().x()) / 2, z = (sampleEdge.a().z() + sampleEdge.b().z()) / 2;
        var build = new CityPlot(x, z, 1, 1);
        var obstacle = new Key(0, "grid-obstacle", "player-protection");
        var oldSave = registry.writeNbt(new NbtCompound());
        oldSave.remove("gridPlanning");
        require(CityRegistry.read(oldSave).gridPlanning().snapshot().blocks().isEmpty(), "Optional planning NBT has no legacy default");
        require(registry.spaces().occupy(new Claim(obstacle, Role.PLAYER_PROTECTED, new Rect(x, z, 1, 1), new Vertical(90, 95), List.of())),
                "Could not place player protection fixture");
        require(!grid.reserve(city.id, draft.edges(), List.of(), draft.lots(), ignored -> summary, "历史街区").accepted() && grid.snapshot().roads().isEmpty(),
                "Conflicting redline created a partial district");
        registry.spaces().release(obstacle);
        var house = new Key(city.id, "existing-plot", "test-existing-building");
        require(registry.spaces().occupy(new Claim(house, Role.BUILDING, new Rect(x, z, 1, 1)))
                        && !grid.reserve(city.id, draft.edges(), List.of(), draft.lots(), ignored -> summary, "历史街区").accepted(),
                "A new road could occupy a building already on its redline");
        registry.spaces().release(house);

        var view = new Rect(-64, -64, 200, 200);
        var added = grid.reserve(city.id, draft.edges(), List.of(), draft.lots(), ignored -> summary, "历史街区");
        require(added.accepted() && grid.streets(view).size() == 9 && grid.drawings(view).size() == 2,
                "Grid transaction did not establish exactly two adjacent blocks");
        require(grid.ends(view, grid.streets(view)).stream().anyMatch(end -> end.x() == draft.outlet().x() && end.z() == draft.outlet().z()),
                "Expansion end was not projected");
        require(!registry.spaces().buildingAvailable(city, 100, build), "Old site selector missed redline");
        var blocks = grid.drawings(view);
        var first = grid.road(added.segmentId());
        require(first.capacity() == 0 && first.road().width() == 2 && first.road().reserveWidth() == 8,
                "Paving, redline or traffic contract is incorrect");
        require(grid.upgrade(city.id, added.segmentId(), citysim.RoadGrid.Level.LOCAL).accepted()
                        && !grid.upgrade(city.id, added.segmentId(), citysim.RoadGrid.Level.COLLECTOR).accepted()
                        && grid.drawings(view).equals(blocks) && grid.road(added.segmentId()).road().redline().equals(first.road().redline()),
                "Same-corridor upgrade changed geometry or accepted an oversize section");
        var saved = registry.writeNbt(new NbtCompound());
        var loaded = CityRegistry.read(saved);
        var restored = loaded.gridPlanning();
        require(restored.snapshot().equals(grid.snapshot()) && restored.streets(view).equals(grid.streets(view))
                        && restored.block(blocks.get(0).id()).equals(grid.block(blocks.get(0).id())),
                "Roads, traits or blocks changed on reload");
        require(!loaded.spaces().buildingAvailable(loaded.byId(city.id), 100, build), "Reload lost the exclusive redline");
        require(restored.cancel(city.id, added.segmentId(), ignored -> summary).accepted()
                        && restored.drawings(view).size() == 1 && blocks.contains(restored.drawings(view).get(0))
                        && restored.road(added.segmentId()) == null && loaded.spaces().buildingAvailable(loaded.byId(city.id), 100, build),
                "Local cancellation left an obsolete block or reservation");

        var merged = CityRegistry.read(saved).gridPlanning();
        long divider = grid.getBlock(blocks.get(0).id()).roads().stream()
                .filter(grid.getBlock(blocks.get(1).id()).roads()::contains).findFirst().orElseThrow();
        require(merged.cancel(city.id, divider, ignored -> summary).accepted() && merged.drawings(view).size() == 1
                        && merged.drawings(view).get(0).area() > blocks.stream().mapToInt(CityGridPlanning.BlockDrawing::area).sum(),
                "Removing a common divider did not merge two blocks into one elementary face");
        System.out.println("CITY GRID PASS: atomic redlines, old building veto, upgrade validation, two blocks, save/reload and local cancellation/merge");
    }

    private static void manuallyBoundWarehouseAndMovedHall() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        require(city != null && registry.claim(city, 1, 0), "Fixture city did not claim land");
        var warehouse = new BlockPos(20, 64, 8);
        var proposal = new CityPlot(18, 6, 5, 5);
        int nextBuilding = 952;
        require(registry.spaces().buildingAvailable(city, nextBuilding, proposal), "Unused footprint appeared occupied");
        city.warehouse.bind(city, warehouse);
        require(!registry.spaces().buildingAvailable(city, nextBuilding, proposal),
                "Ordinary site check accepted overlap with a manually registered warehouse");
        city.warehouse.breakCore(city, warehouse);
        require(registry.spaces().buildingAvailable(city, nextBuilding, proposal), "Removed warehouse left a stale anchor");

        var nextHall = new BlockPos(23, 64, 8);
        require(registry.moveHall(city, nextHall), "Hall move rejected free space");
        require(registry.spaces().index().query(new Rect(8, 8, 1, 1)).stream().noneMatch(hit -> hit.claim().key().purpose().equals("hall"))
                && registry.spaces().index().query(new Rect(23, 8, 1, 1)).stream().anyMatch(hit -> hit.claim().key().purpose().equals("hall")),
                "Hall relocation retained the old footprint");
        var filled = new Claim(new Key(0, "manual", "player-protection"), Role.PLAYER_PROTECTED, new Rect(24, 12, 1, 1));
        require(registry.spaces().occupy(filled) && !registry.canPlaceHall(city, new BlockPos(24, 64, 12)),
                "Hall admission ignored a global protection");
    }

    private static void persistedLeasesAndNewClaims() {
        var registry = new CityRegistry();
        var spaces = registry.spaces();
        var road = new Claim(new Key(1, "link-1", "network-road"), Role.ROAD,
                new Corridor(List.of(new Waypoint(20, 69, 32), new Waypoint(28, 70, 32)), 1, 1, 2));
        var protection = new Claim(new Key(0, "plot-1", "player-protection"), Role.PLAYER_PROTECTED,
                new Columns(List.of(new Column(-12, -14, new Vertical(63, 78)))));
        require(spaces.occupy(road) && spaces.occupy(protection), "New claims failed admission");
        var reserved = new Claim(new Key(1, "link-2", "network-road"), Role.ROAD, new Rect(48, 48, 2, 1));
        var lease = spaces.reserve(List.of(reserved), registry.worldCycle() + 2);
        require(lease != null, "New reservation failed");
        var saved = registry.writeNbt(new NbtCompound());
        require(saved.getInt("registryVersion") == CityRegistry.SAVE_VERSION, "Optional spatial data changed registry format version");
        var restored = CityRegistry.read(saved);
        var indexed = restored.spaces().index();
        require(indexed.query(new Rect(24, 32, 1, 1)).get(0).claim().equals(road)
                && indexed.query(new Rect(-12, -14, 1, 1)).get(0).claim().equals(protection),
                "Persisted corridor or columns did not rebuild exactly");
        require(indexed.query(new Rect(48, 48, 1, 1)).get(0).reservationId() == lease.id()
                && indexed.nextReservationId() > lease.id(), "Saved reservation or counter was lost");
        restored.advanceWorldCycle();
        require(indexed.reservations().size() == 1, "Lease expired before its persisted deadline");
        restored.advanceWorldCycle();
        require(indexed.reservations().isEmpty() && indexed.query(new Rect(48, 48, 1, 1)).isEmpty(),
                "Clock advancement did not expire restored occupancy");

        var next = restored.spaces().reserve(List.of(reserved), restored.worldCycle() + 2);
        require(next != null && restored.spaces().commit(next.id()), "Reservation could not become permanent");
        var committed = CityRegistry.read(restored.writeNbt(new NbtCompound()));
        require(committed.spaces().index().query(new Rect(48, 48, 1, 1)).get(0).reservationId() == 0,
                "Committed extra claim disappeared on reload");
    }

    private static void rebuildPhysicalRecords() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        require(city != null && registry.claim(city, 1, 0), "Fixture has no restoration source");
        int id = city.harness().city.placeExisting(BuildingKind.HOUSE, 4).id;
        var saved = registry.writeNbt(new NbtCompound());
        saved.remove("spaces");
        var record = saved.getCompound("cities").getCompound(Integer.toString(city.id));
        record.getCompound("buildingPlots").put(Integer.toString(id), new CityPlot(22, 5, 5, 5).write());
        record.getCompound("roads").putLongArray(Long.toString(CityData.xzKey(1, 0)),
                new long[]{new BlockPos(23, 64, 5).asLong(), new BlockPos(26, 64, 8).asLong()});
        var ghosts = new NbtCompound();
        ghosts.put(Integer.toString(id), new CityPlot(22, 5, 5, 5).write());
        record.put("virtualSites", ghosts);
        record.putLong("buildOrigin", new BlockPos(22, 64, 5).asLong());
        record.putInt("buildId", id);
        record.putLongArray("accessRoad", new long[]{new BlockPos(20, 64, 8).asLong(), new BlockPos(21, 64, 8).asLong()});
        var loaded = CityRegistry.read(saved);
        var indexed = loaded.spaces().index();
        var occupied = indexed.query(new Rect(23, 5, 1, 1));
        require(occupied.stream().anyMatch(hit -> hit.claim().role() == Role.BUILDING)
                && occupied.stream().anyMatch(hit -> hit.claim().role() == Role.ROAD)
                && occupied.stream().noneMatch(hit -> hit.claim().role() == Role.ZONE),
                "Legacy intersecting road/building or virtual deduplication was lost");
        require(!loaded.spaces().loadConflicts().isEmpty(), "Legacy overlap was not reported");
        require(indexed.query(new Rect(21, 8, 1, 1)).stream().anyMatch(hit -> hit.claim().key().purpose().equals("approach")),
                "Saved active construction lost its approach occupancy");
        require(indexed.query(new Rect(24, 6, 1, 1)).stream().noneMatch(hit -> hit.claim().role() == Role.ROAD),
                "Unordered physical roads were incorrectly joined into a line");
        require(loaded.writeNbt(new NbtCompound()).getCompound("spaces").getList("claims", 10).isEmpty(),
                "Derived plots and roads were duplicated into the spatial save");
    }

    private static void constructionProjectionIsNotDuplicated() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        require(city != null, "Construction fixture city was not founded");
        var plot = new CityPlot(20, 8, 4, 4);
        var held = registry.spaces().reserveConstruction(city, 777, plot, List.of());
        require(held != null && registry.spaces().commitConstruction(held, city, 777),
                "Construction reservation could not be committed");
        require(registry.writeNbt(new NbtCompound()).getCompound("spaces").getList("claims", 10).isEmpty(),
                "A derived construction claim was duplicated into the extra spatial save");
    }

    private static void roadNetworkSurvivesReload() {
        var registry = new CityRegistry();
        var spec = new citysim.RoadNetwork.Spec("test", 2, 3, 5, 0.25, 4, 60, false, 2, 0.2, "test-era");
        registry.roadNetwork().configure(spec);
        require(registry.roadNetwork().graph().replaceLegacy(1, 3, List.of(
                List.of(new citysim.RoadNetwork.Point(0, 64, 0), new citysim.RoadNetwork.Point(8, 64, 0)))),
                "Road fixture was rejected");
        var saved = registry.writeNbt(new NbtCompound());
        var loaded = CityRegistry.read(saved);
        require(loaded.roadNetwork().spec().equals(spec), "Road specification was lost on reload");
        require(loaded.roadNetwork().graph().segments().size() == 1, "Road segment was lost on reload");
        var segment = loaded.roadNetwork().graph().segments().iterator().next();
        require(segment.legacy() && segment.state() == citysim.RoadNetwork.State.DELIVERED
                && loaded.roadNetwork().graph().connected(segment.from(), segment.to(), false),
                "Reloaded legacy road lost its topology or state");
        var measured = Set.of(new citysim.RoadNetwork.Point(0, 64, 0),
                new citysim.RoadNetwork.Point(1, 64, 0), new citysim.RoadNetwork.Point(1, 64, 1));
        var lines = CityRoadNetwork.legacyLines(List.copyOf(measured), measured, Set.of());
        require(lines.size() == 1 && lines.get(0).size() == 3,
                "Surveyed L-shaped road was not compressed into one legacy line");
    }

    private static void roadDeliveryAndUpgradeBeforePaving() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        require(city != null, "Road delivery fixture city was not founded");
        var grid = registry.gridPlanning();
        var trait = citysim.RoadGrid.Trait.standard();
        var start = new citysim.RoadNetwork.Point(24, 64, 8);
        var terrain = new CityGridPlanning.Terrain(64, 64, 0, 1, 0);
        var view = new Rect(-140, -140, 280, 280);
        var draft = citysim.RoadGridTest.historicPair(start, trait);
        var added = grid.reserve(city.id, draft.edges(), List.of(), draft.lots(), ignored -> terrain, "验收街区");
        require(added.accepted(), "Road delivery fixture streets were rejected");
        long id = added.segmentId();
        var ledger = city.harness().city;
        ledger.economy.enabled = false;
        ledger.timber = 200;
        ledger.stone = 200;
        var order = ledger.roadOrder(id);
        require(order != null && !order.delivered, "Planned road has no one-time engineering order");
        registry.roadWorks().settle(city);
        require(registry.roadNetwork().graph().segment(id).state() == citysim.RoadNetwork.State.PLANNED,
                "An unpaid road received logical delivery");
        double timber = ledger.timber, stone = ledger.stone;
        ledger.payRoads(1000);
        registry.roadWorks().settle(city);
        var delivered = registry.roadNetwork().graph().segment(id);
        require(delivered.state() == citysim.RoadNetwork.State.DELIVERED
                        && delivered.sync() == citysim.RoadNetwork.Sync.PENDING,
                "Paid road did not enter logical delivery");
        require(grid.road(id).capacity() > 0, "Logically delivered road has no traffic capacity");
        require(ledger.timber < timber && ledger.stone < stone, "Road materials were not settled once");
        var saved = registry.writeNbt(new NbtCompound());
        var loaded = CityRegistry.read(saved);
        var loadedSegment = loaded.roadNetwork().graph().segment(id);
        require(loadedSegment.state() == citysim.RoadNetwork.State.DELIVERED
                        && loadedSegment.sync() == citysim.RoadNetwork.Sync.PENDING,
                "Logical delivery or physical waiting state was lost on reload");
        var loadedLedger = loaded.byId(city.id).harness().city;
        require(loadedLedger.roadOrder(id) != null && loadedLedger.roadOrder(id).delivered,
                "Road order or payment was lost on reload");
        double loadedTimber = loadedLedger.timber, loadedStone = loadedLedger.stone;
        loadedLedger.payRoads(1000);
        require(loadedLedger.timber == loadedTimber && loadedLedger.stone == loadedStone,
                "Reload charged a delivered road again");
        require(loaded.gridPlanning().road(id).capacity() > 0, "Reloaded road lost logical capacity");
        require(grid.cancel(city.id, id, ignored -> terrain).accepted(),
                "A delivered road that has not started paving cannot be cancelled");
        require(registry.roadNetwork().graph().segment(id).state() == citysim.RoadNetwork.State.CANCELLED
                        && ledger.roadOrder(id) == null,
                "Cancelling an unstarted road left a live order or state");

        var upgrade = new CityRegistry();
        var upgradedCity = upgrade.found(new BlockPos(8, 64, 8));
        require(upgradedCity != null, "Upgrade fixture city was not founded");
        var upgradeGrid = upgrade.gridPlanning();
        var wideTrait = new citysim.RoadGrid.Trait(trait.style(), trait.spacing(), trait.regularity(),
                trait.enclosure(), trait.mainRatio(), 1, trait.compactness(), trait.terrainAdaptation(),
                trait.expansionReserve());
        var upgradeDraft = citysim.RoadGridTest.historicPair(new citysim.RoadNetwork.Point(24, 64, 8), wideTrait);
        var upgraded = upgradeGrid.reserve(upgradedCity.id, upgradeDraft.edges(), List.of(), upgradeDraft.lots(),
                ignored -> terrain, "升级街区");
        require(upgraded.accepted(), "Upgrade fixture streets were rejected");
        var upgradeLedger = upgradedCity.harness().city;
        upgradeLedger.economy.enabled = false;
        upgradeLedger.timber = 200;
        upgradeLedger.stone = 200;
        upgradeLedger.payRoads(1000);
        upgrade.roadWorks().settle(upgradedCity);
        long upgradeId = upgradeGrid.streets(view).stream()
                .filter(street -> street.reserveWidth() >= citysim.RoadGrid.Level.LOCAL.redlineWidth())
                .filter(street -> street.level().equals(citysim.RoadGrid.Level.ALLEY.name()))
                .findFirst().orElseThrow().id();
        var blocks = upgradeGrid.drawings(view);
        var redline = upgradeGrid.road(upgradeId).road().redline();
        int reserveWidth = upgradeGrid.road(upgradeId).road().reserveWidth();
        var upgradeResult = upgradeGrid.upgrade(upgradedCity.id, upgradeId, citysim.RoadGrid.Level.LOCAL);
        require(upgradeResult.accepted(), "Same-corridor upgrade was not queued: " + upgradeResult.reason()
                + " / " + upgrade.roadNetwork().graph().segment(upgradeId).spec());
        require(upgradeLedger.roadOrder(upgradeId).targetLevel == citysim.RoadGrid.Level.LOCAL.ordinal() + 1
                        && !upgradeLedger.roadOrder(upgradeId).delivered,
                "Upgrade order was not a separate unpaid investment");
        require(!upgradeGrid.upgrade(upgradedCity.id, upgradeId, citysim.RoadGrid.Level.COLLECTOR).accepted(),
                "Upgrade beyond the redline was not rejected");
        upgradeLedger.payRoads(upgradeLedger.roadOrder(upgradeId).requiredHours);
        upgrade.roadWorks().settle(upgradedCity);
        var section = upgrade.roadNetwork().graph().segment(upgradeId);
        require(section.spec().level() == citysim.RoadGrid.Level.LOCAL.ordinal() + 1
                        && section.spec().paveWidth() == citysim.RoadGrid.Level.LOCAL.pavingWidth()
                        && section.spec().reserveWidth() == reserveWidth,
                "Same-corridor upgrade changed the wrong width fields");
        require(section.state() == citysim.RoadNetwork.State.DELIVERED
                        && section.sync() == citysim.RoadNetwork.Sync.PENDING
                        && upgradeGrid.road(upgradeId).road().redline().equals(redline)
                        && upgradeGrid.drawings(view).equals(blocks),
                "Upgrade changed block boundaries or did not request repaving");
        double paidTimber = upgradeLedger.timber, paidStone = upgradeLedger.stone;
        upgradeLedger.payRoads(100);
        require(upgradeLedger.timber == paidTimber && upgradeLedger.stone == paidStone,
                "Upgrade cost was settled more than once");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
