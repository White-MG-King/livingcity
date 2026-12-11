package com.livingcity.data;

import citysim.SpatialIndex;
import citysim.SpatialIndex.Claim;
import citysim.SpatialIndex.Column;
import citysim.SpatialIndex.Columns;
import citysim.SpatialIndex.Corridor;
import citysim.SpatialIndex.Conflict;
import citysim.SpatialIndex.Junction;
import citysim.SpatialIndex.Key;
import citysim.SpatialIndex.Rect;
import citysim.SpatialIndex.Reservation;
import citysim.SpatialIndex.Role;
import citysim.SpatialIndex.Vertical;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Server-thread adapter. The index is shared; existing city records remain authoritative. */
public final class CitySpaces {
    private static final long CONSTRUCTION_LEASE = 2;
    private static final int DIAGNOSTIC_LIMIT = 256;
    private static final Set<String> PROJECTION_PURPOSES = Set.of(
            "territory", "hall", "building", "road-chunk", "approach", "quarry", "port-site", "virtual-site");

    private final CityRegistry registry;
    private final SpatialIndex index = new SpatialIndex();
    private final Map<Key, Claim> extra = new TreeMap<>();
    private final List<Conflict> loadConflicts = new ArrayList<>();
    private boolean deferred;
    private boolean diagnoseRestore;

    CitySpaces(CityRegistry registry) {
        this.registry = registry;
    }

    public SpatialIndex index() { return index; }
    List<Rect> gridRedlines(Rect bounds) {
        return index.query(bounds).stream().map(SpatialIndex.Hit::claim)
                .filter(claim -> claim.key().purpose().equals(CityGridPlanning.ROAD))
                .map(claim -> ((Corridor) claim.shape()).bounds()).toList();
    }
    public List<Conflict> loadConflicts() { return List.copyOf(loadConflicts); }

    public Reservation reserve(List<Claim> claims, long expiresAt) {
        validateExtra(claims);
        expire();
        var reservation = index.reserve(claims, registry.worldCycle(), expiresAt);
        if (reservation != null) registry.markDirty();
        return reservation;
    }

    public boolean commit(long id) {
        expire();
        var reservation = index.reservations().stream().filter(held -> held.id() == id).findFirst().orElse(null);
        if (reservation == null) return false;
        if (!index.commit(id, registry.worldCycle())) return false;
        // Parcels, anchors, surveyed roads and approaches are authoritative in CityLand and are
        // projected again after reload. Persisting them as extras would resurrect demolished work.
        for (var claim : reservation.claims()) {
            if (!PROJECTION_PURPOSES.contains(claim.key().purpose())) extra.put(claim.key(), claim);
        }
        registry.markDirty();
        return true;
    }

    public boolean cancel(long id) {
        if (!index.cancel(id)) return false;
        registry.markDirty();
        return true;
    }

    public boolean occupy(Claim claim) {
        validateExtra(List.of(claim));
        expire();
        if (!index.occupy(claim)) return false;
        extra.put(claim.key(), claim);
        registry.markDirty();
        return true;
    }

    public boolean release(Key key) {
        if (extra.remove(key) == null) return false;
        index.release(key);
        registry.markDirty();
        return true;
    }

    void expire() {
        if (index.expire(registry.worldCycle()) != 0) registry.markDirty();
    }

    private static void validateExtra(List<Claim> claims) {
        for (var claim : claims) {
            if (PROJECTION_PURPOSES.contains(claim.key().purpose())) {
                throw new IllegalArgumentException("Spatial key belongs to an existing city projection");
            }
        }
    }

    void deferProjection() {
        deferred = true;
    }

    void restore(Collection<CityData> cities, NbtCompound tag) {
        deferred = false;
        diagnoseRestore = true;
        try {
            for (var city : cities) city.land.restoreSpaces(city, this);
            var saved = CitySpaceSave.read(tag);
            for (var claim : saved.claims()) {
                // Older development snapshots may contain derived claims; CityLand rebuilds those.
                if (PROJECTION_PURPOSES.contains(claim.key().purpose())) continue;
                if (extra.putIfAbsent(claim.key(), claim) != null) throw new IllegalArgumentException("Duplicate saved spatial key");
                project(claim);
            }
            index.restoreNextReservationId(saved.nextReservationId());
            for (var reservation : saved.reservations()) {
                validateExtra(reservation.claims());
                diagnose(index.restoreReservation(reservation, registry.worldCycle()));
            }
        } finally {
            diagnoseRestore = false;
        }
    }

    NbtCompound write() {
        return CitySpaceSave.write(index.nextReservationId(), extra.values(), index.reservations());
    }

    private void project(Claim claim) {
        if (deferred) return;
        if (diagnoseRestore) diagnose(index.restore(claim));
        else index.project(claim);
    }

    private void diagnose(SpatialIndex.Check check) {
        for (var conflict : check.conflicts()) {
            if (loadConflicts.size() == DIAGNOSTIC_LIMIT) break;
            loadConflicts.add(conflict);
        }
    }

    private void releaseProjection(Key key) {
        extra.remove(key);
        if (!deferred) index.release(key);
    }

    private static Key key(CityData city, Object ref, String purpose) {
        return new Key(city.id, ref.toString(), purpose);
    }

    static Rect rect(CityPlot plot) {
        return new Rect(plot.x(), plot.z(), plot.width(), plot.depth());
    }

    void territory(CityData city, long cell) {
        project(new Claim(key(city, cell, "territory"), Role.TERRITORY, rect(CityPlot.wholeChunk(cell))));
    }

    /**
     * Drops a projected territory claim again.
     *
     * <p>Used when a committed development transaction is rolled back: the acquired chunk must
     * leave the spatial index exactly as it entered it.
     */
    void releaseTerritory(CityData city, long cell) {
        releaseProjection(key(city, cell, "territory"));
    }

    boolean hallAvailable(CityData city, BlockPos pos) {
        return index.check(hallClaim(city == null ? 0 : city.id, pos)).available();
    }

    void hall(CityData city) {
        if (city.isFounded()) project(hallClaim(city.id, city.townHallPos()));
    }

    private static Claim hallClaim(int city, BlockPos pos) {
        int x = pos.getX(), z = pos.getZ(), y = pos.getY();
        // The parcel remains reserved horizontally. The recorded hall block has a known base.
        return new Claim(new Key(city, "town-hall", "hall"), Role.BUILDING,
                new Rect(x - 1, z - 1, 3, 3), new Vertical(y, Integer.MAX_VALUE), List.of());
    }

    boolean quarryAvailable(CityData city, BlockPos pos) {
        return index.check(quarryClaim(city, pos)).available();
    }

    void quarry(CityData city, BlockPos pos) {
        if (pos != null) project(quarryClaim(city, pos));
    }

    private static Claim quarryClaim(CityData city, BlockPos pos) {
        return new Claim(key(city, "quarry", "quarry"), Role.BUILDING, new Rect(pos.getX(), pos.getZ(), 1, 1));
    }

    void port(CityData city, CityPort.Site site, boolean materialized) {
        var key = key(city, "port", "port-site");
        if (site == null || materialized) releaseProjection(key);
        else project(new Claim(key, Role.ZONE, rect(site.plot())));
    }

    void virtual(CityData city, int buildingId, CityPlot plot) {
        var key = key(city, buildingId, "virtual-site");
        if (plot == null || city.buildingAnchor(buildingId) != null || city.land.mapPlots().containsKey(buildingId)
                || city.land.portSite() != null && city.land.portSite().plot().equals(plot)) {
            releaseProjection(key);
        } else project(new Claim(key, Role.ZONE, rect(plot)));
    }

    boolean buildingAvailable(CityData city, int id, CityPlot plot) {
        return index.check(buildingClaim(city, id, rect(plot))).available();
    }

    private static Claim buildingClaim(CityData city, int id, Rect bounds) {
        return new Claim(key(city, id, "building"), Role.BUILDING, bounds);
    }

    void buildingAnchor(CityData city, int id, BlockPos anchor) {
        if (city.land.mapPlots().containsKey(id)) return;
        if (anchor == null) {
            releaseProjection(key(city, id, "building"));
        } else {
            project(buildingClaim(city, id, new Rect(anchor.getX(), anchor.getZ(), 1, 1)));
            virtual(city, id, null);
        }
    }

    void parcel(CityData city, int id, CityPlot plot) {
        if (plot == null) releaseProjection(key(city, id, "building"));
        else project(buildingClaim(city, id, rect(plot)));
    }

    void roadChunk(CityData city, long chunk, List<BlockPos> points) {
        var key = key(city, chunk, "road-chunk");
        if (points.isEmpty()) releaseProjection(key);
        else project(roadClaim(key, points));
    }

    void approach(CityData city, int buildingId, List<BlockPos> path) {
        var key = key(city, buildingId, "approach");
        var points = approachPoints(city, path);
        if (points.isEmpty()) releaseProjection(key);
        else project(roadClaim(key, points));
    }

    private static List<BlockPos> approachPoints(CityData city, List<BlockPos> path) {
        // Access through the existing hall entrances is part of the hall's reserved footprint.
        return path.stream().filter(point -> !city.land.hallReserved(point, city)).distinct().toList();
    }

    private static Claim roadClaim(Key key, List<BlockPos> path) {
        var columns = new ArrayList<Column>(path.size());
        var junctions = new ArrayList<Junction>(path.size());
        for (var point : new LinkedHashSet<>(path)) {
            int x = point.getX(), y = point.getY(), z = point.getZ();
            columns.add(new Column(x, z, new Vertical(y, y)));
            junctions.add(new Junction("local-road/" + key.city() + "/" + point.asLong(), new Rect(x, z, 1, 1), y));
        }
        return new Claim(key, Role.ROAD, new Columns(columns), Vertical.ALL, junctions);
    }

    Reservation reserveConstruction(CityData city, int id, CityPlot footprint, List<BlockPos> path) {
        expire();
        var claims = new ArrayList<Claim>(2);
        claims.add(buildingClaim(city, id, rect(footprint)));
        var points = approachPoints(city, path);
        if (!points.isEmpty()) claims.add(roadClaim(key(city, id, "approach"), points));
        long now = registry.worldCycle();
        return index.reserve(claims, now, now + CONSTRUCTION_LEASE);
    }

    boolean commitConstruction(Reservation reservation, CityData city, int id) {
        if (!index.commit(reservation.id(), registry.worldCycle())) {
            index.cancel(reservation.id());
            return false;
        }
        virtual(city, id, null);
        return true;
    }
}
