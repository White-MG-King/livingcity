package citysim;

import citysim.RoadGrid.Edge;
import citysim.RoadNetwork.Direction;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Segment;
import citysim.RoadNetwork.Spec;
import citysim.SpatialIndex.Rect;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Local level street geometry. Existing segments retain their IDs and redlines. */
public final class RoadGrowth {
    public static final int MIN_SIDE = 16;
    public static final int MAX_SIDE = 64;
    private static final int MAX_NEW_EDGES = 8;

    public enum Form { FIRST_BLOCK, EDGE, INFILL, LINK, BACKBONE }

    public record Patch(Form form, List<Edge> added, List<Segment> reused, Rect land, double linkSaving) {
        public Patch {
            added = List.copyOf(added);
            reused = List.copyOf(reused);
        }
    }

    private RoadGrowth() {}

    public static int length(Point a, Point b) { return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z()); }
    public static Point move(Point a, Direction d, int length) {
        return new Point(a.x() + d.dx * length, a.y(), a.z() + d.dz * length);
    }

    /** The anchor is an existing legal junction or a town hall approach. */
    public static Patch seed(Point anchor, Direction outward, int width, int depth, int approach,
                             boolean first, boolean left, Spec street, Spec stem) {
        if (!validSize(width) || !validSize(depth) || approach < 0 || approach > MAX_SIDE
                || !safe(anchor)) return null;
        Direction transverse = Direction.values()[(outward.ordinal() + (left ? 3 : 1)) % 4];
        var corner = move(anchor, outward, approach);
        var next = move(corner, transverse, width);
        var patch = rectangle(corner, next, outward, depth, street, List.of());
        if (patch == null) return null;
        var added = new ArrayList<>(patch.added());
        if (approach > 0) added.add(new Edge(anchor, corner, stem));
        return new Patch(first ? Form.FIRST_BLOCK : Form.BACKBONE, added, List.of(), patch.land(), 0);
    }

    /** Close a rectangle from its base, reusing exact or chained level roads on each side. */
    public static Patch rectangle(Point a, Point b, Direction outward, int depth, Spec street, List<Segment> local) {
        boolean horizontal = a.z() == b.z() && a.x() != b.x();
        if (!safe(a) || !safe(b) || a.y() != b.y() || !(horizontal && outward.dx == 0 || a.x() == b.x() && a.z() != b.z() && outward.dz == 0)
                || !validSize(Math.abs((long) a.x() - b.x()) + Math.abs((long) a.z() - b.z()))
                || !validSize(depth)) return null;
        Point c = move(a, outward, depth), d = move(b, outward, depth);
        int west = Math.min(a.x(), d.x()), east = Math.max(a.x(), d.x());
        int north = Math.min(a.z(), d.z()), south = Math.max(a.z(), d.z());
        var nw = new Point(west, a.y(), north);
        var ne = new Point(east, a.y(), north);
        var sw = new Point(west, a.y(), south);
        var se = new Point(east, a.y(), south);
        var added = new ArrayList<Edge>();
        var reused = new LinkedHashSet<Segment>();
        int[] inset = new int[4];
        boolean[] sharedSide = new boolean[4];
        if (!side(nw, ne, street, local, added, reused, inset, sharedSide, 0)
                || !side(ne, se, street, local, added, reused, inset, sharedSide, 1)
                || !side(sw, se, street, local, added, reused, inset, sharedSide, 2)
                || !side(nw, sw, street, local, added, reused, inset, sharedSide, 3)
                || added.size() > MAX_NEW_EDGES) return null;
        int x = west + inset[3] + 1, z = north + inset[0] + 1;
        int width = east - inset[1] - x, height = south - inset[2] - z;
        if (width < 8 || height < 8) return null;
        int shared = 0;
        for (boolean sharedWall : sharedSide) if (sharedWall) shared++;
        Form form = shared == 0 ? Form.FIRST_BLOCK : shared == 1 ? Form.EDGE : Form.INFILL;
        return new Patch(form, added, List.copyOf(reused), new Rect(x, z, width, height), 0);
    }

    private static boolean validSize(long value) { return value >= MIN_SIDE && value <= MAX_SIDE; }

    private static boolean safe(Point point) {
        int margin = 3 * MAX_SIDE;
        return Math.abs((long) point.x()) < (long) Integer.MAX_VALUE - margin
                && Math.abs((long) point.z()) < (long) Integer.MAX_VALUE - margin;
    }

    private static boolean side(Point a, Point b, Spec spec, List<Segment> local, List<Edge> added,
                                Set<Segment> reused, int[] inset, boolean[] sharedSide, int wall) {
        boolean horizontal = a.z() == b.z();
        int start = axis(a, horizontal), end = axis(b, horizontal), line = axis(a, !horizontal);
        var intervals = new ArrayList<Segment>();
        for (var road : local) {
            var points = road.points();
            if (points.size() != 2) continue;
            var p = points.get(0);
            var q = points.get(1);
            if (p.y() != a.y() || q.y() != a.y() || axis(p, !horizontal) != line || axis(q, !horizontal) != line) continue;
            int low = Math.min(axis(p, horizontal), axis(q, horizontal));
            int high = Math.max(axis(p, horizontal), axis(q, horizontal));
            if (low >= end || high <= start) continue;
            // A corner inside a segment would require splitting its saved ID and redline.
            if (low < start || high > end) return false;
            intervals.add(road);
        }
        intervals.sort(Comparator.comparingInt(road -> Math.min(axis(road.points().get(0), horizontal),
                axis(road.points().get(1), horizontal))));
        Point cursor = a;
        for (var road : intervals) {
            var p = road.points().get(0);
            var q = road.points().get(1);
            if (axis(p, horizontal) > axis(q, horizontal)) { var swap = p; p = q; q = swap; }
            if (axis(cursor, horizontal) > axis(p, horizontal)) return false;
            if (!cursor.equals(p)) add(cursor, p, spec, added, inset, wall);
            reused.add(road);
            sharedSide[wall] = true;
            inset[wall] = Math.max(inset[wall], inset(road.spec(), wall));
            cursor = q;
        }
        if (!cursor.equals(b)) add(cursor, b, spec, added, inset, wall);
        return true;
    }

    private static void add(Point from, Point to, Spec spec, List<Edge> added, int[] inset, int wall) {
        added.add(new Edge(from, to, spec));
        inset[wall] = Math.max(inset[wall], inset(spec, wall));
    }

    private static int inset(Spec spec, int wall) {
        return wall == 0 || wall == 3 ? spec.reserveWidth() / 2 : (spec.reserveWidth() - 1) / 2;
    }

    private static int axis(Point p, boolean horizontal) { return horizontal ? p.x() : p.z(); }
}
