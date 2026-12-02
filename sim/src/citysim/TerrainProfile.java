package citysim;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Estimates chunk-scale terrain for site ranking from known bare ground and exposed liquids. */
public record TerrainProfile(double grade, double roughness, int drySamples, int waterSamples,
                             int lavaSamples, int unknownSamples, double meanDryHeight,
                             double minDryHeight, double maxDryHeight, double localRelief,
                             Map<Direction, Edge> edges) {
    private static final int SIDE = 16;
    private static final int QUADRANT_SIDE = SIDE / 2;
    private static final int COLUMN_COUNT = SIDE * SIDE;
    private static final int MIN_DRY_COLUMNS = COLUMN_COUNT / 2;
    private static final int MIN_DRY_PER_QUADRANT = COLUMN_COUNT / 16;
    private static final int RELIEF_WINDOW = 4;

    public TerrainProfile {
        edges = Map.copyOf(edges);
    }

    public enum Direction {
        NORTH, EAST, SOUTH, WEST;

        public Direction opposite() {
            return switch (this) {
                case NORTH -> SOUTH;
                case SOUTH -> NORTH;
                case EAST -> WEST;
                case WEST -> EAST;
            };
        }
    }

    /** Edge columns are ordered by increasing local X on north/south, and Z on east/west. */
    public record Edge(List<EdgeColumn> columns, double meanHeight, double minHeight, double maxHeight) {
        public Edge {
            columns = List.copyOf(columns);
        }

        public int samples() {
            return columns.size();
        }
    }

    public record EdgeColumn(int offset, int height) {}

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

    public Edge edge(Direction direction) {
        return edges.get(direction);
    }

    /**
     * Fits a least-squares plane to dry columns across the chunk. Grade is rise per horizontal
     * block, and roughness is the root-mean-square height residual in blocks.
     * Both are NaN unless at least half the columns are dry and every quadrant has at least
     * 16 dry columns. The estimate is intended for comparison, with construction requiring
     * its own ground checks.
     */
    public static TerrainProfile calculate(Samples samples) {
        Objects.requireNonNull(samples);
        Sample[] dry = new Sample[COLUMN_COUNT];
        int[] quadrants = new int[4];
        int dryCount = 0, waterCount = 0, lavaCount = 0;
        double sumX = 0, sumZ = 0, sumY = 0;
        int minHeight = Integer.MAX_VALUE, maxHeight = Integer.MIN_VALUE;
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
                        minHeight = Math.min(minHeight, sample.height());
                        maxHeight = Math.max(maxHeight, sample.height());
                    }
                    case WATER -> waterCount++;
                    case LAVA -> lavaCount++;
                    case UNKNOWN -> { }
                }
            }
        }

        int unknownCount = COLUMN_COUNT - dryCount - waterCount - lavaCount;
        double meanY = dryCount == 0 ? Double.NaN : sumY / dryCount;
        double minY = dryCount == 0 ? Double.NaN : minHeight;
        double maxY = dryCount == 0 ? Double.NaN : maxHeight;
        double relief = dryCount == 0 ? Double.NaN : localRelief(dry);
        Map<Direction, Edge> edges = new EnumMap<>(Direction.class);
        edges.put(Direction.NORTH, summarizeEdge(dry, 0, 1));
        edges.put(Direction.SOUTH, summarizeEdge(dry, (SIDE - 1) * SIDE, 1));
        edges.put(Direction.WEST, summarizeEdge(dry, 0, SIDE));
        edges.put(Direction.EAST, summarizeEdge(dry, SIDE - 1, SIDE));
        int smallestQuadrant = Math.min(Math.min(quadrants[0], quadrants[1]), Math.min(quadrants[2], quadrants[3]));
        if (dryCount < MIN_DRY_COLUMNS || smallestQuadrant < MIN_DRY_PER_QUADRANT) {
            return new TerrainProfile(Double.NaN, Double.NaN, dryCount, waterCount, lavaCount, unknownCount,
                    meanY, minY, maxY, relief, edges);
        }

        double meanX = sumX / dryCount, meanZ = sumZ / dryCount;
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
        return new TerrainProfile(Math.hypot(slopeX, slopeZ), Math.sqrt(squaredResiduals / dryCount),
                dryCount, waterCount, lavaCount, unknownCount, meanY, minY, maxY, relief, edges);
    }

    private static double localRelief(Sample[] dry) {
        double maximum = 0;
        for (int z = 0; z <= SIDE - RELIEF_WINDOW; z++) {
            for (int x = 0; x <= SIDE - RELIEF_WINDOW; x++) {
                int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
                for (int dz = 0; dz < RELIEF_WINDOW; dz++) {
                    for (int dx = 0; dx < RELIEF_WINDOW; dx++) {
                        Sample sample = dry[(z + dz) * SIDE + x + dx];
                        if (sample == null) continue;
                        low = Math.min(low, sample.height());
                        high = Math.max(high, sample.height());
                    }
                }
                maximum = Math.max(maximum, (double) high - low);
            }
        }
        return maximum;
    }

    private static Edge summarizeEdge(Sample[] dry, int first, int stride) {
        var columns = new ArrayList<EdgeColumn>();
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        double sum = 0;
        for (int offset = 0; offset < SIDE; offset++) {
            Sample sample = dry[first + offset * stride];
            if (sample == null) continue;
            columns.add(new EdgeColumn(offset, sample.height()));
            low = Math.min(low, sample.height());
            high = Math.max(high, sample.height());
            sum += sample.height();
        }
        if (columns.isEmpty()) return new Edge(columns, Double.NaN, Double.NaN, Double.NaN);
        return new Edge(columns, sum / columns.size(), low, high);
    }
}
