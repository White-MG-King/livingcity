package com.livingcity.data;

import citysim.SpatialIndex.Claim;
import citysim.SpatialIndex.Column;
import citysim.SpatialIndex.Columns;
import citysim.SpatialIndex.Corridor;
import citysim.SpatialIndex.Junction;
import citysim.SpatialIndex.Key;
import citysim.SpatialIndex.Rect;
import citysim.SpatialIndex.Reservation;
import citysim.SpatialIndex.Role;
import citysim.SpatialIndex.Shape;
import citysim.SpatialIndex.Vertical;
import citysim.SpatialIndex.Waypoint;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Optional registry extension. Existing parcels, surveyed roads and territory are projected separately. */
final class CitySpaceSave {
    private static final int VERSION = 1;

    record State(long nextReservationId, List<Claim> claims, List<Reservation> reservations) {}

    private CitySpaceSave() {}

    static NbtCompound write(long nextReservationId, Collection<Claim> claims, List<Reservation> reservations) {
        var root = new NbtCompound();
        root.putInt("version", VERSION);
        root.putLong("nextReservationId", nextReservationId);
        root.put("claims", writeClaims(claims));
        var held = new NbtList();
        for (var reservation : reservations) {
            var tag = new NbtCompound();
            tag.putLong("id", reservation.id());
            tag.putLong("expiresAt", reservation.expiresAt());
            tag.put("claims", writeClaims(reservation.claims()));
            held.add(tag);
        }
        root.put("reservations", held);
        return root;
    }

    static State read(NbtCompound root) {
        if (root.isEmpty()) return new State(1, List.of(), List.of());
        if (root.getInt("version") != VERSION) throw new IllegalArgumentException("Unknown city spatial state version");
        long next = root.getLong("nextReservationId");
        if (next < 1) throw new IllegalArgumentException("Invalid spatial counter");
        var held = root.getList("reservations", NbtElement.COMPOUND_TYPE);
        var reservations = new ArrayList<Reservation>(held.size());
        for (int i = 0; i < held.size(); i++) {
            var tag = held.getCompound(i);
            reservations.add(new Reservation(tag.getLong("id"), tag.getLong("expiresAt"), readClaims(tag)));
        }
        return new State(next, readClaims(root), List.copyOf(reservations));
    }

    private static NbtList writeClaims(Collection<Claim> claims) {
        var list = new NbtList();
        for (var claim : claims) {
            var tag = new NbtCompound();
            tag.putInt("city", claim.key().city());
            tag.putString("ref", claim.key().ref());
            tag.putString("purpose", claim.key().purpose());
            tag.putString("role", claim.role().name());
            tag.putInt("minY", claim.height().minY());
            tag.putInt("maxY", claim.height().maxY());
            writeShape(tag, claim.shape());
            var junctions = new NbtList();
            for (var junction : claim.junctions()) {
                var value = new NbtCompound();
                value.putString("id", junction.id());
                value.putInt("y", junction.y());
                writeRect(value, junction.footprint());
                junctions.add(value);
            }
            tag.put("junctions", junctions);
            list.add(tag);
        }
        return list;
    }

    private static List<Claim> readClaims(NbtCompound root) {
        var list = root.getList("claims", NbtElement.COMPOUND_TYPE);
        var claims = new ArrayList<Claim>(list.size());
        for (int i = 0; i < list.size(); i++) {
            var tag = list.getCompound(i);
            var key = new Key(tag.getInt("city"), tag.getString("ref"), tag.getString("purpose"));
            var height = new Vertical(tag.getInt("minY"), tag.getInt("maxY"));
            var entries = tag.getList("junctions", NbtElement.COMPOUND_TYPE);
            var junctions = new ArrayList<Junction>(entries.size());
            for (int n = 0; n < entries.size(); n++) {
                var junction = entries.getCompound(n);
                junctions.add(new Junction(junction.getString("id"), readRect(junction), junction.getInt("y")));
            }
            claims.add(new Claim(key, Role.valueOf(tag.getString("role")), readShape(tag), height, junctions));
        }
        return List.copyOf(claims);
    }

    private static void writeShape(NbtCompound tag, Shape shape) {
        if (shape instanceof Rect rect) {
            tag.putString("shape", "rect");
            writeRect(tag, rect);
        } else if (shape instanceof Corridor corridor) {
            tag.putString("shape", "corridor");
            tag.putInt("halfWidth", corridor.halfWidth());
            tag.putInt("positiveWidth", corridor.positiveWidth());
            tag.putInt("below", corridor.below());
            tag.putInt("above", corridor.above());
            tag.putBoolean("fullHeight", corridor.fullHeight());
            int[] values = new int[corridor.points().size() * 3];
            int at = 0;
            for (var point : corridor.points()) {
                values[at++] = point.x();
                values[at++] = point.y();
                values[at++] = point.z();
            }
            tag.putIntArray("points", values);
        } else if (shape instanceof Columns columns) {
            tag.putString("shape", "columns");
            int[] values = new int[columns.cells().size() * 4];
            int at = 0;
            for (var column : columns.cells()) {
                values[at++] = column.x();
                values[at++] = column.z();
                values[at++] = column.height().minY();
                values[at++] = column.height().maxY();
            }
            tag.putIntArray("columns", values);
        }
    }

    private static Shape readShape(NbtCompound tag) {
        return switch (tag.getString("shape")) {
            case "rect" -> readRect(tag);
            case "corridor" -> {
                int[] values = tag.getIntArray("points");
                if (values.length % 3 != 0) throw new IllegalArgumentException("Invalid saved corridor");
                var points = new ArrayList<Waypoint>(values.length / 3);
                for (int i = 0; i < values.length; i += 3) points.add(new Waypoint(values[i], values[i + 1], values[i + 2]));
                int halfWidth = tag.getInt("halfWidth");
                // Older saves had one symmetric width and no full-height flag.
                int positiveWidth = tag.contains("positiveWidth", NbtElement.INT_TYPE)
                        ? tag.getInt("positiveWidth") : halfWidth;
                yield new Corridor(points, halfWidth, positiveWidth, tag.getInt("below"), tag.getInt("above"),
                        tag.getBoolean("fullHeight"));
            }
            case "columns" -> {
                int[] values = tag.getIntArray("columns");
                if (values.length % 4 != 0) throw new IllegalArgumentException("Invalid saved columns");
                var columns = new ArrayList<Column>(values.length / 4);
                for (int i = 0; i < values.length; i += 4) {
                    columns.add(new Column(values[i], values[i + 1], new Vertical(values[i + 2], values[i + 3])));
                }
                yield new Columns(columns);
            }
            default -> throw new IllegalArgumentException("Unknown saved spatial shape");
        };
    }

    private static void writeRect(NbtCompound tag, Rect rect) {
        tag.putInt("x", rect.x());
        tag.putInt("z", rect.z());
        tag.putInt("width", rect.width());
        tag.putInt("depth", rect.depth());
    }

    private static Rect readRect(NbtCompound tag) {
        return new Rect(tag.getInt("x"), tag.getInt("z"), tag.getInt("width"), tag.getInt("depth"));
    }
}
