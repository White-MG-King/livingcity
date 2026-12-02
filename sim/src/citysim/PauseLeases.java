package citysim;

import java.util.HashMap;
import java.util.Map;

/** Temporary holds never overwrite the user's requested clock speed. */
public final class PauseLeases {
    private record Lease(String owner, long expires) {}
    private final Map<String, Lease> leases = new HashMap<>();

    public boolean acquire(String owner, String key, long now, long lifetime) {
        if (owner == null || key == null || owner.length() > 96 || key.length() > 96 || lifetime <= 0) return false;
        expire(now);
        var old = leases.get(key);
        if (old != null && !old.owner().equals(owner) || old == null && leases.size() >= 128) return false;
        leases.put(key, new Lease(owner, now > Long.MAX_VALUE - lifetime ? Long.MAX_VALUE : now + lifetime));
        return true;
    }

    public void release(String owner, String key) {
        var old = leases.get(key);
        if (old != null && old.owner().equals(owner)) leases.remove(key);
    }

    public void releaseOwner(String owner) { leases.entrySet().removeIf(item -> item.getValue().owner().equals(owner)); }
    public boolean contains(String owner, String key, long now) {
        expire(now);
        var lease = leases.get(key);
        return lease != null && lease.owner().equals(owner);
    }
    public int owned(String owner, long now) {
        expire(now);
        return (int) leases.values().stream().filter(lease -> lease.owner().equals(owner)).count();
    }
    public boolean renew(String owner, String key, long now, long lifetime) {
        return contains(owner, key, now) && acquire(owner, key, now, lifetime);
    }
    public int active(long now) { expire(now); return leases.size(); }
    private void expire(long now) { leases.values().removeIf(lease -> lease.expires() <= now); }
}
