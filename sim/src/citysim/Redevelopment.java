package citysim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Feasibility checks and a transaction interface for merging previously developed blocks.
 *
 * <p>This version deliberately implements no demolition and no relocation. It answers whether a
 * merge would be legal and what it would cost, and it exposes the transaction shape a later
 * version will commit. That keeps ordinary redevelopment from ever removing a protected arterial
 * road, a strategic corridor, a player-owned structure or a protected historical facility.
 *
 * <p>A merge may only retire interior local roads that have not been built yet. An unbuilt
 * reservation carries no physical work and no economic capacity, so consolidating it is safe.
 *
 * <p>Pure Java, no Minecraft types.
 */
public final class Redevelopment {

    /** Why a proposed merge cannot proceed. */
    public enum Blocker {
        /** A protected arterial, strategic or otherwise essential road lies inside the merge. */
        PROTECTED_ROAD,
        /** The merged area would lose the connectivity a building or a block depends on. */
        CONNECTIVITY,
        /** A player-owned or player-protected structure stands inside the merge. */
        PLAYER_PROPERTY,
        /** A building the policy marks as historically protected stands inside the merge. */
        HISTORICAL,
        /** Committed buildings would have to be demolished, which this version does not perform. */
        OCCUPIED,
        /** The merged span is outside the owning city's territory. */
        TERRITORY
    }

    /**
     * One road that would be retired by a merge.
     *
     * @param id        road identifier
     * @param built     whether the road has already been materialized in the world
     * @param essential whether the road is an arterial, a strategic corridor or otherwise protected
     */
    public record RemovableRoad(long id, boolean built, boolean essential) {}

    /**
     * The outcome of evaluating a merge. {@code feasible} is only true when the merge needs no
     * demolition, no relocation and no protected removal, so a caller may commit it unchanged.
     */
    public record Feasibility(boolean feasible, List<Blocker> blockers, List<Long> removableRoads,
                              int buildingsInside, long landArea, double demolitionCost,
                              double lostCapacity, String reason) {
        public Feasibility {
            blockers = List.copyOf(blockers);
            removableRoads = List.copyOf(removableRoads);
            Objects.requireNonNull(reason);
        }
    }

    /**
     * A proposed merge, described by the roads that would be retired and the buildings involved.
     *
     * @param retiredRoads     roads fully inside the merged span
     * @param buildingsInside  committed buildings standing inside the merged span
     * @param playerStructures player-owned structures inside the merged span
     * @param historical       buildings the policy marks as historically protected
     * @param insideTerritory  whether the whole merged span lies in the owning city's territory
     * @param keepsConnectivity whether every remaining block keeps road access
     */
    public record Proposal(List<RemovableRoad> retiredRoads, int buildingsInside, int playerStructures,
                           int historical, boolean insideTerritory, boolean keepsConnectivity) {
        public Proposal {
            retiredRoads = List.copyOf(retiredRoads);
        }
    }

    private Redevelopment() {}

    /**
     * Evaluates a merge without changing anything.
     *
     * <p>Only unbuilt, non-essential interior reservations may be consolidated in this version, so
     * a feasible result never implies demolition. Any occupied, protected or disconnected case is
     * reported as blocked with its reasons, which is what a future redevelopment transaction will
     * need before it may commit.
     */
    public static Feasibility evaluate(Proposal proposal) {
        var blockers = new ArrayList<Blocker>();
        var removable = new ArrayList<Long>();
        double demolition = 0;
        double lost = 0;
        if (!proposal.insideTerritory()) blockers.add(Blocker.TERRITORY);
        if (!proposal.keepsConnectivity()) blockers.add(Blocker.CONNECTIVITY);
        if (proposal.playerStructures() > 0) blockers.add(Blocker.PLAYER_PROPERTY);
        if (proposal.historical() > 0) blockers.add(Blocker.HISTORICAL);
        for (var road : proposal.retiredRoads()) {
            if (road.essential()) {
                blockers.add(Blocker.PROTECTED_ROAD);
                continue;
            }
            if (road.built()) {
                // Removing a built road is demolition, which this version does not perform.
                blockers.add(Blocker.OCCUPIED);
                demolition += 1;
                continue;
            }
            removable.add(road.id());
        }
        if (proposal.buildingsInside() > 0) {
            blockers.add(Blocker.OCCUPIED);
            demolition += proposal.buildingsInside();
        }
        boolean feasible = blockers.isEmpty();
        String reason = feasible
                ? "可合并：" + removable.size() + " 条未建内部道路预留可整合"
                : describe(blockers);
        return new Feasibility(feasible, blockers, removable, proposal.buildingsInside(),
                0, demolition, lost, reason);
    }

    private static String describe(List<Blocker> blockers) {
        var parts = new ArrayList<String>();
        for (var blocker : blockers) {
            parts.add(switch (blocker) {
                case PROTECTED_ROAD -> "包含受保护的主干或战略道路";
                case CONNECTIVITY -> "会破坏剩余街区的道路连通";
                case PLAYER_PROPERTY -> "范围内有玩家建筑";
                case HISTORICAL -> "范围内有受保护的历史设施";
                case OCCUPIED -> "需要拆除已建成内容（本版本不执行）";
                case TERRITORY -> "超出城市领地";
            });
        }
        return String.join("；", parts);
    }

    /**
     * The transaction a later version will commit. This version only validates it; nothing here
     * removes a road, a building or an economic capacity.
     */
    public record Transaction(long blockA, long blockB, List<Long> retiredRoads, Feasibility feasibility) {
        public Transaction {
            retiredRoads = List.copyOf(retiredRoads);
            Objects.requireNonNull(feasibility);
        }

        public boolean committable() { return feasibility.feasible(); }
    }

    /** Builds the transaction for a merge, refusing anything that is not already feasible. */
    public static Transaction prepare(long blockA, long blockB, Proposal proposal) {
        var feasibility = evaluate(proposal);
        return new Transaction(blockA, blockB, feasibility.removableRoads(), feasibility);
    }
}
