package citysim;

import java.util.List;

/** Checks that redevelopment refuses every protected or destructive merge and only allows safe consolidation. */
public final class RedevelopmentTest {
    private RedevelopmentTest() {}

    public static void run() {
        unbuiltInteriorReservationsMayBeConsolidated();
        protectedAndBuiltRoadsAreRefused();
        occupiedAndProtectedLandIsRefused();
        transactionOnlyCommitsWhenFeasible();
        System.out.println("REDEVELOPMENT PASS: unbuilt interior roads consolidate, protected roads, player property, history and demolition are refused");
    }

    /** An unbuilt local reservation inside a merge carries no work, so it may be consolidated. */
    private static void unbuiltInteriorReservationsMayBeConsolidated() {
        var proposal = new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(11, false, false),
                        new Redevelopment.RemovableRoad(12, false, false)),
                0, 0, 0, true, true);
        var result = Redevelopment.evaluate(proposal);
        check(result.feasible(), "an unbuilt interior merge must be feasible: " + result.reason());
        check(result.removableRoads().size() == 2, "both unbuilt reservations must be removable");
        check(result.blockers().isEmpty(), "a feasible merge must report no blockers");
        check(result.demolitionCost() == 0, "consolidating unbuilt reservations must cost no demolition");
    }

    /** A protected corridor and an already built road must never be removed. */
    private static void protectedAndBuiltRoadsAreRefused() {
        var arterial = Redevelopment.evaluate(new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(21, false, true)), 0, 0, 0, true, true));
        check(!arterial.feasible() && arterial.blockers().contains(Redevelopment.Blocker.PROTECTED_ROAD),
                "a protected arterial corridor must block the merge");
        check(arterial.removableRoads().isEmpty(), "a protected road must not be listed as removable");

        var built = Redevelopment.evaluate(new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(22, true, false)), 0, 0, 0, true, true));
        check(!built.feasible() && built.blockers().contains(Redevelopment.Blocker.OCCUPIED),
                "removing a built road is demolition and must be refused");
        check(built.removableRoads().isEmpty(), "a built road must not be listed as removable");

        // A mixed proposal keeps only the safe part removable but is still blocked as a whole.
        var mixed = Redevelopment.evaluate(new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(23, false, false),
                        new Redevelopment.RemovableRoad(24, false, true)), 0, 0, 0, true, true));
        check(!mixed.feasible() && mixed.removableRoads().equals(List.of(23L)),
                "only the unbuilt, unprotected road may be listed as removable");
    }

    /** Player property, protected history, lost connectivity and territory are all hard refusals. */
    private static void occupiedAndProtectedLandIsRefused() {
        check(Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 3, 0, 0, true, true))
                        .blockers().contains(Redevelopment.Blocker.OCCUPIED),
                "committed buildings must block the merge");
        check(Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 0, 1, 0, true, true))
                        .blockers().contains(Redevelopment.Blocker.PLAYER_PROPERTY),
                "a player structure must block the merge");
        check(Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 0, 0, 1, true, true))
                        .blockers().contains(Redevelopment.Blocker.HISTORICAL),
                "a protected historical facility must block the merge");
        check(Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 0, 0, 0, false, true))
                        .blockers().contains(Redevelopment.Blocker.TERRITORY),
                "a merge outside the territory must block");
        check(Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 0, 0, 0, true, false))
                        .blockers().contains(Redevelopment.Blocker.CONNECTIVITY),
                "a merge that breaks connectivity must block");
        // Every refusal states a reason rather than silently doing nothing.
        var refused = Redevelopment.evaluate(new Redevelopment.Proposal(List.of(), 2, 1, 0, true, true));
        check(!refused.reason().isEmpty() && refused.demolitionCost() > 0,
                "a refused merge must report its reason and demolition cost");
    }

    /** The transaction interface must refuse to commit anything that is not already feasible. */
    private static void transactionOnlyCommitsWhenFeasible() {
        var safe = Redevelopment.prepare(1, 2, new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(31, false, false)), 0, 0, 0, true, true));
        check(safe.committable() && safe.retiredRoads().equals(List.of(31L)),
                "a feasible transaction must be committable");

        var unsafe = Redevelopment.prepare(1, 2, new Redevelopment.Proposal(
                List.of(new Redevelopment.RemovableRoad(32, true, false)), 1, 0, 0, true, true));
        check(!unsafe.committable(), "an infeasible transaction must never be committable");
        check(unsafe.retiredRoads().isEmpty(), "an infeasible transaction must retire nothing");
    }

    private static void check(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
