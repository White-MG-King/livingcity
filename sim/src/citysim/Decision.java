package citysim;

/**
 * Outcome of one candidate review or one transaction of the v2 planner. Distinguishes three
 * states the terrain policy requires: a candidate is valid, rejected for a confirmed reason, or
 * deferred because an observation or a budget is missing.
 */
public record Decision(Outcome outcome, String reason, int retryTicks) {
    public enum Outcome { ACCEPTED, REJECTED, DEFERRED }

    public static Decision accepted(String reason) { return new Decision(Outcome.ACCEPTED, reason, 0); }

    public static Decision rejected(String reason) { return new Decision(Outcome.REJECTED, reason, 0); }

    public static Decision deferred(String reason, int retryTicks) {
        return new Decision(Outcome.DEFERRED, reason, Math.max(1, retryTicks));
    }

    public boolean accepted() { return outcome == Outcome.ACCEPTED; }
    public boolean rejected() { return outcome == Outcome.REJECTED; }
    public boolean deferred() { return outcome == Outcome.DEFERRED; }
}
