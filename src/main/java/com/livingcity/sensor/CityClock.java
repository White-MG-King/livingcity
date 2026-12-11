package com.livingcity.sensor;

/** 每个存档独立的城市时钟。余数只表示距下一完整周期的进度。 */
public final class CityClock {
    public static final int TICKS_PER_CYCLE = 1200;
    /** One logical cycle per second. The shared web map offers this as "1 周期/秒". */
    public static final int CYCLES_PER_SECOND = 60;
    private static final int[] SPEEDS = {1, 5, 10, CYCLES_PER_SECOND, 100, 1000};
    public static final int MAX_MANUAL_STEPS = 100_000;
    private static final long BUDGET_NANOS = 2_000_000L;
    /** At most one normal-speed cycle of catch-up protection, never an unbounded stall. */
    private static final long MAX_COOLDOWN_TICKS = TICKS_PER_CYCLE;
    private static final long RESUME_GAP_NANOS = 1_000_000_000L;
    private int speed = 1;
    private int manualSteps;
    private boolean pendingDecision, manualDecision;
    private int remainder;
    private long cooldownTicks;
    private long sampleStart, completedInWindow;
    private double cyclesPerSecond, lastCycleMillis;
    private double effectiveSpeed = 1;
    private boolean sampled;
    private long lastTickNanos;
    private boolean wasSuspended;
    private final citysim.PauseLeases pauses = new citysim.PauseLeases();

    public citysim.PauseLeases pauses() { return pauses; }
    public boolean suspended() { return pauses.active(System.nanoTime()) > 0; }
    public boolean running() { return speed != 0 && !suspended(); }

    public int speed() { return speed; }
    public int remainder() { return remainder; }
    public boolean pendingDecision() { return pendingDecision; }
    public boolean manualDecision() { return manualDecision; }
    public double effectiveSpeed() { return effectiveSpeed; }
    public boolean sampled() { return sampled; }
    public double cyclesPerSecond() { return cyclesPerSecond; }
    public double lastCycleMillis() { return lastCycleMillis; }
    public int stepsRemaining() { return manualSteps + (manualDecision ? 1 : 0); }

    private void resetSample() {
        sampleStart = 0;
        completedInWindow = 0;
        cyclesPerSecond = 0;
        effectiveSpeed = 0;
        sampled = false;
    }

    /** Measures committed cycles against wall time, including waits for logical placement. */
    public void sampleWallTime() {
        long now = System.nanoTime();
        if (suspended()) {
            resetSample();
            return;
        }
        if (sampleStart == 0) {
            sampleStart = now;
            return;
        }
        long window = speed == 0 ? 1_000_000_000L
                : Math.max(1_000_000_000L, 120_000_000_000L / speed);
        long elapsed = now - sampleStart;
        if (elapsed >= window) {
            cyclesPerSecond = completedInWindow * 1e9 / elapsed;
            effectiveSpeed = cyclesPerSecond * TICKS_PER_CYCLE / 20.0;
            sampled = true;
            sampleStart = now;
            completedInWindow = 0;
        }
    }

    public int nextSpeed() {
        for (int value : SPEEDS) if (value > speed) return value;
        return SPEEDS[0];
    }

    public boolean setSpeed(int requested) {
        if (requested == 0) {
            speed = 0;
            manualSteps = 0;
            manualDecision = false;
            cooldownTicks = 0;
            resetSample();
            return true;
        }
        for (int value : SPEEDS) {
            if (value == requested) {
                if (speed != value) {
                    speed = value;
                    manualSteps = 0;
                    manualDecision = false;
                    cooldownTicks = 0;
                    resetSample();
                }
                return true;
            }
        }
        return false;
    }

    public void restore(int requested, int fraction) {
        if (!setSpeed(requested)) setSpeed(1);
        remainder = Math.max(0, Math.min(TICKS_PER_CYCLE - 1, fraction));
    }

    public boolean requestStep() { return requestSteps(1); }

    public boolean requestSteps(int count) {
        if (count < 1 || count > MAX_MANUAL_STEPS || speed != 0 || stepsRemaining() > 0 || suspended()) return false;
        manualSteps = count;
        resetSample();
        return true;
    }

    public void restoreDecision(boolean pending, boolean manual) {
        pendingDecision = pending;
        manualDecision = pending && manual;
    }

    /** Keep one due slot open while the bounded logical decision is still being prepared. */
    public boolean decisionDue() {
        if (!pendingDecision) {
            pendingDecision = tick();
            manualDecision = pendingDecision && speed == 0;
            return pendingDecision;
        }
        if (suspended()) return false;
        if (speed == 0 && !manualDecision && manualSteps > 0) {
            manualSteps--;
            manualDecision = true;
        }
        return speed != 0 || manualDecision;
    }

    public void finishDecision() {
        pendingDecision = false;
        manualDecision = false;
    }

    public boolean tick() {
        long now = System.nanoTime();
        boolean longGap = lastTickNanos != 0 && now - lastTickNanos > RESUME_GAP_NANOS;
        lastTickNanos = now;
        boolean suspended = suspended();
        boolean resumed = wasSuspended && !suspended;
        wasSuspended = suspended;
        if (suspended) return false;
        // Do not carry an old throttling penalty across a menu pause or a detail-window hold.
        if (longGap || resumed) cooldownTicks = 0;
        if (speed == 0) {
            if (manualSteps == 0) return false;
            manualSteps--;
            return true;
        }
        int units = speed;
        if (cooldownTicks > 0) {
            cooldownTicks--;
            units = 1;
        }
        // 最高档小于 1200，每 tick 至多一个完整周期；降档不会遗留整周期债务。
        remainder += units;
        if (remainder < TICKS_PER_CYCLE) return false;
        remainder -= TICKS_PER_CYCLE;
        return true;
    }

    public void recordCycleCost(long nanos) { recordCycleCost(nanos, BUDGET_NANOS); }

    void recordCycleCost(long nanos, long budgetNanos) {
        completedInWindow++;
        lastCycleMillis = nanos / 1_000_000.0;
        if (speed > 1 && nanos > budgetNanos) {
            cooldownTicks = Math.min(MAX_COOLDOWN_TICKS, (nanos - 1) / budgetNanos);
        }
    }
}
