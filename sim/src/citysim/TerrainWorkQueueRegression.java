package citysim;

import static citysim.TerrainWorkQueue.Priority.P0;
import static citysim.TerrainWorkQueue.Priority.P1;
import static citysim.TerrainWorkQueue.Priority.P2;
import static citysim.TerrainWorkQueue.Priority.P3;

final class TerrainWorkQueueRegression {
    static void run() {
        dispatchRespectsLoadAndPriority();
        promotesAndCoalesces();
        shedsLowestPriority();
    }

    private static void dispatchRespectsLoadAndPriority() {
        TerrainWorkQueue<Integer, String> queue = new TerrainWorkQueue<>();
        queue.offer(3, "third", P3);
        queue.offer(2, "second", P2);
        queue.offer(1, "first", P1);
        require(queue.poll(41, 45, 0, 3) == null, "Near the guard only P0 can start");
        queue.offer(0, "urgent", P0);
        require(queue.poll(45, 45, 0, 3) == null, "At the guard even P0 must wait");
        require(queue.poll(40, 45, 3, 3) == null, "A busy worker pool cannot accept work");
        var urgent = queue.poll(41, 45, 0, 3);
        require(urgent.key() == 0, "P0 can use an idle worker near the guard");
        var first = queue.poll(40, 45, 1, 3);
        require(first.key() == 1, "P1 must precede P2 and P3");
        require(queue.poll(40, 45, 2, 3) == null, "Background requests share one slot");
        queue.offer(4, "other urgent", P0);
        var otherUrgent = queue.poll(40, 45, 2, 3);
        require(otherUrgent.key() == 4, "An active background request does not block P0");
        require(queue.complete(first), "Completion frees a worker slot");
        var second = queue.poll(40, 45, 2, 3);
        require(second.key() == 2, "P2 starts before P3 when background work finishes");
        require(queue.complete(second) && queue.complete(urgent) && queue.complete(otherUrgent),
                "Every issued token can be completed");
        var third = queue.poll(40, 45, 0, 3);
        require(third.key() == 3 && queue.complete(third), "P3 eventually starts");
    }

    private static void promotesAndCoalesces() {
        TerrainWorkQueue<Integer, String> queue = new TerrainWorkQueue<>();
        queue.offer(10, "initial", P3);
        queue.offer(20, "urgent first", P0);
        queue.offer(10, "urgent replacement", P0);
        queue.offer(10, "should be ignored", P1);
        require(queue.size() == 2, "Duplicates occupy only one queued slot per key");
        var first = queue.poll(43, 45, 0, 2);
        require(first.key() == 20 && queue.complete(first), "Promotion preserves FIFO among urgent requests");
        var promoted = queue.poll(43, 45, 0, 2);
        require(promoted.key() == 10 && promoted.value().equals("urgent replacement"),
                "Promotion passes the newer request to the worker");
        queue.offer(10, "busy", P0);
        require(queue.size() == 0, "Busy key is merged");
        require(queue.complete(promoted) && !queue.complete(promoted), "A token can only complete once");
        queue.offer(10, "urgent replacement", P0);
        var retry = queue.poll(43, 45, 0, 2);
        require(retry.equals(promoted) && !queue.complete(promoted) && queue.complete(retry),
                "A stale token cannot complete a newer request for the same key and value");
        var metrics = queue.metrics();
        require(metrics.offered() == 6 && metrics.coalesced() == 3 && metrics.promoted() == 1
                        && metrics.dispatched() == 3 && metrics.completed() == 3 && metrics.dropped() == 0,
                "Coalescing, promotions and completions are counted");
    }

    private static void shedsLowestPriority() {
        TerrainWorkQueue<Integer, Integer> queue = new TerrainWorkQueue<>();
        queue.offer(-1, -1, P1);
        for (int i = 0; i < 1023; i++) require(queue.offer(i, i, P3), "Queue accepts up to 1024 keys");
        require(!queue.offer(1023, 1023, P3), "A full queue rejects equal-priority work");
        require(queue.offer(2000, 2000, P0), "P0 evicts one P3 when full");
        require(queue.size() == 1024 && queue.metrics().dropped() == 2, "Queue remains bounded and counts both drops");
        var urgent = queue.poll(43, 45, 0, 1);
        require(urgent.key() == 2000 && queue.complete(urgent), "Urgent work survives eviction");
        var first = queue.poll(40, 45, 0, 1);
        require(first.key() == -1 && queue.complete(first), "Eviction preserves P1 work");
        var next = queue.poll(40, 45, 0, 1);
        require(next.key() == 1 && queue.complete(next), "Oldest P3 work was evicted");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
