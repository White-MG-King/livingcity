package com.livingcity.data;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.Random;

/** Standalone comparison of both solvers on an identical seeded terrain. */
public final class CityTerrainBenchmark {
    private static final int WIDTH = 49;
    private static final int SEED = 268628;
    private static final int ITERATIONS = 500;
    private static final int ROUNDS = 4;

    private static volatile int[] result;

    private final int[] original = new int[WIDTH * WIDTH];
    private final int[] low = new int[original.length];
    private final int[] high = new int[original.length];
    private final int[] desired = new int[original.length];

    private CityTerrainBenchmark() {
        Random random = new Random(SEED);
        for (int i = 0; i < original.length; i++) {
            int x = i % WIDTH, z = i / WIDTH;
            original[i] = 60 + (x + z) / 6 + random.nextInt(5);
            boolean fixed = x == 0 || x == WIDTH - 1 || z == 0 || z == WIDTH - 1;
            low[i] = original[i] - (fixed ? 0 : 3);
            high[i] = original[i] + (fixed ? 0 : 3);
            desired[i] = original[i] + random.nextInt(9) - 4;
        }
    }

    public static void main(String[] args) {
        CityTerrainTest.run();
        var benchmark = new CityTerrainBenchmark();
        CityTerrainTest.compare(benchmark.original, benchmark.low.clone(), benchmark.high.clone(),
                benchmark.desired, WIDTH, "benchmark grid");
        ThreadMXBean allocations = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!allocations.isThreadAllocatedMemoryEnabled()) {
            allocations.setThreadAllocatedMemoryEnabled(true);
        }
        Solver before = CityTerrainTest::reference;
        Solver after = CityTerrain::constrain;
        benchmark.run(before);
        benchmark.run(after);
        System.out.printf("Grid %dx%d, seed %d, %d warm-up iterations per solver, %d per measurement.%n",
                WIDTH, WIDTH, SEED, ITERATIONS, ITERATIONS);
        for (int round = 1; round <= ROUNDS; round++) {
            if (round % 2 == 1) {
                benchmark.measure(round, "before", before, allocations);
                benchmark.measure(round, "after", after, allocations);
            } else {
                benchmark.measure(round, "after", after, allocations);
                benchmark.measure(round, "before", before, allocations);
            }
        }
    }

    private void measure(int round, String label, Solver solver, ThreadMXBean allocations) {
        long threadId = Thread.currentThread().getId();
        long bytesBefore = allocations.getThreadAllocatedBytes(threadId);
        long start = System.nanoTime();
        run(solver);
        long elapsed = System.nanoTime() - start;
        long bytes = allocations.getThreadAllocatedBytes(threadId) - bytesBefore;
        System.out.printf(Locale.ROOT, "Round %d %s: %.1f us/op, %d bytes/op%n",
                round, label, elapsed / 1000.0 / ITERATIONS, bytes / ITERATIONS);
    }

    private void run(Solver solver) {
        for (int i = 0; i < ITERATIONS; i++) {
            // Both solvers mutate these bounds, so each call starts from the same inputs.
            result = solver.constrain(original, low.clone(), high.clone(), desired, WIDTH);
        }
    }

    @FunctionalInterface
    private interface Solver {
        int[] constrain(int[] original, int[] low, int[] high, int[] desired, int width);
    }
}
