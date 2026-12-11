package com.livingcity.data;

import citysim.PlanningGrid;
import citysim.PlanningGrid.Cell;
import citysim.PlanningGrid.Span;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

/** Derived frontier of vacant cells sharing a side with a committed block. */
final class LayeredGridFrontier {
    private record Entry(Cell cell, int neighbors) {
        int layer() { return PlanningGrid.layer(cell); }
        int distance() { return Math.abs(cell.i()) + Math.abs(cell.j()); }
    }

    private static final Comparator<Entry> INNER_FIRST = Comparator.comparingInt(Entry::layer)
            .thenComparing(Comparator.comparingInt(Entry::neighbors).reversed())
            .thenComparingInt(Entry::distance)
            .thenComparingInt(entry -> entry.cell().i())
            .thenComparingInt(entry -> entry.cell().j());

    private final HashSet<Cell> occupied = new HashSet<>();
    private final HashMap<Cell, Entry> entries = new HashMap<>();
    private final NavigableSet<Entry> ordered = new TreeSet<>(INNER_FIRST);
    private Entry cursor;

    boolean occupied(Cell cell) { return occupied.contains(cell); }
    void restart() { cursor = null; }

    void add(Span span) {
        for (var cell : span.cells()) {
            if (occupied.add(cell)) refreshAround(cell);
        }
    }

    void remove(Span span) {
        for (var cell : span.cells()) {
            if (occupied.remove(cell)) refreshAround(cell);
        }
        restart();
    }

    List<Cell> nextBatch(int limit) {
        if (ordered.isEmpty()) return List.of();
        var result = new ArrayList<Cell>(Math.min(limit, ordered.size()));
        var previous = cursor;
        append(previous == null ? ordered.iterator() : ordered.tailSet(previous, false).iterator(), result, limit);
        if (previous != null && result.size() < limit) append(ordered.headSet(previous, true).iterator(), result, limit);
        return result;
    }

    private void append(Iterator<Entry> rows, List<Cell> result, int limit) {
        while (rows.hasNext() && result.size() < limit) {
            cursor = rows.next();
            result.add(cursor.cell());
        }
    }

    private void refreshAround(Cell cell) {
        refresh(cell);
        for (var neighbor : PlanningGrid.neighbors(cell)) refresh(neighbor);
    }

    private void refresh(Cell cell) {
        var old = entries.remove(cell);
        if (old != null) ordered.remove(old);
        if (occupied(cell)) return;
        int sides = 0;
        for (var neighbor : PlanningGrid.neighbors(cell)) if (occupied(neighbor)) sides++;
        if (sides == 0) return;
        var updated = new Entry(cell, sides);
        entries.put(cell, updated);
        ordered.add(updated);
    }

}
