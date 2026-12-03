package com.livingcity.stage;

import citysim.RoadCrossSection;
import citysim.RoadNetwork;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;

import java.util.Objects;

/**
 * One central place for the temporary programmatic road materials. The core
 * layer decides widths and roles; this palette only maps a role to a block.
 * Replacing it with a future road asset pack must not touch planning code.
 */
public record RoadPalette(BlockState lane, BlockState sidewalk, BlockState green,
                          BlockState median, BlockState base) {
    public RoadPalette {
        Objects.requireNonNull(lane, "lane");
        Objects.requireNonNull(sidewalk, "sidewalk");
        Objects.requireNonNull(green, "green");
        Objects.requireNonNull(median, "median");
        Objects.requireNonNull(base, "base");
    }

    /** Test surfaces by hierarchy. Higher levels read as increasingly formal paving. */
    public static RoadPalette forSpec(RoadNetwork.Spec spec) {
        Objects.requireNonNull(spec, "spec");
        return switch (Math.max(1, Math.min(5, spec.level()))) {
            case 1 -> new RoadPalette(Blocks.DIRT_PATH.getDefaultState(), Blocks.GRAVEL.getDefaultState(),
                    Blocks.GRASS_BLOCK.getDefaultState(), Blocks.GRASS_BLOCK.getDefaultState(),
                    Blocks.DIRT.getDefaultState());
            case 2 -> new RoadPalette(Blocks.GRAVEL.getDefaultState(), Blocks.SMOOTH_STONE.getDefaultState(),
                    Blocks.GRASS_BLOCK.getDefaultState(), Blocks.GRASS_BLOCK.getDefaultState(),
                    Blocks.DIRT.getDefaultState());
            case 3 -> new RoadPalette(Blocks.COBBLESTONE.getDefaultState(), Blocks.STONE_BRICKS.getDefaultState(),
                    Blocks.GRASS_BLOCK.getDefaultState(), Blocks.STONE_BRICKS.getDefaultState(),
                    Blocks.DIRT.getDefaultState());
            case 4 -> new RoadPalette(Blocks.STONE_BRICKS.getDefaultState(), Blocks.SMOOTH_STONE.getDefaultState(),
                    Blocks.GRASS_BLOCK.getDefaultState(), Blocks.STONE_BRICKS.getDefaultState(),
                    Blocks.DIRT.getDefaultState());
            default -> new RoadPalette(Blocks.POLISHED_ANDESITE.getDefaultState(), Blocks.SMOOTH_STONE.getDefaultState(),
                    Blocks.GRASS_BLOCK.getDefaultState(), Blocks.STONE_BRICKS.getDefaultState(),
                    Blocks.DIRT.getDefaultState());
        };
    }

    /** True for every programmatic test surface, so a same-corridor upgrade can replace it. */
    public static boolean testSurface(BlockState state) {
        return state.isOf(Blocks.DIRT_PATH) || state.isOf(Blocks.GRAVEL) || state.isOf(Blocks.SMOOTH_STONE)
                || state.isOf(Blocks.COBBLESTONE) || state.isOf(Blocks.STONE_BRICKS)
                || state.isOf(Blocks.POLISHED_ANDESITE) || state.isOf(Blocks.GRASS_BLOCK);
    }

    public BlockState state(RoadCrossSection.Role role) {
        return switch (Objects.requireNonNull(role, "role")) {
            case LANE -> lane;
            case SIDEWALK -> sidewalk;
            case GREEN -> green;
            case MEDIAN -> median;
        };
    }
}
