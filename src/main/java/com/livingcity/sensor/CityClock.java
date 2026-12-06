package com.livingcity.sensor;

/** 每个存档独立的城市时钟。余数只表示距下一完整周期的进度。 */
public final class CityClock {
    public static final int TICKS_PER_CYCLE = 1200;
    private static final int[] SPEEDS = {1, 5, 10, 1000};
    private static final long BUDGET_NANOS = 2_000_000L;
    /** At most one normal-speed cycle of catch-up protection, never an unbounded stall. */
    private static final long MAX_COOLDOWN_TICKS = TICKS_PER_CYCLE;
    private static final long RESUME_GAP_NANOS = 1_000_000_000L;
    private int speed = 1;
    private boolean stepRequested;
    private boolean pendingDecision, manualDecision;
    private int remainder;
    private long cooldownTicks;
    private int sampleTicks;
    private int sampleUnits;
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

    public int nextSpeed() {
        for (int value : SPEEDS) if (value > speed) return value;
        return SPEEDS[0];
    }

    public boolean setSpeed(int requested) {
        if (requested == 0) {
            speed = 0;
            stepRequested = false;
            manualDecision = false;
            cooldownTicks = 0;
            sampleTicks = sampleUnits = 0;
            effectiveSpeed = 0;
            sampled = false;
            return true;
        }
        for (int value : SPEEDS) {
            if (value == requested) {
                if (speed != value) {
                    speed = value;
                    stepRequested = false;
                    // A user-requested speed change is a fresh start, not an old penalty.
                    cooldownTicks = 0;
                    sampleTicks = sampleUnits = 0;
                    effectiveSpeed = value;
                    sampled = false;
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

    public boolean requestStep() {
        if (speed != 0 || stepRequested || suspended()) return false;
        stepRequested = true;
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
        if (stepRequested) {
            stepRequested = false;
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
            boolean due = stepRequested;
            stepRequested = false;
            return due;
        }
        int units = speed;
        if (cooldownTicks > 0) {
            cooldownTicks--;
            units = 1;
        }
        sampleUnits += units;
        if (++sampleTicks == 20) {
            effectiveSpeed = sampleUnits / (double) sampleTicks;
            sampled = true;
            sampleTicks = sampleUnits = 0;
        }
        // 最高档小于 1200，每 tick 至多一个完整周期；降档不会遗留整周期债务。
        remainder += units;
        if (remainder < TICKS_PER_CYCLE) return false;
        remainder -= TICKS_PER_CYCLE;
        return true;
    }

    public void recordCycleCost(long nanos) {
        if (speed > 1 && nanos > BUDGET_NANOS) {
            cooldownTicks = Math.min(MAX_COOLDOWN_TICKS, (nanos - 1) / BUDGET_NANOS);
        }
    }
}
