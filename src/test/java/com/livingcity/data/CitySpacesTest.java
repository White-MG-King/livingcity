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

public final class CitySpacesTest {
    private CitySpacesTest() {}

    public static void run() {
        manuallyBoundWarehouseAndMovedHall();
        persistedLeasesAndNewClaims();
        rebuildPhysicalRecords();
        System.out.println("CITY SPACES PASS: runtime anchor updates, stable claims, persisted leases and legacy projections");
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

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
