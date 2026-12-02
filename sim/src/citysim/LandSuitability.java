package citysim;

import java.util.Objects;
import java.util.Set;

/** Classifies a chunk-scale terrain estimate for the requested use. */
public final class LandSuitability {
    private static final Set<String> SNOW_MOUNTAINS = Set.of("snowy_slopes", "frozen_peaks", "jagged_peaks");

    private LandSuitability() {}

    public enum Source { OBSERVED, SEED, UNKNOWN }
    public enum Usage { ORDINARY, PORT, MINE, ROAD }
    public enum Classification { SUITABLE, ENGINEERING, PROHIBITED, WATER, UNKNOWN }
    public enum Reason {
        FLAT_OR_GENTLE, EARTHWORK, LAVA, WATER_COVERAGE, INSUFFICIENT_COVERAGE, SNOW_MOUNTAIN,
        HIGH_ELEVATION, STEEP_GRADE, ROUGH_GROUND, LOCAL_RELIEF, SPECIAL_USE
    }

    public record Settings(double maxWaterFraction, int maxHeightAboveSea, double maxGrade,
                           double maxRoughness, double maxLocalRelief, int maxEdgeDifference,
                           double minCompleteness) {
        private static final double DEFAULT_MIN_COMPLETENESS = 0.875;

        public Settings {
            if (!(maxWaterFraction >= 0 && maxWaterFraction <= 1) || maxHeightAboveSea < 0
                    || !nonnegative(maxGrade) || !nonnegative(maxRoughness) || !nonnegative(maxLocalRelief)
                    || maxEdgeDifference < 0 || !(minCompleteness >= 0 && minCompleteness <= 1)) {
                throw new IllegalArgumentException("Invalid land suitability thresholds");
            }
        }

        public Settings(double maxWaterFraction, int maxHeightAboveSea, double maxGrade,
                        double maxRoughness, double maxLocalRelief, int maxEdgeDifference) {
            this(maxWaterFraction, maxHeightAboveSea, maxGrade, maxRoughness, maxLocalRelief, maxEdgeDifference,
                    DEFAULT_MIN_COMPLETENESS);
        }

        public static Settings defaults() {
            return new Settings(0.35, 128, 0.8, 3, 6, 6);
        }

        private static boolean nonnegative(double value) {
            return Double.isFinite(value) && value >= 0;
        }
    }

    public record Evaluation(TerrainProfile profile, Source source, String biome, long revision,
                             Classification classification, Reason reason, double cost) {
        /** Whether this evaluation permits ordinary development in this chunk. */
        public boolean ordinary() {
            return reason != Reason.SPECIAL_USE
                    && (classification == Classification.SUITABLE || classification == Classification.ENGINEERING);
        }
    }

    public static Evaluation evaluate(TerrainProfile profile, Source source, String biome, long revision,
                                      int seaLevel, Usage usage, Settings settings) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(usage);
        Objects.requireNonNull(settings);
        if (profile == null || source == Source.UNKNOWN) {
            return blocked(profile, source, biome, revision, Classification.UNKNOWN, Reason.INSUFFICIENT_COVERAGE);
        }
        if (profile.lavaSamples() > 0) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.LAVA);
        }

        if (usage != Usage.ORDINARY) {
            return evaluateSpecial(profile, source, biome, revision, usage);
        }
        double columns = profile.validSamples() + profile.unknownSamples();
        if (profile.validSamples() / columns < settings.minCompleteness()) {
            return blocked(profile, source, biome, revision, Classification.UNKNOWN, Reason.INSUFFICIENT_COVERAGE);
        }
        double water = profile.waterSamples() / columns;
        if (water > settings.maxWaterFraction()) {
            return blocked(profile, source, biome, revision, Classification.WATER, Reason.WATER_COVERAGE);
        }
        if (!profile.hasGrade()) {
            return blocked(profile, source, biome, revision, Classification.UNKNOWN, Reason.INSUFFICIENT_COVERAGE);
        }
        if (source == Source.SEED && snowMountain(biome)) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.SNOW_MOUNTAIN);
        }
        if (profile.maxDryHeight() > (long) seaLevel + settings.maxHeightAboveSea()) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.HIGH_ELEVATION);
        }
        if (profile.grade() > settings.maxGrade()) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.STEEP_GRADE);
        }
        if (profile.roughness() > settings.maxRoughness()) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.ROUGH_GROUND);
        }
        if (profile.localRelief() > settings.maxLocalRelief()) {
            return blocked(profile, source, biome, revision, Classification.PROHIBITED, Reason.LOCAL_RELIEF);
        }

        boolean earthwork = profile.grade() > 0.25 || profile.roughness() > 1 || profile.localRelief() > 3 || water > 0.1;
        double cost = profile.grade() * 4 + profile.roughness() + profile.localRelief() / 3 + water * 2;
        return new Evaluation(profile, source, biome, revision, earthwork ? Classification.ENGINEERING : Classification.SUITABLE,
                earthwork ? Reason.EARTHWORK : Reason.FLAT_OR_GENTLE, cost);
    }

    private static Evaluation evaluateSpecial(TerrainProfile profile, Source source, String biome,
                                              long revision, Usage usage) {
        if (profile.validSamples() == 0) {
            return blocked(profile, source, biome, revision, Classification.UNKNOWN, Reason.INSUFFICIENT_COVERAGE);
        }
        if (usage != Usage.PORT && profile.drySamples() == 0) {
            return blocked(profile, source, biome, revision, Classification.WATER, Reason.WATER_COVERAGE);
        }
        return new Evaluation(profile, source, biome, revision, Classification.SUITABLE, Reason.SPECIAL_USE, 0);
    }

    private static boolean snowMountain(String biome) {
        if (biome == null) return false;
        String path = biome.startsWith("minecraft:") ? biome.substring("minecraft:".length()) : biome;
        return SNOW_MOUNTAINS.contains(path);
    }

    private static Evaluation blocked(TerrainProfile profile, Source source, String biome, long revision,
                                      Classification classification, Reason reason) {
        return new Evaluation(profile, source, biome, revision, classification, reason, Double.POSITIVE_INFINITY);
    }
}
