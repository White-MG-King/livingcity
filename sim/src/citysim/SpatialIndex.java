package citysim;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** World-wide block geometry and atomic claims. Buckets are derived from authoritative entries. */
public final class SpatialIndex {
    private static final int CHUNK_SIDE = 16;
    private static final int MAX_COLUMNS = 131_072;
    private static final int MAX_BUCKETS_PER_CLAIM = 65_536;
    private static final int MAX_CORRIDOR_WIDTH = 64;

    public enum Role { TERRITORY, ZONE, BUILDING, ROAD, PLAYER_PROTECTED }

    public record Key(int city, String ref, String purpose) implements Comparable<Key> {
        public Key {
            if (city < 0 || ref == null || ref.isBlank() || purpose == null || purpose.isBlank()) {
                throw new IllegalArgumentException("Invalid spatial key");
            }
        }

        @Override
        public int compareTo(Key other) {
            int owner = Integer.compare(city, other.city);
            if (owner != 0) return owner;
            int reference = ref.compareTo(other.ref);
            return reference == 0 ? purpose.compareTo(other.purpose) : reference;
        }
    }

    public record Vertical(int minY, int maxY) {
        public static final Vertical ALL = new Vertical(Integer.MIN_VALUE, Integer.MAX_VALUE);

        public Vertical {
            if (minY > maxY) throw new IllegalArgumentException("Invalid vertical interval");
        }

        public boolean contains(int y) {
            return y >= minY && y <= maxY;
        }

        private Vertical intersect(Vertical other) {
            int low = Math.max(minY, other.minY);
            int high = Math.min(maxY, other.maxY);
            return low <= high ? new Vertical(low, high) : null;
        }
    }

    public sealed interface Shape permits Rect, Corridor, Columns {}

    public record Rect(int x, int z, int width, int depth) implements Shape {
        public Rect {
            if (width < 1 || depth < 1 || (long) x + width - 1 > Integer.MAX_VALUE
                    || (long) z + depth - 1 > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Invalid spatial rectangle");
            }
        }

        public int maxX() { return (int) ((long) x + width - 1); }
        public int maxZ() { return (int) ((long) z + depth - 1); }

        public boolean contains(int pointX, int pointZ) {
            return pointX >= x && pointZ >= z && pointX <= maxX() && pointZ <= maxZ();
        }

        public boolean intersects(Rect other) {
            return x <= other.maxX() && other.x <= maxX() && z <= other.maxZ() && other.z <= maxZ();
        }

        private Rect intersect(Rect other) {
            int minX = Math.max(x, other.x);
            int minZ = Math.max(z, other.z);
            int endX = Math.min(maxX(), other.maxX());
            int endZ = Math.min(maxZ(), other.maxZ());
            return minX <= endX && minZ <= endZ ? new Rect(minX, minZ, endX - minX + 1, endZ - minZ + 1) : null;
        }
    }

    public record Waypoint(int x, int y, int z) {}

    /**
     * Block raster of a graded centerline. {@code halfWidth} expands toward negative coordinates and
     * {@code positiveWidth} toward positive coordinates. Legacy corridors expand equally on both sides.
     * A full-height corridor is a single orthogonal segment at one design elevation whose whole claim
     * height is occupied.
     */
    public record Corridor(List<Waypoint> points, int halfWidth, int positiveWidth,
                           int below, int above, boolean fullHeight) implements Shape {
        public Corridor(List<Waypoint> points, int halfWidth) {
            this(points, halfWidth, halfWidth, 0, 0, false);
        }

        public Corridor(List<Waypoint> points, int halfWidth, int below, int above) {
            this(points, halfWidth, halfWidth, below, above, false);
        }

        /** A logical road of width 4/8/16/32/64 that occupies the full height of its claim. */
        public static Corridor redline(List<Waypoint> points, int width) {
            if (width < 1 || width > MAX_CORRIDOR_WIDTH) {
                throw new IllegalArgumentException("Invalid redline width");
            }
            return new Corridor(points, (width - 1) / 2, width / 2, 0, 0, true);
        }

        public Corridor {
            points = List.copyOf(points);
            if (points.isEmpty() || points.size() > MAX_COLUMNS || halfWidth < 0 || halfWidth > MAX_CORRIDOR_WIDTH
                    || positiveWidth < 0 || positiveWidth > MAX_CORRIDOR_WIDTH
                    || below < 0 || above < 0) throw new IllegalArgumentException("Invalid corridor");
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (Waypoint p : points) {
                Math.subtractExact(p.x(), halfWidth);
                Math.addExact(p.x(), positiveWidth);
                Math.subtractExact(p.z(), halfWidth);
                Math.addExact(p.z(), positiveWidth);
                Math.subtractExact(p.y(), below);
                Math.addExact(p.y(), above);
                minX = Math.min(minX, p.x());
                maxX = Math.max(maxX, p.x());
                minZ = Math.min(minZ, p.z());
                maxZ = Math.max(maxZ, p.z());
            }
            long width = (long) maxX + positiveWidth - ((long) minX - halfWidth) + 1;
            long depth = (long) maxZ + positiveWidth - ((long) minZ - halfWidth) + 1;
            if (width > Integer.MAX_VALUE || depth > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Corridor bounds overflow");
            }
            if (fullHeight && !logicalSegment(points)) throw new IllegalArgumentException("Redline requires one level orthogonal segment");
        }

        /** Exact axis-aligned envelope of the expanded centerline. */
        public Rect bounds() {
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (Waypoint p : points) {
                minX = Math.min(minX, p.x());
                maxX = Math.max(maxX, p.x());
                minZ = Math.min(minZ, p.z());
                maxZ = Math.max(maxZ, p.z());
            }
            int x = minX - halfWidth;
            int z = minZ - halfWidth;
            return new Rect(x, z, maxX + positiveWidth - x + 1, maxZ + positiveWidth - z + 1);
        }

        private static boolean logicalSegment(List<Waypoint> points) {
            if (points.size() != 2) return false;
            Waypoint from = points.get(0);
            Waypoint to = points.get(1);
            if (from.y() != to.y()) return false;
            return (from.x() == to.x()) != (from.z() == to.z());
        }
    }

    public record Column(int x, int z, Vertical height) {
        public Column {
            Objects.requireNonNull(height);
        }

        public Column(Waypoint point) {
            this(point.x(), point.z(), new Vertical(point.y(), point.y()));
        }
    }

    /** Precise surveyed cells when the original road's path order is unavailable. */
    public record Columns(List<Column> cells) implements Shape {
        public Columns {
            cells = List.copyOf(cells);
            if (cells.isEmpty() || cells.size() > MAX_COLUMNS) throw new IllegalArgumentException("Invalid column set");
        }
    }

    public record Junction(String id, Rect footprint, int y) {
        public Junction {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Invalid junction ID");
            Objects.requireNonNull(footprint);
        }
    }

    public record Claim(Key key, Role role, Shape shape, Vertical height, List<Junction> junctions) {
        public Claim(Key key, Role role, Shape shape) {
            this(key, role, shape, Vertical.ALL, List.of());
        }

        public Claim {
            Objects.requireNonNull(key);
            Objects.requireNonNull(role);
            Objects.requireNonNull(shape);
            Objects.requireNonNull(height);
            junctions = List.copyOf(junctions);
            if (role != Role.ROAD && !junctions.isEmpty()) throw new IllegalArgumentException("Only roads declare junctions");
        }
    }

    /** An expiry of zero denotes an occupied entry, with reservationId also zero. */
    public record Hit(Claim claim, long reservationId, long expiresAt) {}
    public record Conflict(Key requested, Key existing, long reservationId) {}
    public record Check(List<Conflict> conflicts) {
        public Check {
            conflicts = List.copyOf(conflicts);
        }

        public boolean available() { return conflicts.isEmpty(); }
    }

    public record Reservation(long id, long expiresAt, List<Claim> claims) {
        public Reservation {
            claims = List.copyOf(claims);
            if (id < 1 || id == Long.MAX_VALUE || expiresAt < 1 || claims.isEmpty()) {
                throw new IllegalArgumentException("Invalid reservation");
            }
        }
    }

    private record Bucket(int x, int z) {}
    private record Prism(Rect cells, Vertical height, Integer deck) {}
    private static final class Entry {
        private final Hit hit;
        private final Map<Bucket, List<Prism>> geometry;

        private Entry(Hit hit, Map<Bucket, List<Prism>> geometry) {
            this.hit = hit;
            this.geometry = geometry;
        }

        Hit hit() { return hit; }
        Map<Bucket, List<Prism>> geometry() { return geometry; }
    }

    private final Map<Key, Entry> entries = new HashMap<>();
    private final Map<Bucket, Set<Entry>> buckets = new HashMap<>();
    private final Map<Long, Reservation> reservations = new TreeMap<>();
    private final TreeMap<Long, Set<Long>> deadlines = new TreeMap<>();
    private long nextId = 1;

    public synchronized Check check(Claim claim) {
        return check(List.of(claim));
    }

    public synchronized Check check(List<Claim> claims) {
        return checkEntries(compile(claims, 0, 0), 0);
    }

    public synchronized boolean occupy(Claim claim) {
        return occupy(List.of(claim));
    }

    public synchronized boolean occupy(List<Claim> claims) {
        var proposed = compile(claims, 0, 0);
        if (!checkEntries(proposed, 0).available()) return false;
        proposed.forEach(this::replace);
        return true;
    }

    /** Reconcile one fact already authoritative in the world, retaining either side of legacy overlaps. */
    public synchronized Check restore(Claim claim) {
        var entry = compile(claim, 0, 0);
        var conflicts = checkEntries(List.of(entry), 0);
        replace(entry);
        return conflicts;
    }

    /** Refresh a projection of an already authoritative fact without running admission checks. */
    public synchronized void project(Claim claim) {
        replace(compile(claim, 0, 0));
    }

    public synchronized boolean release(Key key) {
        var entry = entries.get(key);
        if (entry == null || entry.hit().reservationId() != 0) return false;
        remove(entry);
        return true;
    }

    public synchronized Reservation reserve(List<Claim> claims, long now, long expiresAt) {
        if (now < 0 || expiresAt <= now) throw new IllegalArgumentException("Reservation must expire after the current tick");
        expire(now);
        if (nextId == Long.MAX_VALUE) throw new IllegalStateException("Reservation IDs exhausted");
        var reservation = new Reservation(nextId, expiresAt, claims);
        var proposed = compile(reservation.claims(), reservation.id(), expiresAt);
        if (!checkEntries(proposed, 0).available()) return null;
        for (var entry : proposed) if (entries.containsKey(entry.hit().claim().key())) return null;
        nextId++;
        register(reservation, proposed);
        return reservation;
    }

    /** Check present conflicts again in case authoritative world observations changed after reservation. */
    public synchronized boolean commit(long id, long now) {
        expire(now);
        var reservation = reservations.get(id);
        if (reservation == null) return false;
        var proposed = compile(reservation.claims(), 0, 0);
        if (!checkEntries(proposed, id).available()) return false;
        cancel(id);
        proposed.forEach(this::replace);
        return true;
    }

    public synchronized boolean cancel(long id) {
        var reservation = reservations.remove(id);
        if (reservation == null) return false;
        var atDeadline = deadlines.get(reservation.expiresAt());
        atDeadline.remove(id);
        if (atDeadline.isEmpty()) deadlines.remove(reservation.expiresAt());
        for (var claim : reservation.claims()) {
            var entry = entries.get(claim.key());
            if (entry != null && entry.hit().reservationId() == id) remove(entry);
        }
        return true;
    }

    public synchronized int expire(long now) {
        int count = 0;
        while (!deadlines.isEmpty() && deadlines.firstKey() <= now) {
            if (cancel(deadlines.firstEntry().getValue().iterator().next())) count++;
        }
        return count;
    }

    public synchronized long nextReservationId() { return nextId; }
    public synchronized List<Reservation> reservations() { return List.copyOf(reservations.values()); }

    /** Restore a saved live reservation beside loaded world facts. Caller controls the saved clock. */
    public synchronized Check restoreReservation(Reservation reservation, long now) {
        if (reservations.containsKey(reservation.id())) throw new IllegalArgumentException("Duplicate reservation ID");
        nextId = Math.max(nextId, reservation.id() + 1);
        if (reservation.expiresAt() <= now) return new Check(List.of());
        var proposed = compile(reservation.claims(), reservation.id(), reservation.expiresAt());
        for (var entry : proposed) {
            if (entries.containsKey(entry.hit().claim().key())) throw new IllegalArgumentException("Duplicate spatial key");
        }
        var result = checkEntries(proposed, 0);
        register(reservation, proposed);
        return result;
    }

    public synchronized void restoreNextReservationId(long next) {
        if (next < 1) throw new IllegalArgumentException("Invalid next reservation ID");
        nextId = Math.max(nextId, next);
    }

    private void register(Reservation reservation, List<Entry> proposed) {
        reservations.put(reservation.id(), reservation);
        deadlines.computeIfAbsent(reservation.expiresAt(), ignored -> new LinkedHashSet<>()).add(reservation.id());
        proposed.forEach(this::replace);
    }

    public synchronized List<Hit> query(Rect bounds) {
        return query(bounds, Vertical.ALL);
    }

    public synchronized List<Hit> query(Rect bounds, Vertical height) {
        var matches = new TreeMap<Key, Hit>();
        int minX = chunk(bounds.x()), maxX = chunk(bounds.maxX());
        int minZ = chunk(bounds.z()), maxZ = chunk(bounds.maxZ());
        long area = ((long) maxX - minX + 1) * ((long) maxZ - minZ + 1);
        if (area > buckets.size()) {
            for (var item : buckets.entrySet()) {
                var bucket = item.getKey();
                if (bucket.x() >= minX && bucket.x() <= maxX && bucket.z() >= minZ && bucket.z() <= maxZ) {
                    collect(bounds, height, bucket, item.getValue(), matches);
                }
            }
        } else {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    var bucket = new Bucket(x, z);
                    collect(bounds, height, bucket, buckets.getOrDefault(bucket, Set.of()), matches);
                }
            }
        }
        return List.copyOf(matches.values());
    }

    private static void collect(Rect bounds, Vertical height, Bucket bucket,
                                Set<Entry> entries, Map<Key, Hit> matches) {
        for (var entry : entries) {
            if (matches.containsKey(entry.hit().claim().key())) continue;
            for (var prism : entry.geometry().get(bucket)) {
                if (prism.cells().intersects(bounds) && prism.height().intersect(height) != null) {
                    matches.put(entry.hit().claim().key(), entry.hit());
                    break;
                }
            }
        }
    }

    private Check checkEntries(List<Entry> proposed, long ownReservation) {
        var conflicts = new ArrayList<Conflict>();
        var checked = new HashMap<Bucket, List<Entry>>();
        for (var entry : proposed) {
            var peers = new TreeMap<Key, Entry>();
            for (var bucket : entry.geometry().keySet()) {
                for (var peer : buckets.getOrDefault(bucket, Set.of())) peers.put(peer.hit().claim().key(), peer);
                for (var peer : checked.getOrDefault(bucket, List.of())) peers.put(peer.hit().claim().key(), peer);
            }
            var key = entry.hit().claim().key();
            var current = entries.get(key);
            if (current != null && current.hit().reservationId() != 0 && current.hit().reservationId() != ownReservation) {
                conflicts.add(new Conflict(key, key, current.hit().reservationId()));
            }
            for (var peer : peers.values()) {
                var hit = peer.hit();
                if (key.equals(hit.claim().key()) || ownReservation != 0 && ownReservation == hit.reservationId()) continue;
                if (conflicts(entry, peer)) conflicts.add(new Conflict(key, hit.claim().key(), hit.reservationId()));
            }
            for (var bucket : entry.geometry().keySet()) checked.computeIfAbsent(bucket, ignored -> new ArrayList<>()).add(entry);
        }
        return new Check(conflicts);
    }

    private static boolean conflicts(Entry first, Entry second) {
        var a = first.hit().claim();
        var b = second.hit().claim();
        if (soft(a.role()) || soft(b.role())) return false;
        var shared = sharedJunctions(a, b);
        var from = first.geometry();
        var to = second.geometry();
        if (from.size() > to.size()) {
            from = second.geometry();
            to = first.geometry();
        }
        for (var item : from.entrySet()) {
            for (var peer : to.getOrDefault(item.getKey(), List.of())) {
                for (var own : item.getValue()) {
                    var area = own.cells().intersect(peer.cells());
                    if (area == null || own.height().intersect(peer.height()) == null) continue;
                    if (own.deck() == null || !own.deck().equals(peer.deck()) || !covers(shared, area, own.deck())) return true;
                }
            }
        }
        return false;
    }

    private static boolean soft(Role role) { return role == Role.TERRITORY || role == Role.ZONE; }

    private static Map<Integer, List<Rect>> sharedJunctions(Claim a, Claim b) {
        if (a.role() != Role.ROAD || b.role() != Role.ROAD || a.junctions().isEmpty() || b.junctions().isEmpty()) {
            return Map.of();
        }
        var right = new HashMap<String, List<Junction>>();
        for (var junction : b.junctions()) right.computeIfAbsent(junction.id(), ignored -> new ArrayList<>()).add(junction);
        var shared = new HashMap<Integer, List<Rect>>();
        for (var junction : a.junctions()) {
            for (var peer : right.getOrDefault(junction.id(), List.of())) {
                if (peer.y() != junction.y()) continue;
                var area = junction.footprint().intersect(peer.footprint());
                if (area != null) shared.computeIfAbsent(junction.y(), ignored -> new ArrayList<>()).add(area);
            }
        }
        return shared;
    }

    private static boolean covers(Map<Integer, List<Rect>> shared, Rect area, int deck) {
        var junctions = shared.get(deck);
        if (junctions == null) return false;
        for (long z = area.z(); z <= area.maxZ(); z++) {
            for (long x = area.x(); x <= area.maxX(); x++) {
                boolean contained = false;
                for (var junction : junctions) {
                    if (junction.contains((int) x, (int) z)) {
                        contained = true;
                        break;
                    }
                }
                if (!contained) return false;
            }
        }
        return true;
    }

    private void replace(Entry entry) {
        var key = entry.hit().claim().key();
        var previous = entries.get(key);
        if (previous != null) {
            if (previous.hit().reservationId() != 0) throw new IllegalArgumentException("Cannot replace a reservation");
            remove(previous);
        }
        entries.put(key, entry);
        for (var bucket : entry.geometry().keySet()) buckets.computeIfAbsent(bucket, ignored -> new LinkedHashSet<>()).add(entry);
    }

    private void remove(Entry entry) {
        entries.remove(entry.hit().claim().key());
        for (var bucket : entry.geometry().keySet()) {
            var members = buckets.get(bucket);
            members.remove(entry);
            if (members.isEmpty()) buckets.remove(bucket);
        }
    }

    private static List<Entry> compile(List<Claim> claims, long reservation, long expiresAt) {
        var unique = new LinkedHashMap<Key, Entry>();
        for (var claim : claims) {
            if (unique.putIfAbsent(claim.key(), compile(claim, reservation, expiresAt)) != null) {
                throw new IllegalArgumentException("Duplicate spatial claim key");
            }
        }
        return List.copyOf(unique.values());
    }

    private static Entry compile(Claim claim, long reservation, long expiresAt) {
        var geometry = new HashMap<Bucket, List<Prism>>();
        if (claim.shape() instanceof Rect rect) {
            Integer deck = claim.height().minY() == claim.height().maxY() ? claim.height().minY() : null;
            add(geometry, rect, claim.height(), deck);
        } else if (claim.shape() instanceof Columns columns) {
            for (var point : columns.cells()) {
                var height = point.height().intersect(claim.height());
                if (height == null) continue;
                Integer deck = point.height().minY() == point.height().maxY() ? point.height().minY() : null;
                add(geometry, new Rect(point.x(), point.z(), 1, 1), height, deck);
            }
        } else if (claim.shape() instanceof Corridor corridor) {
            if (corridor.fullHeight()) {
                int deck = corridor.points().get(0).y();
                add(geometry, corridor.bounds(), claim.height(), deck);
            } else {
                int radius = corridor.halfWidth();
                int size = radius + corridor.positiveWidth() + 1;
                for (var point : raster(corridor.points())) {
                    var height = new Vertical(point.y() - corridor.below(), point.y() + corridor.above()).intersect(claim.height());
                    if (height == null) continue;
                    add(geometry, new Rect(point.x() - radius, point.z() - radius, size, size), height, point.y());
                }
            }
        }
        if (geometry.isEmpty()) throw new IllegalArgumentException("Claim has no occupied columns at its height");
        return new Entry(new Hit(claim, reservation, expiresAt), geometry);
    }

    private static int chunk(int coordinate) { return Math.floorDiv(coordinate, CHUNK_SIDE); }

    private static void add(Map<Bucket, List<Prism>> geometry, Rect cells, Vertical height, Integer deck) {
        int x1 = chunk(cells.x()), z1 = chunk(cells.z()), x2 = chunk(cells.maxX()), z2 = chunk(cells.maxZ());
        if (((long) x2 - x1 + 1) * ((long) z2 - z1 + 1) > MAX_BUCKETS_PER_CLAIM) {
            throw new IllegalArgumentException("Spatial footprint spans too many chunks");
        }
        for (int z = z1; z <= z2; z++) {
            for (int x = x1; x <= x2; x++) {
                var bucket = new Bucket(x, z);
                var chunkRect = new Rect(x * CHUNK_SIDE, z * CHUNK_SIDE, CHUNK_SIDE, CHUNK_SIDE);
                geometry.computeIfAbsent(bucket, ignored -> new ArrayList<>()).add(new Prism(cells.intersect(chunkRect), height, deck));
                if (geometry.size() > MAX_BUCKETS_PER_CLAIM) throw new IllegalArgumentException("Spatial footprint spans too many chunks");
            }
        }
    }

    private static Collection<Waypoint> raster(List<Waypoint> points) {
        var cells = new LinkedHashSet<Waypoint>();
        var from = points.get(0);
        cells.add(from);
        for (int i = 1; i < points.size(); i++) {
            var to = points.get(i);
            long dx = Math.abs((long) to.x() - from.x()), dz = Math.abs((long) to.z() - from.z());
            if (dx + dz > MAX_COLUMNS) throw new IllegalArgumentException("Corridor segment is too long");
            int sx = Integer.compare(to.x(), from.x()), sz = Integer.compare(to.z(), from.z());
            int x = from.x(), z = from.z();
            long u = 0, v = 0;
            while (u < dx || v < dz) {
                long cross = (1 + 2 * u) * dz - (1 + 2 * v) * dx;
                if (cross == 0) {
                    int y = interpolate(from, to, u + v + 1, dx + dz);
                    cells.add(new Waypoint(x + sx, y, z));
                    cells.add(new Waypoint(x, y, z + sz));
                }
                if (cross <= 0) { x += sx; u++; }
                if (cross >= 0) { z += sz; v++; }
                cells.add(new Waypoint(x, interpolate(from, to, u + v, dx + dz), z));
                if (cells.size() > MAX_COLUMNS) throw new IllegalArgumentException("Corridor has too many columns");
            }
            cells.add(to);
            from = to;
        }
        return cells;
    }

    private static int interpolate(Waypoint a, Waypoint b, long progress, long total) {
        return (int) Math.round(a.y() + ((long) b.y() - a.y()) * (progress / (double) total));
    }
}
