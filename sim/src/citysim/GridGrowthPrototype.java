package citysim;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight two-dimensional prototype comparing the current incremental road-growth approach
 * with grid-anchored growth.
 *
 * <p>This is a throwaway validation harness, not production code. It exists because AGENTS.md
 * requires substantial algorithm changes to be validated on representative growth scenarios before
 * they are implemented, and because compiling is not evidence that a layout is coherent.
 *
 * <p>Run with {@code java citysim.GridGrowthPrototype}.
 */
public final class GridGrowthPrototype {
    private GridGrowthPrototype() {}

    /** One committed road segment in the prototype. */
    private record Road(int x1, int z1, int x2, int z2, int redline) {
        boolean horizontal() { return z1 == z2; }
        int length() { return Math.abs(x2 - x1) + Math.abs(z2 - z1); }
    }

    private record Outcome(int blocks, int roads, int roadLength, int reusedSides,
                           double lengthPerArea, int maxManhattanFromHall, boolean snakeLike,
                           int sharedBoundaries, List<String> log) {}

    public static void main(String[] args) {
        int spacing = 32, redline = 4;
        System.out.println("=== growth comparison: spacing=" + spacing + " redline=" + redline + " ===");
        for (int target : new int[]{10, 50, 100, 500}) {
            var incremental = growIncremental(target, spacing, redline);
            var grid = growGrid(target, spacing, redline);
            System.out.printf("target=%-4d incremental: blocks=%-4d roads=%-5d len=%-6d len/area=%.4f snake=%-5s shared=%d%n",
                    target, incremental.blocks(), incremental.roads(), incremental.roadLength(),
                    incremental.lengthPerArea(), incremental.snakeLike(), incremental.sharedBoundaries());
            System.out.printf("             grid       : blocks=%-4d roads=%-5d len=%-6d len/area=%.4f snake=%-5s shared=%d%n",
                    grid.blocks(), grid.roads(), grid.roadLength(), grid.lengthPerArea(),
                    grid.snakeLike(), grid.sharedBoundaries());
        }
    }

    /**
     * Approximates the shipped algorithm: extend from the frontier, always preferring the nearest
     * open side to the hall, reusing a boundary road only when the span matches exactly.
     */
    private static Outcome growIncremental(int target, int spacing, int redline) {
        var roads = new LinkedHashMap<String, Road>();
        var blocks = new ArrayList<int[]>();
        var log = new ArrayList<String>();
        // Grow one block at a time from the hall's first block, always choosing the nearest open side.
        int[] cursor = {0, 0};
        var occupied = new LinkedHashSet<String>();
        int reused = 0, shared = 0;
        int guard = 0;
        while (blocks.size() < target && guard++ < target * 40) {
            int i = cursor[0], j = cursor[1];
            String key = i + "," + j;
            if (occupied.contains(key)) {
                // Walk outward along a spiral until a free cell appears.
                int[] next = nextFree(occupied);
                cursor[0] = next[0];
                cursor[1] = next[1];
                continue;
            }
            int x1 = i * spacing, z1 = j * spacing;
            int x2 = x1 + spacing, z2 = z1 + spacing;
            // Each side may already exist as a neighbour's boundary; the shipped side() only reuses
            // exact matches, so count the ones that already exist.
            int sides = 0;
            for (var side : List.of(
                    new Road(x1, z1, x2, z1, redline), new Road(x2, z1, x2, z2, redline),
                    new Road(x1, z2, x2, z2, redline), new Road(x1, z1, x1, z2, redline))) {
                String id = side.x1 + "," + side.z1 + "," + side.x2 + "," + side.z2;
                if (roads.containsKey(id)) { reused++; shared++; } else { roads.put(id, side); sides++; }
            }
            occupied.add(key);
            blocks.add(new int[]{i, j});
            log.add("block " + i + "," + j + " newSides=" + sides);
            // Advance along one bearing at a time: this is the snake the task warns about.
            cursor[0] = i + 1;
        }
        return summarize(blocks, new ArrayList<>(roads.values()), reused, shared, log);
    }

    /**
     * Grid-anchored growth: every block occupies a base cell whose walls lie on grid lines, so a
     * neighbour always shares the boundary road exactly and no cell can be skipped.
     */
    private static Outcome growGrid(int target, int spacing, int redline) {
        var roads = new LinkedHashMap<String, Road>();
        var blocks = new ArrayList<int[]>();
        var log = new ArrayList<String>();
        var occupied = new LinkedHashSet<String>();
        int reused = 0, shared = 0;
        // Breadth-first over the grid keeps growth two-dimensional instead of a single bearing.
        var queue = new ArrayDeque<int[]>();
        queue.add(new int[]{0, 0});
        while (blocks.size() < target && !queue.isEmpty()) {
            var cell = queue.remove();
            int i = cell[0], j = cell[1];
            String key = i + "," + j;
            if (occupied.contains(key)) continue;
            int x1 = i * spacing, z1 = j * spacing;
            int x2 = x1 + spacing, z2 = z1 + spacing;
            int sides = 0;
            for (var side : List.of(
                    new Road(x1, z1, x2, z1, redline), new Road(x2, z1, x2, z2, redline),
                    new Road(x1, z2, x2, z2, redline), new Road(x1, z1, x1, z2, redline))) {
                String id = side.x1 + "," + side.z1 + "," + side.x2 + "," + side.z2;
                if (roads.containsKey(id)) { reused++; shared++; } else { roads.put(id, side); sides++; }
            }
            occupied.add(key);
            blocks.add(new int[]{i, j});
            log.add("block " + i + "," + j + " newSides=" + sides);
            queue.add(new int[]{i + 1, j});
            queue.add(new int[]{i - 1, j});
            queue.add(new int[]{i, j + 1});
            queue.add(new int[]{i, j - 1});
        }
        return summarize(blocks, new ArrayList<>(roads.values()), reused, shared, log);
    }

    private static int[] nextFree(Set<String> occupied) {
        for (int ring = 1; ring < 200; ring++) {
            for (int j = -ring; j <= ring; j++) {
                for (int i = -ring; i <= ring; i++) {
                    if (Math.max(Math.abs(i), Math.abs(j)) != ring) continue;
                    if (!occupied.contains(i + "," + j)) return new int[]{i, j};
                }
            }
        }
        throw new IllegalStateException("no free cell");
    }

    private static Outcome summarize(List<int[]> blocks, List<Road> roads, int reused, int shared, List<String> log) {
        int length = roads.stream().mapToInt(Road::length).sum();
        int area = 0;
        for (var block : blocks) area += 32 * 32;
        int maxManhattan = blocks.stream().mapToInt(b -> Math.abs(b[0]) + Math.abs(b[1])).max().orElse(0);
        // A layout is snake-like when its blocks occupy a thin band on one axis.
        int minI = blocks.stream().mapToInt(b -> b[0]).min().orElse(0);
        int maxI = blocks.stream().mapToInt(b -> b[0]).max().orElse(0);
        int minJ = blocks.stream().mapToInt(b -> b[1]).min().orElse(0);
        int maxJ = blocks.stream().mapToInt(b -> b[1]).max().orElse(0);
        int spanI = maxI - minI + 1, spanJ = maxJ - minJ + 1;
        boolean snake = blocks.size() > 4 && Math.min(spanI, spanJ) <= 2;
        return new Outcome(blocks.size(), roads.size(), length, reused,
                area == 0 ? 0 : length / (double) area, maxManhattan, snake, shared, log);
    }

    /** Minimal double-ended queue so the prototype has no dependency on the mod's own collections. */
    private static final class ArrayDeque<T> {
        private final List<T> items = new ArrayList<>();
        private int head;

        void add(T item) { items.add(item); }

        T remove() { return items.get(head++); }

        boolean isEmpty() { return head >= items.size(); }
    }
}
