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
        System.out.println("CITY SPACES PASS: runtime anchor updates, stable claims, persisted leases, road graph and legacy projections");
    }

    private static void gridPlansSurviveReload() {
        var registry = new CityRegistry();
        var city = registry.found(new BlockPos(8, 64, 8));
        var grid = registry.gridPlanning();
        var trait = new citysim.RoadGrid.Trait(citysim.RoadGrid.Style.ORTHOGONAL, 32, 90, 80, 25, 1, 70, 70, 50);
        grid.configure(city.id, trait);
        var draft = citysim.RoadGrid.draft(new citysim.RoadNetwork.Point(24, 64, 8), citysim.RoadNetwork.Direction.EAST, trait, 32, true);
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
        require(!grid.reserveDistrict(city.id, draft, summary).accepted() && grid.snapshot().roads().isEmpty(),
                "Conflicting redline created a partial district");
        registry.spaces().release(obstacle);
        var house = new Key(city.id, "existing-plot", "test-existing-building");
        require(registry.spaces().occupy(new Claim(house, Role.BUILDING, new Rect(x, z, 1, 1)))
                        && !grid.reserveDistrict(city.id, draft, summary).accepted(),
                "A new road could occupy a building already on its redline");
        registry.spaces().release(house);

        var view = new Rect(-64, -64, 200, 200);
        var added = grid.reserveDistrict(city.id, draft, summary);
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
        record.getCompound("virtualSites").put(Integer.toString(id), new CityPlot(22, 5, 5, 5).write());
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

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
