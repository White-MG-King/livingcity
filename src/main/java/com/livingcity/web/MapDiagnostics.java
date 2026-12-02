package com.livingcity.web;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

/** Session-local measurements. Callers record whole operations, including failures or early exits when applicable. */
public final class MapDiagnostics {
    public enum Stage { SEED, SURFACE, LOAD_WAIT, FEATURE, CLASSIFY, REGION, CACHE, QUEUE, POOL_WAIT, RASTER, ENCODE, SERIALIZE, IO, HTTP }

    public record Measurement(long operations, long units, long wallNanos, Long cpuNanos, Long allocatedBytes,
                              long cpuSamples, long allocationSamples, Double unitsPerSecond) {}

    private static final class Counter {
        final LongAdder operations = new LongAdder();
        final LongAdder units = new LongAdder();
        final LongAdder wallNanos = new LongAdder();
        final LongAdder cpuNanos = new LongAdder();
        final LongAdder allocatedBytes = new LongAdder();
        final LongAdder cpuSamples = new LongAdder();
        final LongAdder allocationSamples = new LongAdder();

        void add(long count, long wall, long cpu, long allocated) {
            operations.increment();
            units.add(count);
            wallNanos.add(wall);
            if (cpu >= 0) {
                cpuNanos.add(cpu);
                cpuSamples.increment();
            }
            if (allocated >= 0) {
                allocatedBytes.add(allocated);
                allocationSamples.increment();
            }
        }

        Measurement value() {
            long elapsed = wallNanos.sum(), count = units.sum();
            long cpuCount = cpuSamples.sum(), allocationCount = allocationSamples.sum();
            return new Measurement(operations.sum(), count, elapsed,
                    cpuCount == 0 ? null : cpuNanos.sum(), allocationCount == 0 ? null : allocatedBytes.sum(),
                    cpuCount, allocationCount, elapsed == 0 ? null : count * 1_000_000_000.0 / elapsed);
        }
    }

    private final Map<Stage, Counter> stages = new EnumMap<>(Stage.class);
    private final java.lang.management.ThreadMXBean threads;
    private final ThreadMXBean allocation;

    public MapDiagnostics() { this(false); }

    public MapDiagnostics(boolean detailed) {
        for (Stage stage : Stage.values()) stages.put(stage, new Counter());
        var bean = detailed ? ManagementFactory.getThreadMXBean() : null;
        threads = bean != null && bean.isCurrentThreadCpuTimeSupported() ? bean : null;
        allocation = bean instanceof ThreadMXBean extended && extended.isThreadAllocatedMemorySupported() ? extended : null;
    }

    public long start() { return System.nanoTime(); }

    public void finish(Stage stage, long started) { finish(stage, started, 1); }

    public void finish(Stage stage, long started, long units) {
        stages.get(stage).add(units, System.nanoTime() - started, -1, -1);
    }

    public Scope measure(Stage stage) { return measure(stage, 1); }

    public Scope measure(Stage stage, long units) { return new Scope(stages.get(Objects.requireNonNull(stage)), units); }

    /** A stage appears only after it has been measured. Active workers may continue adding data during a snapshot. */
    public Map<Stage, Measurement> snapshot() {
        var measured = new EnumMap<Stage, Measurement>(Stage.class);
        stages.forEach((stage, counter) -> {
            var value = counter.value();
            if (value.operations() > 0) measured.put(stage, value);
        });
        return Map.copyOf(measured);
    }

    private long cpu() { return threads == null ? -1 : threads.getCurrentThreadCpuTime(); }

    private long allocated() { return allocation == null ? -1 : allocation.getThreadAllocatedBytes(Thread.currentThread().getId()); }

    /** Use on a single thread. Repeated close calls leave the first measurement intact. */
    public final class Scope implements AutoCloseable {
        private final Counter counter;
        private final long started, cpuStarted, allocationStarted, units;
        private boolean open = true;

        private Scope(Counter counter, long units) {
            this.counter = counter;
            this.units = units;
            cpuStarted = cpu();
            allocationStarted = allocated();
            started = System.nanoTime();
        }

        @Override
        public void close() {
            if (!open) return;
            open = false;
            long wall = System.nanoTime() - started;
            long cpuElapsed = cpuStarted < 0 ? -1 : cpu() - cpuStarted;
            long allocatedBytes = allocationStarted < 0 ? -1 : allocated() - allocationStarted;
            counter.add(units, wall, cpuElapsed, allocatedBytes);
        }
    }
}
