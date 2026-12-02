package com.livingcity.data;

import citysim.RoadNetwork;
import citysim.RoadNetwork.Node;
import citysim.RoadNetwork.NodeType;
import citysim.RoadNetwork.Point;
import citysim.RoadNetwork.Segment;
import citysim.RoadNetwork.Spec;
import citysim.RoadNetwork.State;
import citysim.RoadNetwork.Sync;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;

import java.util.ArrayList;
import java.util.List;

/** Optional registry extension for the logical road graph and its live plan leases. */
final class RoadNetworkSave {
    private static final int VERSION = 1;

    private RoadNetworkSave() {}

    static NbtCompound write(CityRoadNetwork.Save save) {
        var root = new NbtCompound();
        root.putInt("version", VERSION);
        var graph = save.graph();
        root.putLong("nextId", graph.nextId());
        var nodes = new NbtList();
        for (var node : graph.nodes()) {
            var tag = new NbtCompound();
            tag.putLong("id", node.id());
            tag.putInt("owner", node.owner());
            tag.putInt("x", node.point().x());
            tag.putInt("y", node.point().y());
            tag.putInt("z", node.point().z());
            tag.putString("type", node.type().name());
            nodes.add(tag);
        }
        root.put("nodes", nodes);
        var segments = new NbtList();
        for (var segment : graph.segments()) {
            var tag = new NbtCompound();
            tag.putLong("id", segment.id());
            tag.putInt("owner", segment.owner());
            tag.putLong("from", segment.from());
            tag.putLong("to", segment.to());
            tag.putString("state", segment.state().name());
            tag.putString("sync", segment.sync().name());
            tag.putBoolean("legacy", segment.legacy());
            tag.putLong("legacyGroup", segment.legacyGroup());
            writeSpec(tag, segment.spec());
            tag.putIntArray("points", flatten(segment.points()));
            segments.add(tag);
        }
        root.put("segments", segments);
        var held = new NbtList();
        for (var plan : save.held()) {
            var tag = new NbtCompound();
            tag.putLong("segment", plan.segment());
            tag.putInt("city", plan.city());
            tag.putLong("demand", plan.demand());
            tag.putLong("reservation", plan.reservation());
            tag.putLong("expires", plan.expires());
            held.add(tag);
        }
        root.put("held", held);
        var handled = new NbtList();
        for (var demand : save.handled()) {
            var tag = new NbtCompound();
            tag.putInt("city", demand.city());
            tag.putLong("id", demand.id());
            handled.add(tag);
        }
        root.put("handled", handled);
        writeSpec(root, save.spec());
        return root;
    }

    static CityRoadNetwork.Save read(NbtCompound root) {
        if (root.isEmpty()) return null;
        if (root.getInt("version") != VERSION) throw new IllegalArgumentException("Unknown road network version");
        long nextId = root.getLong("nextId");
        if (nextId < 1) throw new IllegalArgumentException("Invalid road ID sequence");
        var nodes = new ArrayList<Node>();
        var nodeList = root.getList("nodes", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < nodeList.size(); i++) {
            var tag = nodeList.getCompound(i);
            nodes.add(new Node(tag.getLong("id"), tag.getInt("owner"),
                    new Point(tag.getInt("x"), tag.getInt("y"), tag.getInt("z")),
                    NodeType.valueOf(tag.getString("type"))));
        }
        var segments = new ArrayList<Segment>();
        var segmentList = root.getList("segments", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < segmentList.size(); i++) {
            var tag = segmentList.getCompound(i);
            segments.add(new Segment(tag.getLong("id"), tag.getInt("owner"), tag.getLong("from"), tag.getLong("to"),
                    readSpec(tag), points(tag.getIntArray("points")), State.valueOf(tag.getString("state")),
                    Sync.valueOf(tag.getString("sync")), tag.getBoolean("legacy"), tag.getLong("legacyGroup")));
        }
        var held = new ArrayList<CityRoadNetwork.Held>();
        var heldList = root.getList("held", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < heldList.size(); i++) {
            var tag = heldList.getCompound(i);
            held.add(new CityRoadNetwork.Held(tag.getLong("segment"), tag.getInt("city"), tag.getLong("demand"),
                    tag.getLong("reservation"), tag.getLong("expires")));
        }
        var handled = new ArrayList<CityRoadNetwork.Demand>();
        var handledList = root.getList("handled", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < handledList.size(); i++) {
            var tag = handledList.getCompound(i);
            handled.add(new CityRoadNetwork.Demand(tag.getInt("city"), tag.getLong("id")));
        }
        return new CityRoadNetwork.Save(new RoadNetwork.Snapshot(nextId, nodes, segments),
                List.copyOf(held), List.copyOf(handled), readSpec(root));
    }

    private static void writeSpec(NbtCompound tag, Spec spec) {
        tag.putString("spec", spec.id());
        tag.putInt("level", spec.level());
        tag.putInt("paveWidth", spec.paveWidth());
        tag.putInt("reserveWidth", spec.reserveWidth());
        tag.putDouble("maxGrade", spec.maxGrade());
        tag.putInt("minRadius", spec.minRadius());
        tag.putInt("capacity", spec.capacity());
        tag.putBoolean("frontage", spec.frontage());
        tag.putDouble("buildCost", spec.buildCost());
        tag.putDouble("maintenanceCost", spec.maintenanceCost());
        tag.putString("era", spec.era());
    }

    private static Spec readSpec(NbtCompound tag) {
        return new Spec(tag.getString("spec"), tag.getInt("level"), tag.getInt("paveWidth"),
                tag.getInt("reserveWidth"), tag.getDouble("maxGrade"), tag.getInt("minRadius"),
                tag.getInt("capacity"), tag.getBoolean("frontage"), tag.getDouble("buildCost"),
                tag.getDouble("maintenanceCost"), tag.getString("era"));
    }

    private static int[] flatten(List<Point> points) {
        int[] values = new int[points.size() * 3];
        int at = 0;
        for (var point : points) {
            values[at++] = point.x();
            values[at++] = point.y();
            values[at++] = point.z();
        }
        return values;
    }

    private static List<Point> points(int[] values) {
        if (values.length % 3 != 0) throw new IllegalArgumentException("Invalid saved road geometry");
        var points = new ArrayList<Point>(values.length / 3);
        for (int i = 0; i < values.length; i += 3) points.add(new Point(values[i], values[i + 1], values[i + 2]));
        return List.copyOf(points);
    }
}
