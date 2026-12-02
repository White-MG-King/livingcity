package citysim;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Objects;

/** Bounded batch bookkeeping. Its caller supplies an iterator of coordinates and owns all scheduling. */
public final class MapBatch {
    /** A plan may combine tile, land and region operations over its bounded chunk index. */
    public static final int CHUNK_LIMIT = 65_536;
    public static final int WORK_LIMIT = 3 * CHUNK_LIMIT;
    public static final int BUFFER_LIMIT = 1024;
    private static final int DISCOVERY_PER_POLL = 64;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_REGION_SIDE = DevelopmentRegion.MAX_SIDE;
    private static final int WORLD_LIMIT = 1_875_000;
    private static final int CHUNKS_PER_TILE = 8;
    private static final double EMERGENCY_MSPT = 49;

    public enum Kind { TILE, LAND, REGION }
    public enum Outcome { COMPLETED, SKIPPED, FAILED }

    public enum Preset {
        NORMAL(2, 1), ENHANCED(4, 2), MAXIMUM(8, Integer.MAX_VALUE);

        private final int mainBudgetMs;
        private final int background;

        Preset(int mainBudgetMs, int background) {
            this.mainBudgetMs = mainBudgetMs;
            this.background = background;
        }

        public int mainBudgetMs() { return mainBudgetMs; }

        public int backgroundLimit(int configured) { return Math.max(0, Math.min(background, configured)); }

        public int mainBudgetMs(double mspt) {
            if (!Double.isFinite(mspt) || mspt >= EMERGENCY_MSPT) return 0;
            return Math.min(mainBudgetMs, (int) Math.floor(EMERGENCY_MSPT - Math.max(0, mspt)));
        }
    }

    public record Work(Kind kind, int x, int z, int width, int depth) {
        public Work {
            Objects.requireNonNull(kind);
            int maxSize = kind == Kind.REGION ? MAX_REGION_SIDE : 1;
            if (width < 1 || depth < 1 || width > maxSize || depth > maxSize) {
                throw new IllegalArgumentException("Invalid batch work dimensions");
            }
            int scale = kind == Kind.TILE ? CHUNKS_PER_TILE : 1;
            if ((long) x * scale < -WORLD_LIMIT || (long) z * scale < -WORLD_LIMIT
                    || ((long) x + width) * scale > WORLD_LIMIT || ((long) z + depth) * scale > WORLD_LIMIT) {
                throw new IllegalArgumentException("Batch work outside the world");
            }
        }

        public Work(Kind kind, int x, int z) { this(kind, x, z, 1, 1); }
    }

    public static final class Token {
        private final Work work;
        private final int attempt;

        private Token(Work work, int attempt) {
            this.work = work;
            this.attempt = attempt;
        }

        public Work work() { return work; }

        public int attempt() { return attempt; }
    }

    public record Snapshot(String id, String status, Long total, long completed, long failed, long skipped,
                           int inflight, int queued, long elapsed, double throughput, String stage) {}

    private final String id;
    private final Preset preset;
    private final long started;
    private final HashSet<Work> seen = new HashSet<>();
    private final ArrayDeque<Token> waiting = new ArrayDeque<>();
    private final LinkedHashMap<Work, Token> active = new LinkedHashMap<>();
    private Iterator<Work> source;
    private int discovered;
    private long unique, completed, failed, skipped;
    private boolean exhausted, paused, cancelled;
    private String sourceStop;
    private Long stopped;

    public MapBatch(String id, Iterator<Work> source, Preset preset, long now) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Batch id is required");
        this.id = id;
        this.source = Objects.requireNonNull(source);
        this.preset = Objects.requireNonNull(preset);
        this.started = now;
    }

    public Preset preset() { return preset; }

    public synchronized Token poll(long now, double mspt, double guard, int workers, int busy) {
        if (paused || cancelled || stopped != null || !Double.isFinite(mspt) || !Double.isFinite(guard)
                || guard <= 0 || mspt >= EMERGENCY_MSPT || preset == Preset.NORMAL && mspt >= guard) return null;
        discover();
        finishIfDrained(now);
        if (busy >= workers || active.size() >= preset.backgroundLimit(workers)) return null;
        Token token = waiting.poll();
        if (token != null) active.put(token.work, token);
        return token;
    }

    private void discover() {
        if (source == null) return;
        try {
            for (int i = 0; i < DISCOVERY_PER_POLL && waiting.size() + active.size() < BUFFER_LIMIT; i++) {
                if (!source.hasNext()) {
                    exhausted = true;
                    source = null;
                    return;
                }
                if (discovered == WORK_LIMIT) {
                    sourceStop = "source_limit";
                    source = null;
                    return;
                }
                Work work = Objects.requireNonNull(source.next());
                discovered++;
                if (seen.add(work)) {
                    waiting.add(new Token(work, 1));
                    unique++;
                }
            }
        } catch (RuntimeException invalidSource) {
            sourceStop = "source_error";
            source = null;
        }
    }

    public boolean complete(Token token, Outcome outcome) { return complete(token, outcome, System.nanoTime()); }

    public synchronized boolean complete(Token token, Outcome outcome, long now) {
        Objects.requireNonNull(outcome);
        if (token == null || active.get(token.work) != token) return false;
        active.remove(token.work);
        switch (outcome) {
            case COMPLETED -> completed++;
            case SKIPPED -> skipped++;
            case FAILED -> {
                if (cancelled || token.attempt == MAX_ATTEMPTS) failed++;
                else waiting.add(new Token(token.work, token.attempt + 1));
            }
        }
        finishIfDrained(now);
        return true;
    }

    public synchronized boolean pause() {
        if (paused || cancelled || stopped != null) return false;
        paused = true;
        return true;
    }

    public synchronized boolean resume() {
        if (!paused || cancelled || stopped != null) return false;
        paused = false;
        return true;
    }

    public boolean cancel() { return cancel(System.nanoTime()); }

    public synchronized boolean cancel(long now) {
        if (cancelled || stopped != null) return false;
        cancelled = true;
        paused = false;
        source = null;
        seen.clear();
        skipped += waiting.size();
        waiting.clear();
        stopped = now;
        return true;
    }

    private void finishIfDrained(long now) {
        if (stopped == null && source == null && waiting.isEmpty() && active.isEmpty()) {
            stopped = now;
            paused = false;
            seen.clear();
        }
    }

    public synchronized Snapshot snapshot(long now) {
        String status = cancelled ? "cancelled" : stopped != null ? "done" : paused ? "paused"
                : source != null && waiting.isEmpty() && active.isEmpty() ? "discovering" : "running";
        Token work = active.isEmpty() ? waiting.peek() : active.values().iterator().next();
        String stage = work == null || cancelled
                ? sourceStop == null ? status : sourceStop
                : work.work.kind().name().toLowerCase(java.util.Locale.ROOT);
        long nanos = Math.max(0, (stopped == null ? now : stopped) - started);
        double throughput = nanos == 0 ? 0 : (completed + failed + skipped) * 1_000_000_000.0 / nanos;
        return new Snapshot(id, status, exhausted ? unique : null, completed, failed, skipped,
                active.size(), waiting.size(), nanos / 1_000_000, throughput, stage);
    }
}
