package citysim;

import citysim.RoadNetwork.Budget;
import citysim.RoadNetwork.Candidate;
import citysim.RoadNetwork.Direction;
import citysim.RoadNetwork.Ground;
import citysim.RoadNetwork.NodeType;
import citysim.RoadNetwork.Plan;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Proposal;
import citysim.RoadNetwork.Reason;
import citysim.RoadNetwork.Spec;
import citysim.RoadNetwork.State;

import java.util.List;

public final class RoadNetworkRegression {
    private RoadNetworkRegression() {}

    public static void main(String[] args) {
        run();
        if (args.length != 0 && args[0].equals("--benchmark")) benchmark();
    }

    static void run() {
        legacyTopologyAndReload();
        extensionPlanning();
        junctionSplit();
        rejectionReasons();
        specifications();
        System.out.println("ROAD NETWORK PASS: legacy topology, extension candidates, junction split, grade/space rejection and reload");
    }

    private static void legacyTopologyAndReload() {
        var roads = new RoadNetwork();
        int owner = 1;
        require(roads.replaceLegacy(owner, 7, List.of(
                List.of(new Point(0, 64, 0), new Point(4, 64, 0)),
                List.of(new Point(4, 64, 0), new Point(8, 64, 0)),
                List.of(new Point(4, 64, 0), new Point(4, 64, 4)))), "Legacy lines were rejected");
        long junction = roads.snapshot().nodes().stream().filter(node -> node.type() == NodeType.JUNCTION)
                .findFirst().orElseThrow().id();
        var ends = roads.extensionEnds(owner);
        require(ends.size() == 3 && ends.stream().noneMatch(node -> node.id() == junction),
                "Legacy junction was not shared or became an extension end");
        require(roads.connected(junction, roads.extensionEnds(owner).get(0).id(), false),
                "Delivered legacy lines were not connected");
        var saved = roads.snapshot();
        var restored = new RoadNetwork(saved);
        require(restored.snapshot().nodes().equals(saved.nodes())
                && restored.snapshot().segments().equals(saved.segments())
                && restored.snapshot().nextId() == saved.nextId(), "Road snapshot did not restore exactly");
        require(restored.replaceLegacy(owner, 7, List.of()), "Legacy group could not be withdrawn");
        require(restored.segments().isEmpty() && restored.extensionEnds(owner).isEmpty(),
                "Withdrawn legacy road left nodes or segments");
    }

    private static void extensionPlanning() {
        var roads = new RoadNetwork();
        int owner = 2;
        require(roads.replaceLegacy(owner, 1, List.of(
                List.of(new Point(0, 64, 0), new Point(16, 64, 0)))), "Delivered road could not seed extension");
        long tip = roads.extensionEnds(owner).stream().filter(node -> node.point().x() == 16)
                .findFirst().orElseThrow().id();
        Ground flat = new Ground(64, true, 256, 0);
        Proposal extension = roads.propose(owner, Spec.basic(), List.of(new Candidate(tip, Direction.EAST, 8)),
                new Budget(4, 64, 16, 80), (x, z) -> flat, plan -> true);
        require(extension.plan() != null && extension.plan().from() == tip && extension.plan().target() == null,
                "Extension did not start at the delivered tip");
        var planned = roads.addPlan(extension.plan());
        require(planned != null && planned.state() == State.PLANNED && roads.connected(tip, planned.to(), true),
                "Planned road did not join the delivered node");
        require(!roads.connected(tip, planned.to(), false), "A planned road counted as delivered");
        require(roads.extensionEnds(owner).stream().noneMatch(node -> node.id() == planned.to()),
                "An unmaterialized planned tip was offered as a proven extension end");
        require(!roads.cancel(owner + 1, planned.id()) && roads.cancel(owner, planned.id())
                && roads.segment(planned.id()).state() == State.CANCELLED
                && !roads.connected(tip, planned.to(), true), "Cancel was not owner scoped or left the graph connected");

        var access = new RoadNetwork().seedAccess(owner, new Point(0, 64, 0));
        require(access.type() == NodeType.ACCESS && access.owner() == owner, "Access seeding did not create an access node");
    }

    private static void junctionSplit() {
        var roads = new RoadNetwork();
        int owner = 3;
        require(roads.replaceLegacy(owner, 1, List.of(
                List.of(new Point(0, 64, 0), new Point(8, 64, 0)))), "Delivered line was rejected");
        var access = roads.seedAccess(owner, new Point(4, 64, 4));
        Ground flat = new Ground(64, true, 256, 0);
        Proposal proposal = roads.propose(owner, Spec.basic(), List.of(new Candidate(access.id(), Direction.NORTH, 4)),
                new Budget(4, 16, 8, 40), (x, z) -> flat, plan -> true);
        require(proposal.plan() != null && proposal.plan().target() != null && proposal.plan().target().segment() != 0,
                "A proven interior contact was not found");
        int before = roads.segments().size();
        var branch = roads.addPlan(proposal.plan());
        require(branch != null && roads.segments().size() == before + 2,
                "Connecting at an interior point did not split the delivered road");
        long junction = branch.to();
        require(roads.node(junction).type() == NodeType.JUNCTION,
                "Split point was not promoted to a junction");
        var legacy = roads.segments().stream().filter(segment -> segment.legacy()).toList();
        require(legacy.size() == 2 && legacy.stream().allMatch(segment -> segment.state() == State.DELIVERED)
                && roads.connected(junction, branch.from(), true)
                && roads.connected(junction, legacy.get(0).from(), false)
                && roads.connected(junction, legacy.get(1).to(), false),
                "Junction split lost a branch or delivery state");
    }

    private static void rejectionReasons() {
        var roads = new RoadNetwork();
        int owner = 4;
        var access = roads.seedAccess(owner, new Point(0, 64, 0));
        var candidate = List.of(new Candidate(access.id(), Direction.EAST, 8));
        var budget = new Budget(4, 64, 16, 80);
        require(roads.propose(owner, Spec.basic(), candidate, budget, (x, z) -> null, plan -> true).reason() == Reason.UNKNOWN,
                "Unknown terrain was treated as passable");
        require(roads.propose(owner, Spec.basic(), candidate, budget,
                (x, z) -> new Ground(64, false, 0, 0), plan -> true).reason() == Reason.ROAD_TERRAIN,
                "Blocked terrain was accepted");
        require(roads.propose(owner, Spec.basic(), candidate, budget,
                (x, z) -> new Ground(64 + x, true, 256, 0), plan -> true).reason() == Reason.GRADE,
                "Excessive grade was accepted");
        require(roads.propose(owner, Spec.basic(), candidate, budget,
                (x, z) -> new Ground(64, true, 256, 0), plan -> false).reason() == Reason.SPACE,
                "Corridor conflict was ignored");
        require(roads.propose(owner, Spec.basic(), candidate, new Budget(4, 4, 8, 80),
                (x, z) -> new Ground(64, true, 256, 0), plan -> true).reason() == Reason.BUDGET,
                "Probe budget was exceeded");
        require(roads.propose(owner, Spec.basic(), List.of(new Candidate(access.id(), Direction.EAST, 8)),
                new Budget(4, 64, 16, 4), (x, z) -> new Ground(64, true, 256, 0), plan -> true).reason() == Reason.BUDGET,
                "Cost budget was exceeded");
        require(roads.propose(owner + 1, Spec.basic(), candidate, budget,
                (x, z) -> new Ground(64, true, 256, 0), plan -> true).reason() == Reason.NO_ENDPOINT,
                "Another owner reused an extension end");
    }

    private static void specifications() {
        var basic = Spec.basic();
        require(basic.paveWidth() == 1 && basic.reserveWidth() == 1 && basic.capacity() == 12,
                "Basic road specification drifted");
        reject(() -> new Spec("bad", 1, 2, 65, 0.5, 0, 10, true, 1, 0.1, "founding"));
        reject(() -> new Spec("bad", 1, 4, 3, 0.5, 0, 10, true, 1, 0.1, "founding"));
        reject(() -> new Spec("bad", 1, 1, 3, -0.1, 0, 10, true, 1, 0.1, "founding"));
        reject(() -> new Spec("bad", 0, 1, 1, 0.5, 0, 10, true, 1, 0.1, "founding"));
        var wide = new Spec("industrial", 3, 7, 9, 0.08, 12, 400, true, 8, 0.4, "industrial");
        require(wide.reserveWidth() == 9 && wide.level() == 3, "Wide era road specification was rejected");
    }

    private static void reject(Runnable invalid) {
        try {
            invalid.run();
            throw new AssertionError("Invalid road specification was accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void benchmark() {
        var roads = new RoadNetwork();
        int owner = 9, side = 64;
        var lines = new java.util.ArrayList<List<Point>>();
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                lines.add(List.of(new Point(x * 16, 64, z * 16), new Point(x * 16 + 15, 64, z * 16)));
            }
        }
        long begin = System.nanoTime();
        require(roads.replaceLegacy(owner, 1, lines), "Large legacy network was rejected");
        double build = (System.nanoTime() - begin) / 1e6;
        begin = System.nanoTime();
        int probes = 50_000;
        var ends = roads.extensionEnds(owner);
        int found = 0;
        for (int i = 0; i < probes; i++) {
            var end = ends.get(i % ends.size());
            if (roads.contact(owner, end.point(), end.id()) == null) found++;
        }
        double lookups = (System.nanoTime() - begin) / 1e6;
        require(ends.size() == side * side * 2 && found == probes, "Large road network produced wrong topology");
        System.out.printf(java.util.Locale.ROOT,
                "ROAD NETWORK: %,d segments built in %.1f ms, %,d endpoint lookups in %.1f ms%n",
                side * side, build, probes, lookups);
    }
}
