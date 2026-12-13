package citysim;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Bounded server-thread queue for terrain work submitted to an existing worker pool. */
public final class TerrainWorkQueue<K, V> {
    public enum Priority { P0, P1, P2, P3 }

    public record Token<K, V>(K key, V value, Priority priority) {}

    public record Metrics(int queued, int inFlight, long offered, long dispatched, long completed,
                          long coalesced, long promoted, long dropped, long oldestQueuedNanos) {}

    private static final Priority[] PRIORITIES = Priority.values();
    private static final int CAPACITY = 1024;
    private static final double NEAR_GUARD = 0.9;

    private final EnumMap<Priority, LinkedHashMap<K, Token<K, V>>> buckets = new EnumMap<>(Priority.class);
    private final Map<K, Token<K, V>> queued = new HashMap<>();
    private final Map<K, Token<K, V>> inFlight = new HashMap<>();
    private final Map<K, Long> queuedAt = new HashMap<>();
    private int background;
    private long offered, dispatched, completed, coalesced, promoted, dropped;

    public TerrainWorkQueue() {
        for (Priority priority : PRIORITIES) buckets.put(priority, new LinkedHashMap<>());
    }

    /** Returns true when the request is accepted or merged with existing work. */
    public boolean offer(K key, V value, Priority priority) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        Objects.requireNonNull(priority);
        offered++;
        if (inFlight.containsKey(key)) {
            coalesced++;
            return true;
        }
        Token<K, V> previous = queued.get(key);
        if (previous != null) {
            coalesced++;
            if (priority.compareTo(previous.priority()) >= 0) return true;
            buckets.get(previous.priority()).remove(key);
            promoted++;
        } else if (queued.size() == CAPACITY && !evictLowerPriority(priority)) {
            dropped++;
            return false;
        }
        if (previous == null) queuedAt.put(key, System.nanoTime());
        var token = new Token<>(key, value, priority);
        queued.put(key, token);
        buckets.get(priority).put(key, token);
        return true;
    }

    private boolean evictLowerPriority(Priority priority) {
        for (int i = PRIORITIES.length - 1; i > priority.ordinal(); i--) {
            var entries = buckets.get(PRIORITIES[i]).values().iterator();
            if (entries.hasNext()) {
                K key = entries.next().key();
                queued.remove(key);
                queuedAt.remove(key);
                entries.remove();
                dropped++;
                return true;
            }
        }
        return false;
    }

    /**
     * Dispatches work when the server and worker pool can accept it. At 90% of the MSPT guard,
     * only P0 may start. P1 through P3 share one active slot even when more workers are idle.
     */
    public Token<K, V> poll(double mspt, double guard, int busy, int workers) {
        return poll(mspt, guard, busy, workers, 1);
    }

    public Token<K, V> poll(double mspt, double guard, int busy, int workers, int backgroundLimit) {
        if (!Double.isFinite(mspt) || !Double.isFinite(guard) || guard <= 0
                || mspt >= guard || Math.max(busy, inFlight.size()) >= workers) return null;
        boolean urgentOnly = background >= Math.max(1, backgroundLimit) || mspt >= guard * NEAR_GUARD;
        for (Priority priority : PRIORITIES) {
            if (urgentOnly && priority != Priority.P0) break;
            var entries = buckets.get(priority).values().iterator();
            if (!entries.hasNext()) continue;
            Token<K, V> token = entries.next();
            entries.remove();
            queued.remove(token.key());
            inFlight.put(token.key(), token);
            if (priority != Priority.P0) background++;
            dispatched++;
            return token;
        }
        return null;
    }

    /** Releases a dispatched key exactly once, even if an older token is returned late. */
    public boolean complete(Token<K, V> token) {
        if (token == null || inFlight.get(token.key()) != token) return false;
        inFlight.remove(token.key());
        queuedAt.remove(token.key());
        if (token.priority() != Priority.P0) background--;
        completed++;
        return true;
    }

    public int size() {
        return queued.size();
    }

    public long queuedAt(Token<K, V> token) { return queuedAt.getOrDefault(token.key(), System.nanoTime()); }

    public boolean hasUrgent() {
        return !buckets.get(Priority.P0).isEmpty();
    }

    public Metrics metrics() {
        long now = System.nanoTime();
        long oldest = 0;
        for (long at : queuedAt.values()) {
            long age = now - at;
            if (age > oldest) oldest = age;
        }
        return new Metrics(queued.size(), inFlight.size(), offered, dispatched, completed, coalesced, promoted, dropped, oldest);
    }

    /** Read-only diagnostic: whether this key is queued or in flight. */
    public boolean contains(K key) {
        return queued.containsKey(key) || inFlight.containsKey(key);
    }

    /** One queued or in-flight task as seen by the audit. Read-only. */
    public record AuditEntry<K>(K key, Priority priority, long ageNanos, boolean inFlight) {}

    /** Read-only audit snapshot of every incomplete task. Server-thread only. */
    public java.util.List<AuditEntry<K>> audit() {
        long now = System.nanoTime();
        var out = new java.util.ArrayList<AuditEntry<K>>(queuedAt.size());
        for (var entry : queuedAt.entrySet()) {
            boolean flight = inFlight.containsKey(entry.getKey());
            var token = flight ? inFlight.get(entry.getKey()) : queued.get(entry.getKey());
            if (token == null) continue;
            out.add(new AuditEntry<>(entry.getKey(), token.priority(), now - entry.getValue(), flight));
        }
        return out;
    }

    /** Read-only: current count of dispatched non-P0 tasks sharing the background slot. */
    public int background() {
        return background;
    }
}
