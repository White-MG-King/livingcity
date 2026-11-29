package citysim;

import java.util.*;

/** City-owned slots. Metadata is opaque to the headless core; all mutations are transactional. */
public final class Stockpile {
    public record Goods(String item, int count, int max, String data) {
        public Goods {
            if (item == null || !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || count < 1 || max < 1 || max > 1024 || count > max)
                throw new IllegalArgumentException("Invalid inventory stack");
            data = data == null ? "" : data;
            if (data.length() > 1048576) throw new IllegalArgumentException("Item metadata too large");
        }
        public Goods withCount(int n) { return new Goods(item, n, max, data); }
        public boolean same(Goods other) { return item.equals(other.item) && max == other.max && data.equals(other.data); }
    }
    public record Slot(int index, Goods goods) {}
    public record State(int capacity, List<Slot> slots, Map<String, List<Goods>> reservations) {}
    private final TreeMap<Integer, Goods> slots = new TreeMap<>();
    private final TreeMap<String, List<Goods>> reservations = new TreeMap<>();
    private int capacity = 9;
    private long revision;
    public long revision(){return revision;}
    public int capacity() { return capacity; }
    public int used() { return slots.size(); }
    public Goods get(int slot) { return slots.get(slot); }
    public List<Slot> entries() { return slots.entrySet().stream().map(e -> new Slot(e.getKey(), e.getValue())).toList(); }
    public long count(String item) { return count(Set.of(item)); }
    public long count(Set<String> items) { return slots.values().stream().filter(g -> g.data().isEmpty() && items.contains(g.item())).mapToLong(Goods::count).sum(); }
    public State save() { return new State(capacity, entries(), Map.copyOf(reservations)); }
    public void restore(State state) {
        if (state == null || state.capacity < 0 || state.capacity > 100000 || state.slots == null || state.slots.size() > state.capacity)
            throw new IllegalArgumentException("Invalid warehouse capacity");
        slots.clear(); reservations.clear(); capacity = state.capacity;revision++;
        for (Slot slot : state.slots) if (slot.index < 0 || slot.index >= capacity || slot.goods == null || slots.putIfAbsent(slot.index, slot.goods) != null)
            throw new IllegalArgumentException("Invalid warehouse slot");
        if (state.reservations != null) state.reservations.forEach((id, goods) -> reservations.put(id, List.copyOf(goods)));
    }
    public boolean canAdd(List<Goods> goods) {
        var copy = new TreeMap<>(slots);
        for (Goods stack : goods) if (!insert(copy, capacity, stack)) return false;
        for (var reservation : reservations.values()) for (Goods stack : reservation) if (!insert(copy, capacity, stack)) return false;
        return true;
    }
    public boolean add(Goods goods) { return add(List.of(goods)); }
    public boolean add(List<Goods> goods) {
        if (!canAdd(goods)) return false;
        for (Goods stack : goods) insert(slots, capacity, stack);
        revision++;
        return true;
    }
    public boolean reserve(String id, List<Goods> output) {
        if (reservations.containsKey(id) || !canAdd(output)) return false;
        reservations.put(id, List.copyOf(output)); return true;
    }
    public boolean reserved(String id) { return reservations.containsKey(id); }
    public void cancelReservation(String id) { reservations.remove(id); }
    public boolean deliver(String id) {
        var goods = reservations.remove(id);
        if (goods == null) return false;
        if (add(goods)) return true;
        reservations.put(id, goods); return false;
    }
    /** Used by player clicks: respect output reservations and update only this slot. */
    public boolean set(int slot, Goods goods) {
        if (slot < 0 || slot >= capacity) return false;
        var previous = slots.remove(slot);
        if (goods != null) slots.put(slot, goods);
        if (canAdd(List.of())) {revision++;return true;}
        slots.remove(slot); if (previous != null) slots.put(slot, previous); return false;
    }
    /** The player may fill a reserved output slot; the processing job then waits for space. */
    public void setPlayerSlot(int slot, Goods goods) {
        if(slot<0||slot>=capacity) { if(goods!=null)throw new IllegalArgumentException("Slot unavailable");return; }
        if(goods==null)slots.remove(slot);else slots.put(slot,goods);revision++;
    }
    public Goods takeSlot(int index, int amount) {
        var old = slots.get(index);
        if (old == null || amount <= 0) return null;
        int count = Math.min(amount, old.count);
        if (count == old.count) slots.remove(index); else slots.put(index, old.withCount(old.count - count));
        revision++;return old.withCount(count);
    }
    public boolean take(Set<String> items, int count) {
        if (count < 0 || count(items) < count) return false;
        for (var iterator = slots.entrySet().iterator(); iterator.hasNext() && count > 0;) {
            var entry = iterator.next(); var goods = entry.getValue();
            if (!goods.data.isEmpty() || !items.contains(goods.item)) continue;
            int n = Math.min(count, goods.count); count -= n;
            if (n == goods.count) iterator.remove(); else entry.setValue(goods.withCount(goods.count - n));
        }
        revision++;return true;
    }
    public boolean take(String item, int count) { return take(Set.of(item), count); }
    public List<Goods> extract(Set<String> items,int count) {
        if(count<0||count(items)<count)return List.of();
        var result=new ArrayList<Goods>();
        for(var slot:entries())if(count>0&&slot.goods.data.isEmpty()&&items.contains(slot.goods.item)) {
            var taken=takeSlot(slot.index,Math.min(count,slot.goods.count));result.add(taken);count-=taken.count;
        }
        return List.copyOf(result);
    }
    public List<Goods> resize(int next) {
        if (next < 0 || next > 100000) throw new IllegalArgumentException("Invalid capacity");
        if(next>=capacity){capacity=next;revision++;return List.of();}
        capacity = next;
        var compact = new TreeMap<Integer, Goods>(); var overflow = new ArrayList<Goods>();
        for (Goods stack : slots.values()) {
            // Preserve every item when shrinking, compacting compatible stacks first.
            int remaining = stack.count;
            for (var e : compact.entrySet()) if (e.getValue().same(stack)) {
                int amount = Math.min(remaining, stack.max - e.getValue().count);
                if (amount > 0) { e.setValue(stack.withCount(e.getValue().count + amount)); remaining -= amount; }
                if (remaining == 0) break;
            }
            if (remaining > 0) {
                if (compact.size() < capacity) compact.put(compact.size(), stack.withCount(remaining));
                else overflow.add(stack.withCount(remaining));
            }
        }
        slots.clear(); slots.putAll(compact); revision++;return List.copyOf(overflow);
    }
    private static boolean insert(TreeMap<Integer, Goods> into, int capacity, Goods stack) {
        int left = stack.count;
        for (var e : into.entrySet()) if (e.getValue().same(stack)) {
            int n = Math.min(left, stack.max - e.getValue().count);
            if (n > 0) { e.setValue(stack.withCount(e.getValue().count + n)); left -= n; }
            if (left == 0) return true;
        }
        if (left == 0) return true;
        for (int i = 0; i < capacity; i++) if (!into.containsKey(i)) { into.put(i, stack.withCount(left)); return true; }
        return false;
    }
    public static List<Goods> stacks(String item, long count, int max) {
        if (count < 0 || count > 1000000) throw new IllegalArgumentException("Item amount outside limit");
        var result = new ArrayList<Goods>();
        while (count > 0) { int n = (int) Math.min(count, max); result.add(new Goods(item, n, max, "")); count -= n; }
        return List.copyOf(result);
    }
}
