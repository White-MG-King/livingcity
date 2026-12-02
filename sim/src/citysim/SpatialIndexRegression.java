package citysim;

import citysim.SpatialIndex.Claim;
import citysim.SpatialIndex.Column;
import citysim.SpatialIndex.Columns;
import citysim.SpatialIndex.Corridor;
import citysim.SpatialIndex.Junction;
import citysim.SpatialIndex.Key;
import citysim.SpatialIndex.Rect;
import citysim.SpatialIndex.Role;
import citysim.SpatialIndex.Vertical;
import citysim.SpatialIndex.Waypoint;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class SpatialIndexRegression {
    private SpatialIndexRegression() {}

    public static void main(String[] args) {
        run();
        if (args.length != 0 && args[0].equals("--benchmark")) benchmark();
    }

    public static void run() {
        footprintsAndRestore();
        corridorsAndJunctions();
        reservationLifecycle();
        concurrentReservation();
        System.out.println("SPATIAL INDEX PASS: exact geometry, bounds, road junctions, legacy restore, atomic leases and concurrency");
    }

    private static void footprintsAndRestore() {
        var index = new SpatialIndex();
        var lot = new Rect(-17, -1, 3, 2);
        var territory = claim(1, "a", Role.TERRITORY, new Rect(-32, -16, 32, 32));
        var zone = claim(1, "b", Role.ZONE, lot);
        var building = claim(1, "c", Role.BUILDING, lot);
        require(index.occupy(List.of(territory, zone, building)), "Territory/zone could not contain a building");
        var protective = claim(2, "d", Role.PLAYER_PROTECTED, new Rect(-15, 0, 3, 1));
        var checks = index.restore(protective);
        require(checks.conflicts().size() == 1, "Legacy overlap was not diagnosed");
        var crossing = index.query(new Rect(-15, 0, 1, 1));
        require(crossing.stream().map(hit -> hit.claim().key()).toList()
                .equals(List.of(territory.key(), zone.key(), building.key(), protective.key())), "Stable query lost overlapping claims");
        require(index.query(new Rect(-18, 0, 1, 1)).size() == 1, "Query used a bucket as a footprint");
        require(index.query(new Rect(-17, -1, 1, 1)).size() == 3, "Negative bucket boundary was lost");
        require(index.release(building.key()) && index.query(new Rect(-15, 0, 1, 1)).size() == 3,
                "Release removed other claims or leaked released geometry");
        var atWorldEdge = claim(3, "e", Role.BUILDING, new Rect(Integer.MAX_VALUE, Integer.MIN_VALUE, 1, 1));
        require(index.occupy(atWorldEdge) && index.query((Rect) atWorldEdge.shape()).size() == 1,
                "Extreme block coordinates overflowed chunk calculations");
    }

    private static void corridorsAndJunctions() {
        var index = new SpatialIndex();
        var horizontal = new Corridor(List.of(new Waypoint(-4, 64, 0), new Waypoint(4, 64, 0)), 0);
        var vertical = new Corridor(List.of(new Waypoint(0, 64, -4), new Waypoint(0, 64, 4)), 0);
        var junction = new Junction("intersection", new Rect(0, 0, 1, 1), 64);
        require(index.occupy(road("west", horizontal, List.of(junction))), "First road was rejected");
        require(!index.occupy(road("north", vertical, List.of())), "Roads crossed without a common junction");
        require(index.occupy(road("north", vertical, List.of(junction))), "Common aligned junction was rejected");
        require(!index.occupy(road("parallel", horizontal, List.of(junction))),
                "One permitted junction hid collision elsewhere in the corridors");
        var bridge = new Corridor(List.of(new Waypoint(0, 71, -4), new Waypoint(0, 71, 4)), 0, 1, 2);
        require(index.occupy(road("bridge", bridge, List.of())), "Separate vertical intervals could not cross");
        var ramp = new Corridor(List.of(new Waypoint(-4, 70, 6), new Waypoint(4, 78, 6)), 0);
        require(index.occupy(road("ramp", ramp, List.of())), "Graded corridor was rejected");
        require(index.query(new Rect(0, 6, 1, 1), new Vertical(74, 74)).size() == 1
                && index.query(new Rect(0, 6, 1, 1), new Vertical(73, 73)).isEmpty(), "Corridor lost its local deck elevation");
        var diagonal = new Corridor(List.of(new Waypoint(20, 64, 20), new Waypoint(23, 64, 23)), 0);
        require(index.occupy(road("diagonal", diagonal, List.of()))
                && !index.query(new Rect(21, 20, 1, 1)).isEmpty()
                && index.query(new Rect(23, 20, 1, 1)).isEmpty(), "Diagonal geometry missed touched cells or used its bounds");
        var saved = new Columns(List.of(new Column(new Waypoint(35, 64, -1)), new Column(new Waypoint(35, 64, 3))));
        require(index.occupy(road("surveyed", saved, List.of())) && index.query(new Rect(35, 1, 1, 1)).isEmpty(),
                "Unordered surveyed road columns invented a connection");
    }

    private static void reservationLifecycle() {
        var index = new SpatialIndex();
        var first = claim(1, "one", Role.BUILDING, new Rect(0, 0, 4, 4));
        var second = claim(2, "two", Role.BUILDING, new Rect(2, 2, 4, 4));
        var remote = claim(2, "remote", Role.BUILDING, new Rect(48, 48, 4, 4));
        require(index.reserve(List.of(first, second), 0, 5) == null && index.query((Rect) first.shape()).isEmpty(),
                "Self-conflicting group partially reserved");
        var lease = index.reserve(List.of(first, remote), 0, 5);
        require(lease != null && index.query((Rect) remote.shape()).get(0).reservationId() == lease.id(),
                "Batch reservation did not hold all areas");
        require(!index.check(second).available() && !index.occupy(List.of(second, remote)),
                "Other projects could enter a reservation");
        require(index.expire(4) == 0 && index.expire(5) == 1 && index.query((Rect) remote.shape()).isEmpty(),
                "Expired reservation left bucket entries");
        var next = index.reserve(List.of(first, remote), 6, 10);
        require(next != null && next.id() > lease.id(), "Reservation counter was reused");
        index.restore(claim(3, "player", Role.PLAYER_PROTECTED, new Rect(3, 3, 1, 1)));
        require(!index.commit(next.id(), 7) && index.query((Rect) remote.shape()).get(0).reservationId() == next.id(),
                "Failed commit discarded an untouched reservation");
        require(index.cancel(next.id()) && index.query((Rect) remote.shape()).isEmpty(), "Cancel leaked a second footprint");

        var saved = new SpatialIndex();
        saved.restoreNextReservationId(100);
        var persistent = new SpatialIndex.Reservation(98, 15, List.of(remote));
        require(saved.restoreReservation(persistent, 7).available() && saved.commit(98, 8), "Saved reservation could not commit");
        require(saved.query((Rect) remote.shape()).get(0).reservationId() == 0, "Commit did not become permanent occupancy");
        require(saved.nextReservationId() == 100, "Restoring old leases lowered the persisted counter");
    }

    private static void concurrentReservation() {
        var index = new SpatialIndex();
        var workers = Executors.newFixedThreadPool(2);
        var go = new CountDownLatch(1);
        try {
            var a = workers.submit(() -> {
                require(go.await(5, TimeUnit.SECONDS), "Could not synchronize reservation");
                return index.reserve(List.of(claim(1, "a", Role.BUILDING, new Rect(0, 0, 7, 7))), 1, 9);
            });
            var b = workers.submit(() -> {
                require(go.await(5, TimeUnit.SECONDS), "Could not synchronize reservation");
                return index.reserve(List.of(claim(2, "b", Role.BUILDING, new Rect(3, 1, 7, 7))), 1, 9);
            });
            go.countDown();
            require((a.get(5, TimeUnit.SECONDS) == null) != (b.get(5, TimeUnit.SECONDS) == null),
                    "Concurrent conflicting projects both acquired or both lost");
        } catch (Exception failure) {
            throw new AssertionError("Concurrent spatial test failed", failure);
        } finally {
            workers.shutdownNow();
        }
    }

    private static void benchmark() {
        final int side = 192, reads = 30_000;
        var index = new SpatialIndex();
        long begin = System.nanoTime();
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                index.restore(claim(1, x + "," + z, Role.BUILDING, new Rect(x * 16 - 1536, z * 16 - 1536, 8, 8)));
            }
        }
        double buildMillis = (System.nanoTime() - begin) / 1_000_000.0;
        long matches = 0;
        begin = System.nanoTime();
        for (int i = 0; i < reads; i++) {
            int x = (i * 31) % side, z = (i * 73) % side;
            matches += index.query(new Rect(x * 16 - 1536, z * 16 - 1536, 8, 8)).size();
        }
        double lookupMillis = (System.nanoTime() - begin) / 1_000_000.0;
        require(matches == reads, "Grid benchmark returned wrong exact results");
        System.out.printf(java.util.Locale.ROOT, "SPATIAL GRID: %,d footprints built in %.1f ms, %,d point-window queries in %.1f ms (%.0f queries/s)%n",
                side * side, buildMillis, reads, lookupMillis, reads * 1000 / lookupMillis);
    }

    private static Claim road(String reference, SpatialIndex.Shape shape, List<Junction> junctions) {
        return new Claim(new Key(1, reference, "road"), Role.ROAD, shape, Vertical.ALL, junctions);
    }

    private static Claim claim(int city, String reference, Role role, Rect shape) {
        return new Claim(new Key(city, reference, role.name()), role, shape);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
