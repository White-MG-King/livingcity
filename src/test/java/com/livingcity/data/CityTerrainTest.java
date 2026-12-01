package com.livingcity.data;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Random;

final class CityTerrainTest {
    static void run() {
        compare(new int[0], new int[0], new int[0], new int[0], 1, "empty grid");
        int[] flat = {64, 64, 64, 64, 64};
        compare(flat, new int[]{64, 62, 62, 62, 64}, new int[]{64, 69, 69, 69, 64},
                new int[]{69, 69, 69, 69, 69}, 1, "fixed endpoints");
        compare(flat, new int[]{64, 62, 62, 62, 72}, new int[]{64, 69, 69, 69, 72},
                flat, 5, "infeasible fixed endpoints");

        Random random = new Random(268628);
        for (int test = 0; test < 1000; test++) {
            int width = test % 16 + 1;
            int size = width * (random.nextInt(18) + 1);
            int[] original = new int[size];
            int[] low = new int[size];
            int[] high = new int[size];
            int[] desired = new int[size];
            for (int i = 0; i < size; i++) {
                original[i] = random.nextInt(19) - 9;
                boolean fixed = i % width == 0 || i % width == width - 1 || i < width || i >= size - width;
                low[i] = original[i] - (fixed ? 0 : random.nextInt(7));
                high[i] = original[i] + (fixed ? 0 : random.nextInt(7));
                if (test % 4 == 0 && random.nextInt(9) == 0) {
                    low[i] = high[i] = original[i] + 5;
                }
                desired[i] = original[i] + random.nextInt(19) - 9;
            }
            compare(original, low, high, desired, width, "seeded grid " + test);
        }
    }

    static void compare(int[] original, int[] low, int[] high, int[] desired, int width, String name) {
        int[] referenceLow = low.clone();
        int[] referenceHigh = high.clone();
        int[] expected = reference(original, referenceLow, referenceHigh, desired, width);
        int[] actual = CityTerrain.constrain(original, low, high, desired, width);
        if (!Arrays.equals(expected, actual) || !Arrays.equals(referenceLow, low) || !Arrays.equals(referenceHigh, high)) {
            throw new AssertionError("Terrain constraint changes result or interval updates for " + name);
        }
    }

    // Pre-optimization traversal, retained as the reference for queue and neighbor ordering.
    static int[] reference(int[] original, int[] low, int[] high, int[] desired, int width) {
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        boolean[] queued = new boolean[original.length];
        for (int i = 0; i < original.length; i++) queue.add(i);
        Arrays.fill(queued, true);
        while (!queue.isEmpty()) {
            int i = queue.remove();
            queued[i] = false;
            for (int n : neighbors(i, width, original.length)) {
                int step = Math.max(1, Math.abs(original[n] - original[i]));
                int min = Math.max(low[n], low[i] - step);
                int max = Math.min(high[n], high[i] + step);
                if (min > max) return null;
                if (min == low[n] && max == high[n]) continue;
                low[n] = min;
                high[n] = max;
                if (!queued[n]) { queue.add(n); queued[n] = true; }
            }
        }
        int[] heights = low.clone();
        for (int i = 0; i < original.length; i++) queue.add(i);
        Arrays.fill(queued, true);
        while (!queue.isEmpty()) {
            int i = queue.remove();
            queued[i] = false;
            int candidate = Math.min(high[i], desired[i]);
            int[] near = neighbors(i, width, original.length);
            for (int n : near) candidate = Math.min(candidate, heights[n] + Math.max(1, Math.abs(original[i] - original[n])));
            if (candidate <= heights[i]) continue;
            heights[i] = candidate;
            for (int n : near) {
                if (!queued[n]) { queue.add(n); queued[n] = true; }
            }
        }
        return heights;
    }

    private static int[] neighbors(int i, int width, int size) {
        int[] neighbors = new int[4];
        int n = 0;
        if (i % width != 0) neighbors[n++] = i - 1;
        if (i % width != width - 1) neighbors[n++] = i + 1;
        if (i >= width) neighbors[n++] = i - width;
        if (i + width < size) neighbors[n++] = i + width;
        return Arrays.copyOf(neighbors, n);
    }

}
