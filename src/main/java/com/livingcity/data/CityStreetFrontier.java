package com.livingcity.data;

import citysim.RoadNetwork;
import citysim.RoadNetwork.Direction;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Segment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

/** Derived open block sides, ranked by distance to the town centre separately for each bearing. */
final class CityStreetFrontier {
    record Side(long block, long road, Direction outward, long distance) {}
    private static final Comparator<Side> ORDER = Comparator.comparingLong(Side::distance)
            .thenComparingLong(Side::road).thenComparingLong(Side::block);
    private final Map<Long, List<Side>> byRoad = new HashMap<>();
    private final Map<Direction, NavigableSet<Side>> open = new EnumMap<>(Direction.class);
    private final Map<Direction, Side> cursor = new EnumMap<>(Direction.class);

    CityStreetFrontier() {
        for (var dir : Direction.values()) open.put(dir, new TreeSet<>(ORDER));
    }

    void add(CityGridPlanning.Block block, Point hall, RoadNetwork graph) {
        var ring = block.ring();
        var origin = ring.get(0);
        long area = 0;
        for (int i = 0; i < ring.size(); i++) {
            var a = ring.get(i);
            var b = ring.get((i + 1) % ring.size());
            area += (long) (a.x() - origin.x()) * (b.z() - origin.z()) - (long) (a.z() - origin.z()) * (b.x() - origin.x());
        }
        for (long id : block.roads()) {
            var road = graph.segment(id);
            if (road == null) continue;
            var direction = outward(road, ring, area > 0 ? 1 : -1);
            if (direction == null) continue;
            var a = road.points().get(0);
            var b = road.points().get(1);
            long dx = (long) a.x() + b.x() - 2L * hall.x();
            long dz = (long) a.z() + b.z() - 2L * hall.z();
            update(id, new Side(block.id(), id, direction, dx * dx + dz * dz), -1, true);
        }
    }

    void remove(CityGridPlanning.Block block, long withdrawn) {
        for (long road : block.roads()) update(road, null, block.id(), road != withdrawn);
    }

    private void update(long road, Side addition, long removed, boolean exists) {
        var sides = byRoad.computeIfAbsent(road, ignored -> new ArrayList<>(2));
        if (sides.size() == 1) open.get(sides.get(0).outward()).remove(sides.get(0));
        if (addition != null) sides.add(addition);
        else sides.removeIf(side -> side.block() == removed);
        if (exists && sides.size() == 1) open.get(sides.get(0).outward()).add(sides.get(0));
        if (sides.isEmpty()) byRoad.remove(road);
    }

    List<Side> batch(int perDirection) {
        var rows = new ArrayList<Side>(perDirection * 4);
        for (var dir : Direction.values()) {
            var choices = open.get(dir);
            if (choices.isEmpty()) continue;
            var start = cursor.get(dir);
            Side next = start == null ? choices.first() : choices.higher(start);
            for (int i = 0; i < Math.min(perDirection, choices.size()); i++) {
                if (next == null) next = choices.first();
                rows.add(next);
                cursor.put(dir, next);
                next = choices.higher(next);
            }
        }
        return List.copyOf(rows);
    }

    void preferCentre() { cursor.clear(); }

    private static Direction outward(Segment road, List<Point> ring, int winding) {
        if (road.points().size() != 2) return null;
        var p = road.points().get(0);
        var q = road.points().get(1);
        for (int i = 0; i < ring.size(); i++) {
            var a = ring.get(i);
            var b = ring.get((i + 1) % ring.size());
            if (!onSide(a, b, p) || !onSide(a, b, q)) continue;
            int dx = winding * Integer.signum(b.z() - a.z());
            int dz = -winding * Integer.signum(b.x() - a.x());
            for (var direction : Direction.values()) {
                if (direction.dx == dx && direction.dz == dz) return direction;
            }
        }
        return null;
    }

    private static boolean onSide(Point a, Point b, Point p) {
        if (a.y() != p.y() || b.y() != p.y()) return false;
        if (a.x() == b.x()) return p.x() == a.x() && p.z() >= Math.min(a.z(), b.z()) && p.z() <= Math.max(a.z(), b.z());
        return a.z() == b.z() && p.z() == a.z() && p.x() >= Math.min(a.x(), b.x()) && p.x() <= Math.max(a.x(), b.x());
    }
}
