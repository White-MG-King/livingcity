package citysim;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Self-contained acceptance tests for {@link RoadFaces}. */
public final class RoadFacesTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("flat adjacent rectangles produce exactly two faces", RoadFacesTest::flatAdjacent);
        run("dead end does not close and its width-4 redline is deducted", RoadFacesTest::deadEndAndWidthFour);
        run("topology-free crossing cannot close a block", RoadFacesTest::crossingWithoutNode);
        run("coincident coordinates without a shared node cannot close", RoadFacesTest::coordinateOnlyCorner);
        run("L-shaped enclosure", RoadFacesTest::lShape);
        run("narrow usable area is rejected", RoadFacesTest::narrowRejected);
        run("removing one edge leaves the unaffected face", RoadFacesTest::removedEdge);
        run("outer block containing a disconnected loop is rejected", RoadFacesTest::nestedLoop);
        run("duplicate direction cannot form a block", RoadFacesTest::duplicateDirection);
        run("limits are rejected conservatively", RoadFacesTest::limits);
        run("detection is pure and deterministic", RoadFacesTest::deterministic);

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed != 0) System.exit(1);
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable failure) {
            failed++;
            System.out.println("FAIL  " + name);
            failure.printStackTrace(System.out);
        }
    }

    private static void flatAdjacent() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4, e = 5, g = 6;
        RoadNetwork.Segment topLeft = f.edge(a, b, 1, 0, 0, 10, 0);
        RoadNetwork.Segment topRight = f.edge(b, c, 1, 10, 0, 20, 0);
        RoadNetwork.Segment right = f.edge(c, d, 1, 20, 0, 20, 10);
        RoadNetwork.Segment bottomRight = f.edge(d, e, 1, 20, 10, 10, 10);
        RoadNetwork.Segment bottomLeft = f.edge(e, g, 1, 10, 10, 0, 10);
        RoadNetwork.Segment left = f.edge(g, a, 1, 0, 10, 0, 0);
        RoadNetwork.Segment middle = f.edge(b, e, 1, 10, 0, 10, 10);

        List<RoadFaces.Face> faces = RoadFaces.detect(f.roads);
        require(faces.size() == 2, "expected two faces, got " + faces.size());
        for (RoadFaces.Face face : faces) {
            checkFace(face);
            require(face.area() == 81, "each 10x10 block has 81 usable cells, got " + face.area());
            require(interiorArea(face) == 81, "interior rectangles must sum to area");
        }

        Set<Long> leftRoads = Set.of(topLeft.id(), bottomLeft.id(), left.id(), middle.id());
        Set<Long> rightRoads = Set.of(topRight.id(), right.id(), bottomRight.id(), middle.id());
        require(faces.stream().anyMatch(face -> Set.copyOf(face.roads()).equals(leftRoads)),
                "left face road set");
        require(faces.stream().anyMatch(face -> Set.copyOf(face.roads()).equals(rightRoads)),
                "right face road set");
    }

    private static void deadEndAndWidthFour() {
        Fixture f = new Fixture();
        long a = 1, t = 2, b = 3, c = 4, d = 5, e = 6;
        f.edge(a, t, 1, 0, 0, 10, 0);
        f.edge(t, b, 1, 10, 0, 20, 0);
        f.edge(b, c, 1, 20, 0, 20, 20);
        f.edge(c, d, 1, 20, 20, 0, 20);
        f.edge(d, a, 1, 0, 20, 0, 0);
        RoadNetwork.Segment dead = f.edge(t, e, 4, 10, 0, 10, 10);

        List<RoadFaces.Face> faces = RoadFaces.detect(f.roads);
        require(faces.size() == 1, "dead end must not create an extra face");
        RoadFaces.Face face = faces.get(0);
        checkFace(face);
        require(!face.roads().contains(dead.id()), "dead-end road does not participate in the ring");
        require(face.area() == 313, "361 interior cells minus 4x12 redline, got " + face.area());
        require(interiorArea(face) == 313, "interior rectangles must sum to area");

        int row = 0;
        for (int x = 1; x <= 19; x++) if (freeAt(face, x, 5)) row++;
        require(row == 15, "width 4 removes exactly four cells from a 19-cell row, got " + row);
        for (int x = 9; x <= 12; x++) require(!freeAt(face, x, 5), "redline cell " + x + ",5");
        require(freeAt(face, 8, 5) && freeAt(face, 13, 5), "cells beside the redline stay usable");
        require(freeAt(face, 10, 13), "row below the dead end is usable");
        require(RoadFaces.detect(List.of(dead)).isEmpty(), "a lone dead-end road encloses nothing");
    }

    private static void crossingWithoutNode() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4, x = 10, y = 11;
        f.edge(a, b, 1, 0, 0, 20, 0);
        f.edge(b, c, 1, 20, 0, 20, 20);
        f.edge(c, d, 1, 20, 20, 0, 20);
        f.edge(d, a, 1, 0, 20, 0, 0);
        f.edge(x, y, 1, -5, 10, 25, 10);

        require(RoadFaces.detect(f.roads).isEmpty(),
                "a crossing road with no shared node must invalidate the apparent closure");
    }

    private static void coordinateOnlyCorner() {
        Fixture f = new Fixture();
        long a = 1, b1 = 2, b2 = 3, c = 4, d = 5;
        f.edge(a, b1, 1, 0, 0, 20, 0);
        f.edge(b2, c, 1, 20, 0, 20, 20);
        f.edge(c, d, 1, 20, 20, 0, 20);
        f.edge(d, a, 1, 0, 20, 0, 0);

        require(RoadFaces.detect(f.roads).isEmpty(),
                "coincident corners with different node IDs are not topological connections");
    }

    private static void lShape() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4, e = 5, g = 6;
        f.edge(a, b, 1, 0, 0, 20, 0);
        f.edge(b, c, 1, 20, 0, 20, 10);
        f.edge(c, d, 1, 20, 10, 10, 10);
        f.edge(d, e, 1, 10, 10, 10, 20);
        f.edge(e, g, 1, 10, 20, 0, 20);
        f.edge(g, a, 1, 0, 20, 0, 0);

        List<RoadFaces.Face> faces = RoadFaces.detect(f.roads);
        require(faces.size() == 1, "expected one L-shaped face");
        RoadFaces.Face face = faces.get(0);
        checkFace(face);
        require(face.area() == 261, "L-shape usable cells, got " + face.area());
        require(interiorArea(face) == 261, "interior rectangles must sum to area");
        require(face.roads().size() == 6, "all six sides participate");

        List<RoadNetwork.Point> expected = List.of(
                point(0, 0), point(20, 0), point(20, 10),
                point(10, 10), point(10, 20), point(0, 20));
        require(face.ring().equals(expected), "canonical L ring was " + face.ring());
        require(freeAt(face, 5, 10), "the concave waist cell is inside");
        require(!freeAt(face, 15, 10), "the notch boundary is not usable");
        require(!freeAt(face, 5, 0), "the boundary is not usable");
    }

    private static void narrowRejected() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4;
        f.edge(a, b, 1, 0, 0, 20, 0);
        f.edge(b, c, 1, 20, 0, 20, 3);
        f.edge(c, d, 1, 20, 3, 0, 3);
        f.edge(d, a, 1, 0, 3, 0, 0);

        require(RoadFaces.detect(f.roads).isEmpty(),
                "a 19 by 2 usable strip is below the minimum usable area");
    }

    private static void removedEdge() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4, e = 5, g = 6;
        RoadNetwork.Segment topLeft = f.edge(a, b, 1, 0, 0, 10, 0);
        f.edge(b, c, 1, 10, 0, 20, 0);
        RoadNetwork.Segment bottomRight = f.edge(d, e, 1, 20, 10, 10, 10);
        RoadNetwork.Segment bottomLeft = f.edge(e, g, 1, 10, 10, 0, 10);
        RoadNetwork.Segment left = f.edge(g, a, 1, 0, 10, 0, 0);
        RoadNetwork.Segment middle = f.edge(b, e, 1, 10, 0, 10, 10);
        // The right side is intentionally absent.

        List<RoadFaces.Face> faces = RoadFaces.detect(f.roads);
        require(faces.size() == 1, "only the untouched left face survives");
        RoadFaces.Face face = faces.get(0);
        checkFace(face);
        require(face.area() == 81, "left face still has 81 usable cells");
        require(Set.copyOf(face.roads()).equals(
                        Set.of(topLeft.id(), bottomLeft.id(), left.id(), middle.id())),
                "unaffected left road set");
        require(!face.roads().contains(bottomRight.id()), "open right side is not enclosed");
    }

    private static void nestedLoop() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4;
        long e = 5, g = 6, h = 7, i = 8;
        f.edge(a, b, 1, 0, 0, 30, 0);
        f.edge(b, c, 1, 30, 0, 30, 30);
        f.edge(c, d, 1, 30, 30, 0, 30);
        f.edge(d, a, 1, 0, 30, 0, 0);
        List<RoadNetwork.Segment> inner = List.of(
                f.edge(e, g, 1, 10, 10, 20, 10),
                f.edge(g, h, 1, 20, 10, 20, 20),
                f.edge(h, i, 1, 20, 20, 10, 20),
                f.edge(i, e, 1, 10, 20, 10, 10));

        List<RoadFaces.Face> faces = RoadFaces.detect(f.roads);
        require(faces.size() == 1, "the enclosing outer block must be withheld");
        RoadFaces.Face face = faces.get(0);
        checkFace(face);
        require(face.area() == 81, "inner block usable area");
        require(Set.copyOf(face.roads()).equals(
                        Set.of(inner.get(0).id(), inner.get(1).id(), inner.get(2).id(), inner.get(3).id())),
                "only the inner ring roads are reported");
        require(face.ring().get(0).x() == 10 && face.ring().get(0).z() == 10,
                "inner ring is kept");
    }

    private static void duplicateDirection() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4;
        f.edge(a, b, 1, 0, 0, 20, 0);
        f.edge(a, b, 1, 0, 0, 20, 0);
        f.edge(b, c, 1, 20, 0, 20, 20);
        f.edge(c, d, 1, 20, 20, 0, 20);
        f.edge(d, a, 1, 0, 20, 0, 0);

        require(RoadFaces.detect(f.roads).isEmpty(),
                "overlapping duplicate directions must not produce a block");
    }

    private static void limits() {
        Fixture big = new Fixture();
        big.edge(1, 2, 1, 0, 0, 170, 0);
        big.edge(2, 3, 1, 170, 0, 170, 170);
        big.edge(3, 4, 1, 170, 170, 0, 170);
        big.edge(4, 1, 1, 0, 170, 0, 0);
        require(RoadFaces.detect(big.roads).isEmpty(), "a 170 by 170 ring exceeds the span limit");

        Fixture many = new Fixture();
        for (int i = 0; i < RoadFaces.MAX_ROADS + 1; i++) {
            many.edge(1000L + i * 2L, 1001L + i * 2L, 1, i * 2, 0, i * 2 + 1, 0);
        }
        require(RoadFaces.detect(many.roads).isEmpty(), "more than 128 roads is over the limit");
    }

    private static void deterministic() {
        Fixture f = new Fixture();
        long a = 1, b = 2, c = 3, d = 4, e = 5, g = 6;
        f.edge(a, b, 1, 0, 0, 10, 0);
        f.edge(b, c, 1, 10, 0, 20, 0);
        f.edge(c, d, 1, 20, 0, 20, 10);
        f.edge(d, e, 1, 20, 10, 10, 10);
        f.edge(e, g, 1, 10, 10, 0, 10);
        f.edge(g, a, 1, 0, 10, 0, 0);
        f.edge(b, e, 1, 10, 0, 10, 10);

        List<RoadFaces.Face> first = RoadFaces.detect(f.roads);
        List<RoadFaces.Face> second = RoadFaces.detect(new ArrayList<>(f.roads));
        List<RoadNetwork.Segment> reversed = new ArrayList<>(f.roads);
        reversed.sort(Comparator.comparingLong(RoadNetwork.Segment::id).reversed());
        List<RoadFaces.Face> third = RoadFaces.detect(reversed);

        require(first.equals(second), "repeated calls are equal");
        require(first.equals(third), "input order does not change the result");
    }

    private static RoadNetwork.Point point(int x, int z) {
        return new RoadNetwork.Point(x, 0, z);
    }

    private static RoadNetwork.Spec spec(int width) {
        return new RoadNetwork.Spec("test", 1, 1, width, 1.0, 0, 32, true, 1.0, 0.0, "test");
    }

    private static final class Fixture {
        private long nextRoad = 1;
        private final List<RoadNetwork.Segment> roads = new ArrayList<>();

        private RoadNetwork.Segment edge(long from, long to, int width, int... coordinates) {
            if (coordinates.length < 4 || (coordinates.length & 1) != 0) {
                throw new IllegalArgumentException("points");
            }
            List<RoadNetwork.Point> points = new ArrayList<>();
            for (int i = 0; i < coordinates.length; i += 2) {
                points.add(new RoadNetwork.Point(coordinates[i], 0, coordinates[i + 1]));
            }
            RoadNetwork.Segment segment = new RoadNetwork.Segment(nextRoad++, 1, from, to,
                    spec(width), points, RoadNetwork.State.DELIVERED, RoadNetwork.Sync.BUILT,
                    false, 0);
            roads.add(segment);
            return segment;
        }
    }

    private static void checkFace(RoadFaces.Face face) {
        require(face != null && !face.ring().isEmpty(), "face and ring");
        require(!face.ring().get(0).equals(face.ring().get(face.ring().size() - 1)),
                "ring must not repeat its closing endpoint");
        require(new HashSet<>(face.ring()).size() == face.ring().size(), "ring vertices are unique");
        require(!face.roads().isEmpty(), "face reports at least one road");
        require(new HashSet<>(face.roads()).size() == face.roads().size(), "road IDs are distinct");
        for (int i = 1; i < face.roads().size(); i++) {
            require(face.roads().get(i - 1) < face.roads().get(i), "road IDs are sorted");
        }
        require(!face.interior().isEmpty(), "face has usable rectangles");
        for (SpatialIndex.Rect rectangle : face.interior()) {
            require(rectangle.width() > 0 && rectangle.depth() > 0, "positive rectangle");
        }
        for (int i = 0; i < face.interior().size(); i++) {
            for (int j = i + 1; j < face.interior().size(); j++) {
                require(!face.interior().get(i).intersects(face.interior().get(j)),
                        "interior rectangles do not overlap");
            }
        }
        require(interiorArea(face) == face.area(), "interior rectangles exactly cover the area");
    }

    private static long interiorArea(RoadFaces.Face face) {
        long area = 0;
        for (SpatialIndex.Rect rectangle : face.interior()) {
            area += (long) rectangle.width() * rectangle.depth();
        }
        return area;
    }

    private static boolean freeAt(RoadFaces.Face face, int x, int z) {
        for (SpatialIndex.Rect rectangle : face.interior()) {
            if (rectangle.contains(x, z)) return true;
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
