package citysim;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** A road graph. Buildable corridors and occupancy are checked by the caller's spatial index. */
public final class RoadNetwork {
    public enum NodeType { ACCESS, ENDPOINT, THROUGH, JUNCTION }
    public enum State { PLANNED, DELIVERED, CANCELLED }
    public enum Sync { PENDING, BUILT, WITHDRAWN }
    public enum Direction {
        NORTH(0, -1), EAST(1, 0), SOUTH(0, 1), WEST(-1, 0);
        public final int dx, dz;
        Direction(int dx, int dz) { this.dx = dx; this.dz = dz; }
    }
    public enum Reason { NO_ENDPOINT, NO_CANDIDATES, BUDGET, UNKNOWN, ROAD_TERRAIN, GRADE, SPACE, AVAILABLE }

    public record Point(int x, int y, int z) {}
    public record Node(long id, int owner, Point point, NodeType type) {}
    public record Spec(String id, int level, int paveWidth, int reserveWidth, double maxGrade, int minRadius,
                       int capacity, boolean frontage, double buildCost, double maintenanceCost, String era) {
        public Spec {
            Objects.requireNonNull(id);
            Objects.requireNonNull(era);
            if (id.isBlank() || era.isBlank() || level < 1 || paveWidth < 1 || reserveWidth < paveWidth
                    || reserveWidth > 64 || minRadius < 0 || capacity < 1
                    || !nonnegative(maxGrade) || !nonnegative(buildCost) || !nonnegative(maintenanceCost)) {
                throw new IllegalArgumentException("Invalid road specification");
            }
        }

        public static Spec basic() {
            return new Spec("basic", 1, 1, 1, 0.5, 0, 12, true, 1, 0.05, "founding");
        }

        private static boolean nonnegative(double value) { return Double.isFinite(value) && value >= 0; }
    }
    public record Segment(long id, int owner, long from, long to, Spec spec, List<Point> points,
                          State state, Sync sync, boolean legacy, long legacyGroup) {
        public Segment {
            points = List.copyOf(points);
            if (points.size() < 2) throw new IllegalArgumentException("A road needs two or more control points");
        }
    }
    public record Snapshot(long nextId, List<Node> nodes, List<Segment> segments) {
        public Snapshot {
            nodes = List.copyOf(nodes);
            segments = List.copyOf(segments);
        }
    }
    public record Budget(int candidates, int probes, int length, double cost) {
        public Budget {
            if (candidates < 1 || probes < 1 || length < 1 || !Spec.nonnegative(cost)) {
                throw new IllegalArgumentException("Invalid road budget");
            }
        }
    }
    public record Candidate(long start, Direction direction, int length) {}
    public record Ground(int y, boolean roadAllowed, int regionArea, double connectionCost) {}
    public record Contact(long node, long segment, Point point) {}
    public record Plan(int owner, long from, Contact target, Spec spec, List<Point> points, double cost, double score, long revision) {
        public Plan { points = List.copyOf(points); }
    }
    public record Proposal(Plan plan, Reason reason, int probes, int candidates) {}
    @FunctionalInterface public interface Terrain { Ground at(int x, int z); }
    @FunctionalInterface public interface CorridorCheck { boolean available(Plan plan); }

    private record Position(int owner, Point point) {}
    private record Group(int owner, long key) {}
    private final Map<Long, Node> nodes = new TreeMap<>();
    private final Map<Long, Segment> segments = new TreeMap<>();
    private final Map<Position, Long> positions = new HashMap<>();
    private final Map<Long, Set<Long>> incident = new HashMap<>();
    private final Map<Group, Set<Long>> legacyGroups = new HashMap<>();
    private long nextId = 1, revision;

    public RoadNetwork() {}

    public RoadNetwork(Snapshot saved) {
        nextId = saved.nextId();
        if (nextId < 1) throw new IllegalArgumentException("Invalid road ID sequence");
        for (Node node : saved.nodes()) {
            if (node.id() < 1 || node.id() >= nextId || nodes.containsKey(node.id())
                    || positions.putIfAbsent(new Position(node.owner(), node.point()), node.id()) != null) {
                throw new IllegalArgumentException("Invalid road node identity");
            }
            nodes.put(node.id(), node);
        }
        for (Segment segment : saved.segments()) {
            if (segment.id() < 1 || segment.id() >= nextId || nodes.containsKey(segment.id())
                    || segments.containsKey(segment.id()) || !validEndpoints(segment)) {
                throw new IllegalArgumentException("Invalid road segment identity or endpoints");
            }
            insert(segment);
        }
        updateTypes(nodes.keySet());
    }

    public Snapshot snapshot() { return new Snapshot(nextId, List.copyOf(nodes.values()), List.copyOf(segments.values())); }
    public Node node(long id) { return nodes.get(id); }
    public Segment segment(long id) { return segments.get(id); }
    public Collection<Segment> segments() { return List.copyOf(segments.values()); }
    public long nextId() { return nextId; }

    public Node nodeAt(int owner, Point point) {
        Long id = positions.get(new Position(owner, point));
        return id == null ? null : nodes.get(id);
    }

    public List<Segment> atNode(long node) {
        return incident.getOrDefault(node, Set.of()).stream().sorted().map(segments::get)
                .filter(segment -> usable(segment, true)).toList();
    }

    public List<Segment> legacyGroup(int owner, long key) {
        return legacyGroups.getOrDefault(new Group(owner, key), Set.of()).stream().sorted().map(segments::get).toList();
    }

    /** Inserts a corridor already accepted as part of an atomic spatial reservation. */
    public Segment addOrthogonal(int owner, Point a, Point b, Spec spec) {
        if (a.y() != b.y() || (a.x() == b.x()) == (a.z() == b.z())) {
            throw new IllegalArgumentException("Expected one level orthogonal road segment");
        }
        long from = endpoint(owner, a), to = endpoint(owner, b);
        var result = new Segment(nextId++, owner, from, to, spec, List.of(a, b), State.PLANNED, Sync.PENDING, false, 0);
        insert(result);
        updateTypes(Set.of(from, to));
        revision++;
        return result;
    }

    public boolean removePlanned(int owner, long id) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.PLANNED || edge.legacy()) return false;
        remove(edge);
        updateTypes(Set.of(edge.from(), edge.to()));
        revision++;
        return true;
    }

    public boolean upgradePlanned(int owner, long id, Spec upgrade) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.PLANNED
                || edge.spec().reserveWidth() != upgrade.reserveWidth() || edge.spec().level() >= upgrade.level()) return false;
        segments.put(id, new Segment(id, owner, edge.from(), edge.to(), upgrade, edge.points(),
                edge.state(), edge.sync(), edge.legacy(), edge.legacyGroup()));
        revision++;
        return true;
    }

    /** Logical delivery: the road may now carry its designed capacity. */
    public boolean deliver(int owner, long id) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.PLANNED || edge.legacy()) return false;
        segments.put(id, new Segment(id, owner, edge.from(), edge.to(), edge.spec(), edge.points(),
                State.DELIVERED, Sync.PENDING, edge.legacy(), edge.legacyGroup()));
        revision++;
        return true;
    }

    /** Physical acceptance. Logical delivery is never revoked by a later physical delay. */
    public boolean markBuilt(int owner, long id) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.DELIVERED
                || edge.sync() == Sync.BUILT || edge.legacy()) return false;
        segments.put(id, new Segment(id, owner, edge.from(), edge.to(), edge.spec(), edge.points(),
                edge.state(), Sync.BUILT, edge.legacy(), edge.legacyGroup()));
        revision++;
        return true;
    }

    /** A funded section that has not started physical work may be withdrawn; built pavement may not. */
    public boolean withdrawUnbuilt(int owner, long id) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.DELIVERED
                || edge.sync() != Sync.PENDING || edge.legacy()) return false;
        segments.put(id, new Segment(id, owner, edge.from(), edge.to(), edge.spec(), edge.points(),
                State.CANCELLED, Sync.WITHDRAWN, edge.legacy(), edge.legacyGroup()));
        updateTypes(Set.of(edge.from(), edge.to()));
        revision++;
        return true;
    }

    /** Same-corridor widening after logical delivery. Paving is rebuilt by the staging layer. */
    public boolean upgradeDelivered(int owner, long id, Spec upgrade) {
        var edge = segments.get(id);
        if (edge == null || edge.owner() != owner || edge.state() != State.DELIVERED
                || edge.spec().reserveWidth() != upgrade.reserveWidth() || edge.spec().level() >= upgrade.level()) return false;
        segments.put(id, new Segment(id, owner, edge.from(), edge.to(), upgrade, edge.points(),
                State.DELIVERED, Sync.PENDING, edge.legacy(), edge.legacyGroup()));
        revision++;
        return true;
    }

    public List<Node> extensionEnds(int owner) {
        return nodes.values().stream().filter(n -> n.owner() == owner && extensible(n)).toList();
    }

    public Node seedAccess(int owner, Point point) {
        long id = endpoint(owner, point);
        if (degree(id, true) == 0 && nodes.get(id).type() != NodeType.ACCESS) {
            nodes.put(id, new Node(id, owner, point, NodeType.ACCESS));
            revision++;
        }
        return nodes.get(id);
    }

    public boolean connected(long from, long to) { return connected(from, to, false); }

    public boolean connected(long from, long to, boolean includePlanned) {
        if (!nodes.containsKey(from) || !nodes.containsKey(to)) return false;
        Set<Long> visited = new HashSet<>();
        ArrayDeque<Long> queue = new ArrayDeque<>();
        queue.add(from);
        visited.add(from);
        while (!queue.isEmpty()) {
            long node = queue.removeFirst();
            if (node == to) return true;
            for (long id : incident.getOrDefault(node, Set.of())) {
                Segment edge = segments.get(id);
                if (!usable(edge, includePlanned)) continue;
                long next = edge.from() == node ? edge.to() : edge.from();
                if (visited.add(next)) queue.addLast(next);
            }
        }
        return false;
    }

    /** Replaces one group of proven legacy lines, keeping existing IDs for retained points and lines. */
    public boolean replaceLegacy(int owner, long groupId, List<List<Point>> lines) {
        Group group = new Group(owner, groupId);
        Map<List<Point>, Segment> previous = new HashMap<>();
        for (long id : legacyGroups.getOrDefault(group, Set.of())) {
            Segment segment = segments.get(id);
            previous.put(segment.points(), segment);
        }
        Set<Long> changedNodes = new HashSet<>();
        boolean changed = false;
        for (List<Point> points : lines) {
            if (points.size() < 2) continue;
            if (previous.remove(points) != null) continue;
            long from = endpoint(owner, points.get(0)), to = endpoint(owner, points.get(points.size() - 1));
            insert(new Segment(nextId++, owner, from, to, Spec.basic(), points, State.DELIVERED, Sync.BUILT, true, groupId));
            changedNodes.add(from);changedNodes.add(to);
            changed = true;
        }
        for (Segment segment : previous.values()) {
            remove(segment);
            changedNodes.add(segment.from());changedNodes.add(segment.to());
            changed = true;
        }
        if (changed) {
            updateTypes(changedNodes);
            revision++;
        }
        return changed;
    }

    public List<Point> plannedContacts(int owner) {
        return segments.values().stream().filter(s -> s.owner() == owner && s.state() == State.PLANNED)
                .flatMap(s -> java.util.stream.Stream.of(s.points().get(0), s.points().get(s.points().size() - 1)))
                .distinct().toList();
    }

    public Proposal propose(int owner, Spec spec, Iterable<Candidate> candidates, Budget budget,
                            Terrain terrain, CorridorCheck space) {
        Plan best = null;
        Reason reason = Reason.NO_CANDIDATES;
        int tested = 0, probes = 0;
        for (Candidate candidate : candidates) {
            if (tested >= budget.candidates() || probes >= budget.probes()) break;
            tested++;
            Node start = nodes.get(candidate.start());
            if (start == null || start.owner() != owner || !extensible(start)) {
                reason = Reason.NO_ENDPOINT;
                continue;
            }
            int length = candidate.length();
            if (length < 1 || length > budget.length() || length > budget.probes() - probes) {
                reason = Reason.BUDGET;
                continue;
            }
            Direction direction = candidate.direction();
            Point beginning = start.point();
            long endX = (long) beginning.x() + (long) direction.dx * length;
            long endZ = (long) beginning.z() + (long) direction.dz * length;
            if (endX < Integer.MIN_VALUE || endX > Integer.MAX_VALUE || endZ < Integer.MIN_VALUE || endZ > Integer.MAX_VALUE) {
                reason = Reason.SPACE;
                continue;
            }
            var measured = new ArrayList<Ground>(length);
            for (int step = 1; step <= length; step++) {
                probes++;
                Ground value = terrain.at(beginning.x() + direction.dx * step, beginning.z() + direction.dz * step);
                if (value == null || !value.roadAllowed()) {
                    reason = value == null ? Reason.UNKNOWN : Reason.ROAD_TERRAIN;
                    break;
                }
                measured.add(value);
            }
            if (measured.size() != length) continue;
            Ground tip = measured.get(length - 1);
            Point end = new Point((int) endX, tip.y(), (int) endZ);
            Contact contact = contact(owner, end, start.id());
            double rise = (double) end.y() - beginning.y();
            if (Math.abs(rise) / length > spec.maxGrade()) { reason = Reason.GRADE; continue; }
            double work = length * spec.buildCost();
            boolean grade = true;
            for (int step = 1; step <= length; step++) {
                int y = (int) Math.round(beginning.y() + rise * step / length);
                double difference = Math.abs((double) y - measured.get(step - 1).y());
                if (difference > 2) { grade = false; break; }
                work += difference;
            }
            if (!grade) { reason = Reason.GRADE; continue; }
            if (!Double.isFinite(work) || work > budget.cost()) { reason = Reason.BUDGET; continue; }
            double score = work + tip.connectionCost() - Math.log1p(Math.max(0, tip.regionArea()))
                    - (contact == null ? 0 : 2);
            Plan plan = new Plan(owner, start.id(), contact, spec, List.of(beginning, end), work, score, revision);
            if (!space.available(plan)) { reason = Reason.SPACE; continue; }
            if (best == null || plan.score() < best.score()) best = plan;
        }
        return new Proposal(best, best == null ? reason : Reason.AVAILABLE, probes, tested);
    }

    /** Finds a proven connection at the same block and elevation, never by proximity. */
    public Contact contact(int owner, Point point, long excludedNode) {
        Long nodeId = positions.get(new Position(owner, point));
        if (nodeId != null && nodeId != excludedNode && degree(nodeId, false) > 0) return new Contact(nodeId, 0, point);
        for (Segment edge : segments.values()) {
            if (edge.owner() != owner || edge.state() != State.DELIVERED || edge.from() == excludedNode || edge.to() == excludedNode) continue;
            if (containsInterior(edge.points(), point)) return new Contact(0, edge.id(), point);
        }
        return null;
    }

    /** Adds a planned edge only against the same graph revision used to validate it. */
    public Segment addPlan(Plan plan) {
        if (plan.revision() != revision || plan.points().size() != 2 || plan.from() < 1) return null;
        Node from = nodes.get(plan.from());
        if (from == null || from.owner() != plan.owner() || !from.point().equals(plan.points().get(0))) return null;
        Point tip = plan.points().get(1);
        Contact contact = plan.target();
        if (tip.equals(from.point()) || !Objects.equals(contact, contact(plan.owner(), tip, from.id()))) return null;
        long to = contact == null ? endpoint(plan.owner(), tip)
                : contact.node() != 0 ? contact.node() : split(segments.get(contact.segment()), tip);
        Segment result = new Segment(nextId++, plan.owner(), from.id(), to, plan.spec(),
                plan.points(), State.PLANNED, Sync.PENDING, false, 0);
        insert(result);
        updateTypes(Set.of(from.id(), to));
        revision++;
        return result;
    }

    public boolean cancel(int owner, long id) {
        Segment before = segments.get(id);
        if (before == null || before.owner() != owner || before.state() != State.PLANNED) return false;
        segments.put(id, new Segment(id, owner, before.from(), before.to(), before.spec(), before.points(),
                State.CANCELLED, Sync.WITHDRAWN, false, 0));
        updateTypes(Set.of(before.from(), before.to()));
        revision++;
        return true;
    }

    private long split(Segment segment, Point point) {
        List<Point> original = segment.points();
        int index = 1;
        while (!onLine(original.get(index - 1), original.get(index), point)) index++;
        var first = new ArrayList<>(original.subList(0, index));
        if (!first.get(first.size() - 1).equals(point)) first.add(point);
        var second = new ArrayList<>(original.subList(index, original.size()));
        if (!second.get(0).equals(point)) second.add(0, point);
        long junction = endpoint(segment.owner(), point);
        remove(segment);
        insert(half(segment.id(), segment, segment.from(), junction, first));
        insert(half(nextId++, segment, junction, segment.to(), second));
        return junction;
    }

    private static Segment half(long id, Segment source, long from, long to, List<Point> points) {
        return new Segment(id, source.owner(), from, to, source.spec(), points,
                source.state(), source.sync(), source.legacy(), source.legacyGroup());
    }

    private static boolean containsInterior(List<Point> path, Point point) {
        if (point.equals(path.get(0)) || point.equals(path.get(path.size() - 1))) return false;
        for (int i = 1; i < path.size(); i++) if (onLine(path.get(i - 1), path.get(i), point)) return true;
        return false;
    }

    private static boolean onLine(Point a, Point b, Point p) {
        long length = Math.abs((long) b.x() - a.x()) + Math.abs((long) b.z() - a.z());
        long before = Math.abs((long) p.x() - a.x()) + Math.abs((long) p.z() - a.z());
        long after = Math.abs((long) b.x() - p.x()) + Math.abs((long) b.z() - p.z());
        return (a.x() == b.x() ? p.x() == a.x() : a.z() == b.z() && p.z() == a.z())
                && before + after == length && length > 0
                && Math.round(a.y() + ((double) b.y() - a.y()) * before / length) == p.y();
    }

    private long endpoint(int owner, Point p) {
        return positions.computeIfAbsent(new Position(owner, p), key -> {
            long id = nextId++;
            nodes.put(id, new Node(id, owner, p, NodeType.ENDPOINT));
            return id;
        });
    }

    private boolean validEndpoints(Segment s) {
        var from = nodes.get(s.from());
        var to = nodes.get(s.to());
        return from != null && to != null && from.owner() == s.owner() && to.owner() == s.owner()
                && from.point().equals(s.points().get(0)) && to.point().equals(s.points().get(s.points().size() - 1));
    }

    private void insert(Segment s) {
        segments.put(s.id(), s);
        incident.computeIfAbsent(s.from(), ignored -> new HashSet<>()).add(s.id());
        incident.computeIfAbsent(s.to(), ignored -> new HashSet<>()).add(s.id());
        if (s.legacy()) legacyGroups.computeIfAbsent(new Group(s.owner(), s.legacyGroup()), ignored -> new HashSet<>()).add(s.id());
    }

    private void remove(Segment s) {
        segments.remove(s.id());
        incident.get(s.from()).remove(s.id());
        incident.get(s.to()).remove(s.id());
        if (s.legacy()) {
            Group group = new Group(s.owner(), s.legacyGroup());
            Set<Long> members = legacyGroups.get(group);
            members.remove(s.id());
            if (members.isEmpty()) legacyGroups.remove(group);
        }
    }

    private void updateTypes(Collection<Long> changed) {
        for (long id : List.copyOf(changed)) {
            Node node = nodes.get(id);
            if (node.type() == NodeType.ACCESS) continue;
            if (incident.getOrDefault(id, Set.of()).isEmpty()) {
                incident.remove(id);
                nodes.remove(id);
                positions.remove(new Position(node.owner(), node.point()));
            } else {
                int degree = degree(id, true);
                NodeType type = degree > 2 ? NodeType.JUNCTION : degree == 2 ? NodeType.THROUGH : NodeType.ENDPOINT;
                if (node.type() != type) nodes.put(id, new Node(id, node.owner(), node.point(), type));
            }
        }
    }

    private boolean extensible(Node node) {
        int delivered = degree(node.id(), false);
        return degree(node.id(), true) == delivered && (delivered == 1 || delivered == 0 && node.type() == NodeType.ACCESS);
    }

    private int degree(long node, boolean includePlanned) {
        int degree = 0;
        for (long id : incident.getOrDefault(node, Set.of())) {
            Segment s = segments.get(id);
            if (usable(s, includePlanned)) degree += s.from() == s.to() ? 2 : 1;
        }
        return degree;
    }

    private static boolean usable(Segment segment, boolean includePlanned) {
        return segment.state() == State.DELIVERED || includePlanned && segment.state() == State.PLANNED;
    }
}
