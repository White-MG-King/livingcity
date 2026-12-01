package citysim;

import static citysim.RegressionTests.check;
import static citysim.TerrainProfile.Surface.DRY;
import static citysim.TerrainProfile.Surface.LAVA;
import static citysim.TerrainProfile.Surface.UNKNOWN;
import static citysim.TerrainProfile.Surface.WATER;

final class TerrainProfileRegression {
    static void run() {
        var flat = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(-48, DRY));
        check(flat.hasGrade() && flat.grade() == 0 && flat.roughness() == 0
                        && flat.drySamples() == 256 && flat.validSamples() == 256 && flat.unknownSamples() == 0,
                "地形坡度：负高度平地", flat.toString());

        var incline = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(-60 + 3 * x - 4 * z, DRY));
        check(incline.hasGrade() && close(incline.grade(), 5) && close(incline.roughness(), 0),
                "地形坡度：双轴斜面", incline.toString());

        var outlier = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(x == 0 && z == 0 ? 20 : 0, DRY));
        check(outlier.hasGrade() && outlier.grade() < 0.05 && outlier.roughness() > 1,
                "地形坡度：孤立抬升体现为粗糙度", outlier.toString());

        var water = TerrainProfile.calculate((x, z) -> new TerrainProfile.Sample(x, WATER));
        check(unavailable(water) && water.waterSamples() == 256 && water.validSamples() == 256 && water.drySamples() == 0,
                "地形坡度：全水区块", water.toString());

        var mixed = TerrainProfile.calculate((x, z) -> switch (x % 8) {
            case 0, 1, 2, 3 -> new TerrainProfile.Sample(-48 + x + z, DRY);
            case 4 -> new TerrainProfile.Sample(255, WATER);
            case 5 -> new TerrainProfile.Sample(255, LAVA);
            case 6 -> new TerrainProfile.Sample(255, UNKNOWN);
            default -> null;
        });
        check(mixed.hasGrade() && close(mixed.grade(), Math.sqrt(2)) && close(mixed.roughness(), 0)
                        && mixed.drySamples() == 128 && mixed.waterSamples() == 32
                        && mixed.lavaSamples() == 32 && mixed.unknownSamples() == 64 && mixed.validSamples() == 192,
                "地形坡度：足量干地且排除水、岩浆、树冠或屋顶和缺失值", mixed.toString());

        var concentrated = TerrainProfile.calculate((x, z) -> x < 8 ? new TerrainProfile.Sample(x, DRY) : null);
        check(unavailable(concentrated) && concentrated.drySamples() == 128 && concentrated.unknownSamples() == 128,
                "地形坡度：干地集中在区块一侧", concentrated.toString());

        var sparse = TerrainProfile.calculate((x, z) -> x % 8 < 3 ? new TerrainProfile.Sample(x, DRY) : null);
        check(unavailable(sparse) && sparse.drySamples() == 96 && sparse.unknownSamples() == 160,
                "地形坡度：各象限均有样本但总覆盖不足", sparse.toString());
    }

    private static boolean unavailable(TerrainProfile profile) {
        return !profile.hasGrade() && Double.isNaN(profile.grade()) && Double.isNaN(profile.roughness());
    }

    private static boolean close(double left, double right) {
        return Math.abs(left - right) < 1e-9;
    }
}
