package citysim;

import java.util.Objects;

/**
 * Soil-level observation of one world column used by the v2 terrain policy and foundation
 * generator. Pure integer data; {@code y == null} or {@code surface == UNKNOWN} means no
 * observation is available.
 */
public record TerrainSample(Integer y, Surface surface) {
    public enum Surface { DRY, WATER, LAVA, UNKNOWN }

    public TerrainSample {
        Objects.requireNonNull(surface);
    }

    public static TerrainSample dry(int y) { return new TerrainSample(y, Surface.DRY); }
    public static TerrainSample water(int y) { return new TerrainSample(y, Surface.WATER); }
    public static TerrainSample lava(int y) { return new TerrainSample(y, Surface.LAVA); }
    public static TerrainSample unknown() { return new TerrainSample(null, Surface.UNKNOWN); }

    public boolean known() { return surface != Surface.UNKNOWN && y != null; }
}
