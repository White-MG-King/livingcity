package citysim;

import java.util.List;
import java.util.stream.IntStream;

final class MapBatchRegression {
    private static final long START = 20_000_000;

    static void run() {
        lifecycle();
        presets();
        boundedDiscovery();
        validateWork();
    }

    private static void lifecycle() {
        var first = new MapBatch.Work(MapBatch.Kind.TILE, 1, 2);
        var second = new MapBatch.Work(MapBatch.Kind.LAND, -1, -2);
        var third = new MapBatch.Work(MapBatch.Kind.REGION, -1, 0, 3, 4);
        var batch = new MapBatch("lifecycle", List.of(first, first, second, third).iterator(), MapBatch.Preset.NORMAL, START);
        require(batch.snapshot(START).total() == null && batch.snapshot(START).status().equals("discovering"),
                "Undiscovered work has an unknown total");
        require(batch.poll(START, 45, 45, 8, 0) == null, "Normal mode honors the soft guard");
        var token = batch.poll(START, 30, 45, 8, 0);
        require(token.work().equals(first) && batch.snapshot(START).total() == 3, "Discovery deduplicates work");
        require(batch.pause() && !batch.pause() && batch.snapshot(START).status().equals("paused"),
                "Pause is an idempotent state transition");
        require(batch.poll(START, 30, 45, 8, 0) == null
                && batch.complete(token, MapBatch.Outcome.COMPLETED, START), "Pause permits in-flight work to settle");
        require(batch.resume() && !batch.resume(), "Paused work resumes once");
        var attempt = batch.poll(START, 30, 45, 8, 0);
        require(attempt.work().equals(second) && batch.complete(attempt, MapBatch.Outcome.FAILED, START),
                "Failure returns work to the queue");
        var skipped = batch.poll(START, 30, 45, 8, 0);
        require(skipped.work().equals(third) && batch.complete(skipped, MapBatch.Outcome.SKIPPED, START),
                "Retries do not skip over waiting work");
        var retry = batch.poll(START, 30, 45, 8, 0);
        require(retry.attempt() == 2 && !batch.complete(attempt, MapBatch.Outcome.COMPLETED, START)
                && batch.complete(retry, MapBatch.Outcome.FAILED, START), "Stale completion cannot finish a retry");
        var lastAttempt = batch.poll(START, 30, 45, 8, 0);
        long finished = START + 2_000_000_000;
        require(lastAttempt.attempt() == 3 && batch.complete(lastAttempt, MapBatch.Outcome.FAILED, finished),
                "Retries stop after the third attempt");
        var snapshot = batch.snapshot(finished + 100_000_000);
        require(snapshot.status().equals("done") && snapshot.completed() == 1 && snapshot.skipped() == 1
                && snapshot.failed() == 1 && snapshot.inflight() == 0 && snapshot.elapsed() == 2000
                && snapshot.throughput() == 1.5 && !batch.cancel(finished), "Terminal counters and elapsed time are fixed");
    }

    private static void presets() {
        for (var preset : MapBatch.Preset.values()) {
            var batch = new MapBatch("preset", items(16), preset, START);
            int cap = preset.backgroundLimit(4);
            require(batch.poll(START, 49, 45, 4, 0) == null, "All modes stop at the emergency threshold");
            require(batch.poll(START, 30, 45, 4, 4) == null, "Work must fit the existing worker pool");
            MapBatch.Token first = null;
            double mspt = preset == MapBatch.Preset.NORMAL ? 40 : 47;
            for (int i = 0; i < cap; i++) {
                var token = batch.poll(START, mspt, 45, 4, i);
                require(token != null, "Preset did not use its permitted concurrency");
                if (first == null) first = token;
            }
            require(batch.poll(START, mspt, 45, 4, 0) == null && batch.cancel(START + 1_000_000)
                    && batch.poll(START, 20, 45, 4, 0) == null, "Cancellation stops dispatch without forgetting in-flight work");
            require(batch.complete(first, MapBatch.Outcome.FAILED, START + 2_000_000)
                    && !batch.complete(first, MapBatch.Outcome.COMPLETED, START + 2_000_000)
                    && batch.snapshot(START).status().equals("cancelled") && batch.snapshot(START).failed() == 1,
                    "Cancellation settles in-flight work without retries");
        }
        require(MapBatch.Preset.NORMAL.mainBudgetMs() == 2 && MapBatch.Preset.ENHANCED.mainBudgetMs() == 4
                && MapBatch.Preset.MAXIMUM.mainBudgetMs() == 8
                && MapBatch.Preset.MAXIMUM.mainBudgetMs(47.5) == 1 && MapBatch.Preset.MAXIMUM.mainBudgetMs(49) == 0,
                "Budget respects the emergency margin");
    }

    private static void boundedDiscovery() {
        var batch = new MapBatch("limit", items(MapBatch.WORK_LIMIT + 1), MapBatch.Preset.MAXIMUM, START);
        for (int i = 0; i < MapBatch.WORK_LIMIT; i++) {
            var token = batch.poll(START, 10, 45, 8, 0);
            require(token != null && batch.snapshot(START).queued() < MapBatch.BUFFER_LIMIT,
                    "Batch must discover within its pending buffer");
            batch.complete(token, MapBatch.Outcome.COMPLETED, START);
        }
        var status = batch.snapshot(START);
        require(status.total() == null && status.completed() == MapBatch.WORK_LIMIT
                && status.status().equals("done") && status.stage().equals("source_limit"),
                "An overlong source stops at the cap and reports the unknown total");
    }

    private static java.util.Iterator<MapBatch.Work> items(int count) {
        return IntStream.range(0, count).mapToObj(i -> new MapBatch.Work(MapBatch.Kind.LAND, i, 0)).iterator();
    }

    private static void validateWork() {
        try {
            new MapBatch.Work(MapBatch.Kind.REGION, 0, 0, 34, 1);
            throw new AssertionError("Oversized region accepted");
        } catch (IllegalArgumentException expected) { }
        try {
            new MapBatch.Work(MapBatch.Kind.TILE, Integer.MAX_VALUE, 0);
            throw new AssertionError("Out-of-range tile wrapped coordinates");
        } catch (IllegalArgumentException expected) { }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
