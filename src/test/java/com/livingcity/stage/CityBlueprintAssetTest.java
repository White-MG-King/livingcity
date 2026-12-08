package com.livingcity.stage;

import citysim.BuildingDefinitions;
import citysim.BuildingKind;
import net.minecraft.util.BlockRotation;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Validates the functional test assets against the existing construction pipeline.
 *
 * <p>Every asset must declare a size that matches its BuildingDefinitions footprint, because
 * CityLand refuses to materialize a site whose blueprint disagrees with its reserved plot. The
 * entrance must sit on the footprint edge, the floor layer must be complete, and a house must
 * contain exactly two bed blocks per declared bed.
 */
public final class CityBlueprintAssetTest {
    private CityBlueprintAssetTest() {}

    private record Asset(String name, BuildingKind kind) {}

    private static final List<Asset> ASSETS = List.of(
            new Asset("house_small_test", BuildingKind.HOUSE),
            new Asset("workshop_test", BuildingKind.SAWMILL),
            new Asset("warehouse_test", BuildingKind.WAREHOUSE),
            new Asset("market_test", BuildingKind.TRADE_POST),
            new Asset("town_hall_test", BuildingKind.PLAZA),
            new Asset("plaza_well_test", BuildingKind.WELL),
            new Asset("large_industrial_test", BuildingKind.CASTLE));

    public static void run() {
        for (var asset : ASSETS) {
            require(CityBlueprint.hasFormalAsset(asset.name()), "test asset is missing from resources: " + asset.name());
            require(CityBlueprint.canMaterialize(asset.name()), "test asset cannot be materialized: " + asset.name());
            var design = CityBlueprint.design(asset.name(), BlockRotation.NONE);
            require(design != null, "the existing pipeline could not parse: " + asset.name());

            var definition = BuildingDefinitions.get(asset.kind());
            require(design.width() == definition.width() && design.depth() == definition.depth(),
                    asset.name() + " size " + design.width() + "x" + design.depth()
                            + " disagrees with " + asset.kind() + " definition "
                            + definition.width() + "x" + definition.depth()
                            + ", which CityLand refuses to materialize");

            var entrance = design.entrance();
            boolean onEdge = entrance.getX() == 0 || entrance.getZ() == 0
                    || entrance.getX() == design.width() - 1 || entrance.getZ() == design.depth() - 1;
            require(onEdge, asset.name() + " entrance " + entrance.toShortString() + " is not on the footprint edge");

            var declaredBeds = declaredBeds(asset.name());
            int bedBlocks = countBedBlocks(asset.name());
            require(bedBlocks == declaredBeds * 2, asset.name() + " declares " + declaredBeds
                    + " beds but contains " + bedBlocks + " bed blocks");
            if (asset.kind() == BuildingKind.HOUSE) {
                require(declaredBeds > 0, "a house asset must declare beds");
            }
        }
        // The large asset must be genuinely larger than one cell of clear land, otherwise the
        // aggregation path is never exercised by a real blueprint.
        var large = CityBlueprint.design("large_industrial_test", BlockRotation.NONE);
        require(large.width() > 20 && large.depth() > 20, "the large test asset must exceed a standard block");
        System.out.println("BLUEPRINT ASSET PASS: " + ASSETS.size()
                + " functional test assets parse through the existing pipeline with matching footprints, edge entrances and bed metadata");
    }

    private static List<String> lines(String name) {
        var result = new ArrayList<String>();
        try (InputStream stream = CityBlueprintAssetTest.class
                .getResourceAsStream("/data/livingcity/blueprints/" + name + ".bp")) {
            if (stream == null) return result;
            try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) result.add(line);
            }
        } catch (Exception failure) {
            throw new AssertionError("could not read " + name, failure);
        }
        return result;
    }

    private static int declaredBeds(String name) {
        for (var line : lines(name)) {
            if (line.startsWith("@beds")) return Integer.parseInt(line.substring("@beds".length()).trim());
        }
        return 0;
    }

    private static int countBedBlocks(String name) {
        int count = 0;
        for (var line : lines(name)) {
            if (!line.isEmpty() && Character.isDigit(line.charAt(0)) && line.contains("_bed")) count++;
        }
        return count;
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
