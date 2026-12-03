package citysim;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Detects orthogonal blocks enclosed by a selected, consistent set of roads.
 *
 * <p>Only the segment geometry and endpoint node IDs are used for topology.
 * Intermediate control points belong to their own segment. A bounded face is
 * traced with directed half-edges; the usable land is the integer-cell raster
 * strictly inside the ring after removing every supplied road's redline.</p>
 */
public final class RoadFaces {
    public static final int MAX_ROADS = 128;
    public static final int MAX_SPAN = 160;
    public static final int MIN_AREA = 64;

    private static final int MAX_EDGES = 512;

    public record Face(List<RoadNetwork.Point> ring, List<Long> roads,
                       List<SpatialIndex.Rect> interior, int area) {
        public Face {
            ring = List.copyOf(ring);
            roads = List.copyOf(roads);
            interior = List.copyOf(interior);
        }
    }

    private RoadFaces() {}

    /** Pure and deterministic: an invalid or over-limit input yields no faces. */
    public static List<Face> detect(List<RoadNetwork.Segment> input) {
        if (input == null || input.size() > MAX_ROADS) return List.of();
        List<RoadNetwork.Segment> roads = new ArrayList<>(input.size());
        for (RoadNetwork.Segment segment : input) {
            if (segment == null) return List.of();
            if (segment.state() != RoadNetwork.State.CANCELLED) roads.add(segment);
        }
        if (roads.size() > MAX_ROADS) return List.of();
        if (roads.isEmpty()) return List.of();

        Detector detector = new Detector(roads);
        if (!detector.build()) return List.of();
        return detector.run();
    }

    private enum Kind { NONE, POINT, OVERLAP }

    private record Intersection(Kind kind, int x, int z) {}

    private static final Intersection NONE = new Intersection(Kind.NONE, 0, 0);
    private static final Intersection OVERLAP = new Intersection(Kind.OVERLAP, 0, 0);

    private static Intersection point(int x, int z) {
        return new Intersection(Kind.POINT, x, z);
    }

    private static final class Vertex {
        final int id;
        final String key;
        final int x;
        final int y;
        final int z;
        final List<Edge> incident = new ArrayList<>();

        Vertex(int id, String key, int x, int y, int z) {
            this.id = id;
            this.key = key;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static final class Edge {
        final int index;
        final Vertex a;
        final Vertex b;
        final int dir;
        final long road;
        final boolean horizontal;
        final int minX;
        final int maxX;
        final int minZ;
        final int maxZ;
        boolean alive;

        Edge(int index, Vertex a, Vertex b, int dir, long road) {
            this.index = index;
            this.a = a;
            this.b = b;
            this.dir = dir;
            this.road = road;
            this.horizontal = a.z == b.z;
            this.minX = Math.min(a.x, b.x);
            this.maxX = Math.max(a.x, b.x);
            this.minZ = Math.min(a.z, b.z);
            this.maxZ = Math.max(a.z, b.z);
        }

        Vertex other(Vertex vertex) {
            return vertex == a ? b : a;
        }

        Intersection intersection(Edge other) {
            if (horizontal && other.horizontal) {
                if (minZ != other.minZ) return NONE;
                int left = Math.max(minX, other.minX);
                int right = Math.min(maxX, other.maxX);
                if (left > right) return NONE;
                return left == right ? point(left, minZ) : OVERLAP;
            }
            if (!horizontal && !other.horizontal) {
                if (minX != other.minX) return NONE;
                int low = Math.max(minZ, other.minZ);
                int high = Math.min(maxZ, other.maxZ);
                if (low > high) return NONE;
                return low == high ? point(minX, low) : OVERLAP;
            }
            Edge flat = horizontal ? this : other;
            Edge upright = horizontal ? other : this;
            if (upright.minX < flat.minX || upright.minX > flat.maxX) return NONE;
            if (flat.minZ < upright.minZ || flat.minZ > upright.maxZ) return NONE;
            return point(upright.minX, flat.minZ);
        }
    }

    private static final class Half {
        final int id;
        final Edge edge;
        final Vertex from;
        final Vertex to;
        final int dir;

        Half(int id, Edge edge, Vertex from, Vertex to, int dir) {
            this.id = id;
            this.edge = edge;
            this.from = from;
            this.to = to;
            this.dir = dir;
        }
    }

    private record Redline(long x1, long x2, long z1, long z2) {}

    private record RawFace(List<Vertex> vertices, List<Edge> edges, int component) {}

    private record Raster(List<SpatialIndex.Rect> rectangles, int area) {}

    private record Run(int x1, int x2, int z1) {}

    private static final class Graph {
        final Half[] halves;
        final int[] next;

        Graph(Half[] halves, int[] next) {
            this.halves = halves;
            this.next = next;
        }
    }

    private static final class Detector {
        private final List<RoadNetwork.Segment> roads;
        private final List<Vertex> vertices = new ArrayList<>();
        private final Map<String, Vertex> byKey = new HashMap<>();
        private final List<Edge> edges = new ArrayList<>();
        private final List<Redline> redlines = new ArrayList<>();
        private boolean invalid;

        Detector(List<RoadNetwork.Segment> roads) {
            this.roads = roads;
        }

        boolean build() {
            for (int roadIndex = 0; roadIndex < roads.size(); roadIndex++) {
                RoadNetwork.Segment segment = roads.get(roadIndex);
                RoadNetwork.Spec spec = segment.spec();
                if (spec == null || spec.reserveWidth() < 1) return false;
                int width = spec.reserveWidth();
                List<RoadNetwork.Point> points = segment.points();
                if (points.size() < 2 || (long) edges.size() + points.size() - 1 > MAX_EDGES) return false;

                Vertex previous = null;
                for (int pointIndex = 0; pointIndex < points.size(); pointIndex++) {
                    RoadNetwork.Point point = points.get(pointIndex);
                    Vertex vertex;
                    if (pointIndex == 0) {
                        vertex = endpoint(segment.from(), point);
                    } else if (pointIndex == points.size() - 1) {
                        vertex = endpoint(segment.to(), point);
                    } else {
                        vertex = local(roadIndex, pointIndex, point);
                    }
                    if (previous != null) {
                        if (!orthogonal(previous, point)) return false;
                        connect(previous, vertex, segment.id(), width);
                    }
                    previous = vertex;
                    if (invalid) return false;
                }
            }
            return !edges.isEmpty();
        }

        private Vertex endpoint(long node, RoadNetwork.Point point) {
            String key = "n" + node;
            Vertex vertex = byKey.get(key);
            if (vertex == null) {
                vertex = new Vertex(vertices.size(), key, point.x(), point.y(), point.z());
                byKey.put(key, vertex);
                vertices.add(vertex);
            } else if (vertex.x != point.x() || vertex.y != point.y() || vertex.z != point.z()) {
                invalid = true;
            }
            return vertex;
        }

        private Vertex local(int roadIndex, int pointIndex, RoadNetwork.Point point) {
            String key = "s" + roadIndex + ":" + pointIndex;
            Vertex vertex = new Vertex(vertices.size(), key, point.x(), point.y(), point.z());
            vertices.add(vertex);
            return vertex;
        }

        private static boolean orthogonal(Vertex from, RoadNetwork.Point to) {
            boolean sameX = from.x == to.x();
            boolean sameZ = from.z == to.z();
            return sameX ^ sameZ;
        }

        private void connect(Vertex from, Vertex to, long road, int width) {
            if (from == to) {
                invalid = true;
                return;
            }
            int direction;
            if (from.x == to.x) {
                direction = to.z > from.z ? 1 : 3;
            } else if (from.z == to.z) {
                direction = to.x > from.x ? 0 : 2;
            } else {
                invalid = true;
                return;
            }
            Edge edge = new Edge(edges.size(), from, to, direction, road);
            edges.add(edge);
            from.incident.add(edge);
            to.incident.add(edge);

            // Closed integer interval, centred on the centreline cell.
            long before = (width - 1L) / 2L;
            long after = width / 2L;
            redlines.add(new Redline(
                    Math.min(from.x, to.x) - before, Math.max(from.x, to.x) + after,
                    Math.min(from.z, to.z) - before, Math.max(from.z, to.z) + after));
        }

        List<Face> run() {
            List<Edge> active = prune();
            if (active.size() < 4) return List.of();
            int[] component = components(active);
            Graph graph = graph(active);
            if (graph == null) return List.of();
            List<RawFace> raw = rawFaces(graph, component);
            if (raw.isEmpty()) return List.of();

            boolean[] nested = new boolean[raw.size()];
            for (int i = 0; i < raw.size(); i++) {
                for (int j = 0; j < raw.size(); j++) {
                    if (i == j || raw.get(i).component() == raw.get(j).component()) continue;
                    if (contains(raw.get(i), raw.get(j))) {
                        nested[i] = true;
                        break;
                    }
                }
            }

            List<Face> faces = new ArrayList<>();
            for (int i = 0; i < raw.size(); i++) {
                if (nested[i]) continue;
                RawFace candidate = raw.get(i);
                if (conflicts(candidate)) continue;
                Raster raster = raster(candidate);
                if (raster == null || raster.area() < MIN_AREA) continue;

                List<Vertex> ring = canonical(candidate.vertices());
                List<RoadNetwork.Point> points = new ArrayList<>(ring.size());
                for (Vertex vertex : ring) {
                    points.add(new RoadNetwork.Point(vertex.x, vertex.y, vertex.z));
                }
                TreeSet<Long> roadIds = new TreeSet<>();
                for (Edge edge : candidate.edges()) roadIds.add(edge.road);
                List<SpatialIndex.Rect> rectangles = new ArrayList<>(raster.rectangles());
                rectangles.sort(Comparator.comparingInt(SpatialIndex.Rect::z)
                        .thenComparingInt(SpatialIndex.Rect::x));
                faces.add(new Face(points, List.copyOf(roadIds), rectangles, raster.area()));
            }

            faces.sort(Comparator.comparingInt((Face face) -> face.ring().get(0).x())
                    .thenComparingInt(face -> face.ring().get(0).z())
                    .thenComparingInt(Face::area)
                    .thenComparing(face -> face.ring().toString()));
            return List.copyOf(faces);
        }

        private List<Edge> prune() {
            int count = vertices.size();
            int[] degree = new int[count];
            for (Edge edge : edges) {
                degree[edge.a.id]++;
                degree[edge.b.id]++;
            }
            boolean[] deadVertex = new boolean[count];
            boolean[] deadEdge = new boolean[edges.size()];
            ArrayDeque<Integer> queue = new ArrayDeque<>();
            for (int i = 0; i < count; i++) if (degree[i] <= 1) queue.addLast(i);

            while (!queue.isEmpty()) {
                int id = queue.removeFirst();
                if (deadVertex[id] || degree[id] > 1) continue;
                deadVertex[id] = true;
                for (Edge edge : vertices.get(id).incident) {
                    if (deadEdge[edge.index]) continue;
                    deadEdge[edge.index] = true;
                    Vertex other = edge.other(vertices.get(id));
                    degree[id]--;
                    degree[other.id]--;
                    if (!deadVertex[other.id] && degree[other.id] <= 1) queue.addLast(other.id);
                }
            }

            List<Edge> active = new ArrayList<>();
            for (Edge edge : edges) {
                if (!deadEdge[edge.index]) {
                    edge.alive = true;
                    active.add(edge);
                }
            }
            return active;
        }

        private int[] components(List<Edge> active) {
            int[] component = new int[vertices.size()];
            Arrays.fill(component, -1);
            int nextComponent = 0;
            for (Edge seed : active) {
                if (component[seed.a.id] >= 0) continue;
                ArrayDeque<Vertex> queue = new ArrayDeque<>();
                component[seed.a.id] = nextComponent;
                queue.addLast(seed.a);
                while (!queue.isEmpty()) {
                    Vertex vertex = queue.removeFirst();
                    for (Edge edge : vertex.incident) {
                        if (!edge.alive) continue;
                        Vertex other = edge.other(vertex);
                        if (component[other.id] < 0) {
                            component[other.id] = nextComponent;
                            queue.addLast(other);
                        }
                    }
                }
                nextComponent++;
            }
            return component;
        }

        private Graph graph(List<Edge> active) {
            int size = active.size();
            Half[] halves = new Half[size * 2];
            for (int i = 0; i < size; i++) {
                Edge edge = active.get(i);
                halves[i * 2] = new Half(i * 2, edge, edge.a, edge.b, edge.dir);
                halves[i * 2 + 1] = new Half(i * 2 + 1, edge, edge.b, edge.a, (edge.dir + 2) & 3);
            }

            @SuppressWarnings("unchecked")
            List<Integer>[] outgoing = new List[vertices.size()];
            for (Half half : halves) {
                List<Integer> list = outgoing[half.from.id];
                if (list == null) {
                    list = new ArrayList<>();
                    outgoing[half.from.id] = list;
                }
                list.add(half.id);
            }

            int[] next = new int[halves.length];
            Arrays.fill(next, -1);
            for (Half half : halves) {
                int[] pick = {-1, -1, -1, -1};
                for (int halfId : outgoing[half.to.id]) {
                    int direction = halves[halfId].dir;
                    if (pick[direction] < 0 || halfId < pick[direction]) pick[direction] = halfId;
                }
                int reverse = (half.dir + 2) & 3;
                int chosen = -1;
                for (int step = 1; step <= 3; step++) {
                    int direction = (reverse - step + 4) & 3;
                    if (pick[direction] >= 0) {
                        chosen = pick[direction];
                        break;
                    }
                }
                if (chosen < 0) chosen = pick[reverse];
                if (chosen < 0) return null;
                next[half.id] = chosen;
            }
            return new Graph(halves, next);
        }

        private List<RawFace> rawFaces(Graph graph, int[] component) {
            Half[] halves = graph.halves;
            int[] next = graph.next;
            boolean[] used = new boolean[halves.length];
            List<RawFace> result = new ArrayList<>();

            for (int start = 0; start < halves.length; start++) {
                if (used[start]) continue;
                List<Integer> path = new ArrayList<>();
                int current = start;
                while (true) {
                    if (used[current]) break;
                    used[current] = true;
                    path.add(current);
                    int following = next[current];
                    if (following < 0) break;
                    if (following == start) {
                        addRaw(result, path, halves, component);
                        break;
                    }
                    int repeat = path.indexOf(following);
                    if (repeat >= 0) {
                        addRaw(result, path.subList(repeat, path.size()), halves, component);
                        break;
                    }
                    current = following;
                }
            }
            return result;
        }

        private void addRaw(List<RawFace> result, List<Integer> path, Half[] halves, int[] component) {
            RawFace face = raw(path, halves, component);
            if (face != null) result.add(face);
        }

        private RawFace raw(List<Integer> path, Half[] halves, int[] component) {
            int size = path.size();
            if (size < 4) return null;
            List<Vertex> ring = new ArrayList<>(size);
            List<Edge> ringEdges = new ArrayList<>(size);
            Set<String> keys = new HashSet<>();
            Set<Long> coordinates = new HashSet<>();
            for (int halfId : path) {
                Vertex vertex = halves[halfId].from;
                if (!keys.add(vertex.key)) return null;
                long packed = ((long) vertex.x << 32) ^ (vertex.z & 0xffffffffL);
                if (!coordinates.add(packed)) return null;
                ring.add(vertex);
                ringEdges.add(halves[halfId].edge);
            }

            int minX = ring.get(0).x, maxX = minX;
            int minZ = ring.get(0).z, maxZ = minZ;
            for (Vertex vertex : ring) {
                minX = Math.min(minX, vertex.x);
                maxX = Math.max(maxX, vertex.x);
                minZ = Math.min(minZ, vertex.z);
                maxZ = Math.max(maxZ, vertex.z);
            }
            if ((long) maxX - minX > MAX_SPAN || (long) maxZ - minZ > MAX_SPAN) return null;

            int originX = ring.get(0).x;
            int originZ = ring.get(0).z;
            long twiceArea = 0;
            for (int i = 0; i < size; i++) {
                Vertex a = ring.get(i);
                Vertex b = ring.get((i + 1) % size);
                twiceArea += (long) (a.x - originX) * (b.z - originZ)
                        - (long) (b.x - originX) * (a.z - originZ);
            }
            if (twiceArea <= 0) return null;
            if (!simple(ring, ringEdges)) return null;
            return new RawFace(List.copyOf(ring), List.copyOf(ringEdges), component[ring.get(0).id]);
        }

        private static boolean simple(List<Vertex> ring, List<Edge> ringEdges) {
            int size = ring.size();
            for (int i = 0; i < size; i++) {
                for (int j = i + 1; j < size; j++) {
                    Intersection intersection = ringEdges.get(i).intersection(ringEdges.get(j));
                    boolean adjacent = j == i + 1 || (i == 0 && j == size - 1);
                    if (adjacent) {
                        Vertex shared = j == i + 1 ? ring.get(j) : ring.get(0);
                        if (intersection.kind() != Kind.POINT
                                || intersection.x() != shared.x || intersection.z() != shared.z) {
                            return false;
                        }
                    } else if (intersection.kind() != Kind.NONE) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean conflicts(RawFace face) {
            for (Edge ringEdge : face.edges()) {
                for (Edge edge : edges) {
                    if (edge == ringEdge) continue;
                    if (conflicts(ringEdge, edge)) return true;
                }
            }
            return false;
        }

        private static boolean conflicts(Edge first, Edge second) {
            Intersection intersection = first.intersection(second);
            if (intersection.kind() == Kind.NONE) return false;
            if (intersection.kind() == Kind.POINT && sharedKey(first, second, intersection.x(), intersection.z())) {
                return false;
            }
            return true;
        }

        private static boolean sharedKey(Edge first, Edge second, int x, int z) {
            for (Vertex a : new Vertex[]{first.a, first.b}) {
                if (a.x != x || a.z != z) continue;
                for (Vertex b : new Vertex[]{second.a, second.b}) {
                    if (b.x == x && b.z == z && a.key.equals(b.key)) return true;
                }
            }
            return false;
        }

        private static boolean contains(RawFace outer, RawFace inner) {
            for (Vertex vertex : inner.vertices()) {
                if (!inside(outer.vertices(), vertex.x, vertex.z)) return false;
            }
            for (Edge a : outer.edges()) {
                for (Edge b : inner.edges()) {
                    if (a.intersection(b).kind() != Kind.NONE) return false;
                }
            }
            return true;
        }

        private static boolean inside(List<Vertex> ring, int x, int z) {
            boolean inside = false;
            for (int i = 0; i < ring.size(); i++) {
                Vertex a = ring.get(i);
                Vertex b = ring.get((i + 1) % ring.size());
                if (onSegment(a, b, x, z)) return false;
                if (a.x == b.x) {
                    int low = Math.min(a.z, b.z);
                    int high = Math.max(a.z, b.z);
                    if (low <= z && z < high && a.x > x) inside = !inside;
                }
            }
            return inside;
        }

        private static boolean onSegment(Vertex a, Vertex b, int x, int z) {
            if (a.x == b.x) {
                return x == a.x && z >= Math.min(a.z, b.z) && z <= Math.max(a.z, b.z);
            }
            return z == a.z && x >= Math.min(a.x, b.x) && x <= Math.max(a.x, b.x);
        }

        private Raster raster(RawFace face) {
            List<Vertex> ring = face.vertices();
            List<Edge> ringEdges = face.edges();
            int minX = ring.get(0).x, maxX = minX;
            int minZ = ring.get(0).z, maxZ = minZ;
            for (Vertex vertex : ring) {
                minX = Math.min(minX, vertex.x);
                maxX = Math.max(maxX, vertex.x);
                minZ = Math.min(minZ, vertex.z);
                maxZ = Math.max(maxZ, vertex.z);
            }
            if ((long) maxX - minX > MAX_SPAN || (long) maxZ - minZ > MAX_SPAN) return null;

            Map<Long, Run> active = new TreeMap<>();
            List<SpatialIndex.Rect> rectangles = new ArrayList<>();
            long total = 0;
            int z = minZ;
            while (true) {
                List<int[]> inside = insideRow(ringEdges, minX, maxX, z);
                if (inside == null) return null;
                List<int[]> cuts = new ArrayList<>();
                for (Edge edge : ringEdges) {
                    if (edge.horizontal && edge.minZ == z) {
                        addClipped(cuts, edge.minX, edge.maxX, minX, maxX);
                    }
                }
                for (Redline redline : redlines) {
                    if (z >= redline.z1() && z <= redline.z2()) {
                        long left = Math.max(redline.x1(), minX);
                        long right = Math.min(redline.x2(), maxX);
                        if (left <= right) cuts.add(new int[]{(int) left, (int) right});
                    }
                }
                List<int[]> free = mergeAdjacent(subtract(inside, cuts));

                Map<Long, Run> next = new TreeMap<>();
                for (int[] interval : free) {
                    long key = ((long) interval[0] << 32) ^ (interval[1] & 0xffffffffL);
                    Run run = active.remove(key);
                    if (run == null) {
                        next.put(key, new Run(interval[0], interval[1], z));
                    } else {
                        next.put(key, new Run(run.x1(), run.x2(), run.z1()));
                    }
                }
                for (Run run : active.values()) {
                    int depth = z - run.z1();
                    rectangles.add(new SpatialIndex.Rect(run.x1(), run.z1(),
                            run.x2() - run.x1() + 1, depth));
                    total += (long) (run.x2() - run.x1() + 1) * depth;
                }
                active = next;
                if (z == maxZ) break;
                z++;
            }
            for (Run run : active.values()) {
                int depth = maxZ - run.z1() + 1;
                rectangles.add(new SpatialIndex.Rect(run.x1(), run.z1(),
                        run.x2() - run.x1() + 1, depth));
                total += (long) (run.x2() - run.x1() + 1) * depth;
            }
            if (total > Integer.MAX_VALUE) return null;
            return new Raster(List.copyOf(rectangles), (int) total);
        }

        private static List<int[]> insideRow(List<Edge> ringEdges, int minX, int maxX, int z) {
            List<Integer> crossings = new ArrayList<>();
            for (Edge edge : ringEdges) {
                if (!edge.horizontal && edge.minZ <= z && z < edge.maxZ) {
                    crossings.add(edge.minX);
                }
            }
            crossings.sort(Integer::compareTo);
            if ((crossings.size() & 1) != 0) return null;
            List<int[]> result = new ArrayList<>();
            for (int i = 0; i < crossings.size(); i += 2) {
                long left = (long) crossings.get(i) + 1;
                long right = (long) crossings.get(i + 1) - 1;
                if (left < minX) left = minX;
                if (right > maxX) right = maxX;
                if (left <= right) result.add(new int[]{(int) left, (int) right});
            }
            return result;
        }

        private static void addClipped(List<int[]> intervals, int left, int right, int minX, int maxX) {
            int a = Math.max(left, minX);
            int b = Math.min(right, maxX);
            if (a <= b) intervals.add(new int[]{a, b});
        }

        private static List<int[]> subtract(List<int[]> base, List<int[]> cuts) {
            if (base.isEmpty() || cuts.isEmpty()) return base;
            cuts.sort(Comparator.comparingInt((int[] interval) -> interval[0])
                    .thenComparingInt(interval -> interval[1]));
            List<int[]> merged = new ArrayList<>();
            for (int[] cut : cuts) {
                if (merged.isEmpty()) {
                    merged.add(new int[]{cut[0], cut[1]});
                } else {
                    int[] last = merged.get(merged.size() - 1);
                    if (cut[0] <= last[1] + 1) {
                        last[1] = Math.max(last[1], cut[1]);
                    } else {
                        merged.add(new int[]{cut[0], cut[1]});
                    }
                }
            }

            List<int[]> result = new ArrayList<>();
            for (int[] interval : base) {
                int cursor = interval[0];
                for (int[] cut : merged) {
                    if (cut[1] < cursor) continue;
                    if (cut[0] > interval[1]) break;
                    if (cut[0] > cursor) result.add(new int[]{cursor, Math.min(interval[1], cut[0] - 1)});
                    cursor = Math.max(cursor, cut[1] + 1);
                    if (cursor > interval[1]) break;
                }
                if (cursor <= interval[1]) result.add(new int[]{cursor, interval[1]});
            }
            return result;
        }

        private static List<int[]> mergeAdjacent(List<int[]> intervals) {
            if (intervals.size() < 2) return intervals;
            List<int[]> result = new ArrayList<>();
            int[] current = intervals.get(0);
            for (int i = 1; i < intervals.size(); i++) {
                int[] next = intervals.get(i);
                if (next[0] <= current[1] + 1) {
                    current[1] = Math.max(current[1], next[1]);
                } else {
                    result.add(current);
                    current = next;
                }
            }
            result.add(current);
            return result;
        }

        private static List<Vertex> canonical(List<Vertex> ring) {
            int start = 0;
            for (int i = 1; i < ring.size(); i++) {
                Vertex candidate = ring.get(i);
                Vertex current = ring.get(start);
                if (candidate.x < current.x || candidate.x == current.x && candidate.z < current.z) {
                    start = i;
                }
            }
            List<Vertex> result = new ArrayList<>(ring.size());
            for (int i = 0; i < ring.size(); i++) result.add(ring.get((start + i) % ring.size()));
            return result;
        }
    }
}
