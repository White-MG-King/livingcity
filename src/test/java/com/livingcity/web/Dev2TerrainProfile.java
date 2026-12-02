package com.livingcity.web;

// dev.2 reference from 9195dfd, retained for the optional comparison benchmark.
import java.util.Objects;

/** Estimates chunk-scale terrain for site ranking from known bare ground and exposed liquids. */
record Dev2TerrainProfile(double grade, double roughness, int drySamples, int waterSamples,
                             int lavaSamples, int unknownSamples) {
    private static final int SIDE = 16;
    private static final int QUADRANT_SIDE = SIDE / 2;
    private static final int COLUMN_COUNT = SIDE * SIDE;
    private static final int MIN_DRY_COLUMNS = COLUMN_COUNT / 2;
    private static final int MIN_DRY_PER_QUADRANT = COLUMN_COUNT / 16;

    public enum Surface {
        DRY, WATER, LAVA, UNKNOWN
    }

    /** Use DRY for bare ground. Canopy, roof and missing observations are UNKNOWN. */
    public record Sample(int height, Surface surface) {
        public Sample {
            Objects.requireNonNull(surface);
        }
    }

    @FunctionalInterface
    public interface Samples {
        /** Returns a sample at local block coordinates 0 through 15, or null when unknown. */
        Sample at(int x, int z);
    }

    public int validSamples() {
        return drySamples + waterSamples + lavaSamples;
    }

    public boolean hasGrade() {
        return Double.isFinite(grade);
    }

    /**
     * Fits a least-squares plane to dry columns across the chunk. Grade is rise per horizontal
     * block, and roughness is the root-mean-square height residual in blocks.
     * Both are NaN unless at least half the columns are dry and every quadrant has at least
     * 16 dry columns. The estimate is intended for comparison, with construction requiring
     * its own ground checks.
     */
    public static Dev2TerrainProfile calculate(Samples samples) {
        Objects.requireNonNull(samples);
        Sample[] dry = new Sample[COLUMN_COUNT];
        int[] quadrants = new int[4];
        int dryCount = 0, waterCount = 0, lavaCount = 0;
        double sumX = 0, sumZ = 0, sumY = 0;
        for (int z = 0; z < SIDE; z++) {
            for (int x = 0; x < SIDE; x++) {
                Sample sample = samples.at(x, z);
                if (sample == null) continue;
                switch (sample.surface()) {
                    case DRY -> {
                        dry[z * SIDE + x] = sample;
                        quadrants[(z / QUADRANT_SIDE) * 2 + x / QUADRANT_SIDE]++;
                        dryCount++;
                        sumX += x;
                        sumZ += z;
                        sumY += sample.height();
                    }
                    case WATER -> waterCount++;
                    case LAVA -> lavaCount++;
                    case UNKNOWN -> { }
                }
            }
        }

        int unknownCount = COLUMN_COUNT - dryCount - waterCount - lavaCount;
        int smallestQuadrant = Math.min(Math.min(quadrants[0], quadrants[1]), Math.min(quadrants[2], quadrants[3]));
        if (dryCount < MIN_DRY_COLUMNS || smallestQuadrant < MIN_DRY_PER_QUADRANT) {
            return new Dev2TerrainProfile(Double.NaN, Double.NaN, dryCount, waterCount, lavaCount, unknownCount);
        }

        double meanX = sumX / dryCount, meanZ = sumZ / dryCount, meanY = sumY / dryCount;
        double xx = 0, zz = 0, xz = 0, xy = 0, zy = 0;
        for (int index = 0; index < dry.length; index++) {
            if (dry[index] == null) continue;
            double x = index % SIDE - meanX, z = index / SIDE - meanZ, y = dry[index].height() - meanY;
            xx += x * x;
            zz += z * z;
            xz += x * z;
            xy += x * y;
            zy += z * y;
        }

        double determinant = xx * zz - xz * xz;
        double slopeX = (xy * zz - zy * xz) / determinant;
        double slopeZ = (zy * xx - xy * xz) / determinant;
        double squaredResiduals = 0;
        for (int index = 0; index < dry.length; index++) {
            if (dry[index] == null) continue;
            double predicted = meanY + slopeX * (index % SIDE - meanX) + slopeZ * (index / SIDE - meanZ);
            double residual = dry[index].height() - predicted;
            squaredResiduals += residual * residual;
        }
        return new Dev2TerrainProfile(Math.hypot(slopeX, slopeZ), Math.sqrt(squaredResiduals / dryCount),
                dryCount, waterCount, lavaCount, unknownCount);
    }
}
