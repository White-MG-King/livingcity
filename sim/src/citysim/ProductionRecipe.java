package citysim;

import java.util.*;

/** Immutable processing card. Energy units belong to a named adapter, never to an MC class. */
public record ProductionRecipe(String id, Map<String,Integer> inputs, List<Stockpile.Goods> outputs,
                               double hours, String energy, long energyCost) {
    public ProductionRecipe {
        inputs = Map.copyOf(inputs); outputs = List.copyOf(outputs);
        if (id==null || id.isBlank() || outputs.isEmpty() || hours <= 0 || !Double.isFinite(hours) || energyCost < 0
                || energy==null || energyCost>0&&energy.isBlank() || inputs.values().stream().anyMatch(n->n==null||n<1||n>1000000))
            throw new IllegalArgumentException("Invalid processing cost");
    }
    public static final List<String> WOODS = List.of("oak","birch","spruce","jungle","acacia","dark_oak","mangrove","cherry","crimson","warped");
    public static String log(String wood) { return "minecraft:" + wood + (wood.equals("crimson") || wood.equals("warped") ? "_stem" : "_log"); }
    public static String planks(String wood) { return "minecraft:" + wood + "_planks"; }
    public static Set<String> planks() { return Set.copyOf(WOODS.stream().map(ProductionRecipe::planks).toList()); }
    public static Set<String> logs() { return Set.copyOf(WOODS.stream().map(ProductionRecipe::log).toList()); }
    public static ProductionRecipe planks(String wood, boolean mill) {
        return new ProductionRecipe("planks/"+wood,Map.of(log(wood),1),Stockpile.stacks(planks(wood),4,64),mill?.05:.25,"",0);
    }
    public static List<String> woods(String biome) {
        if (biome.contains("birch")) return List.of("birch");
        if (biome.contains("dark_forest")) return List.of("dark_oak","oak");
        if (biome.contains("taiga")) return List.of("spruce");
        if (biome.contains("jungle")) return List.of("jungle","oak");
        if (biome.contains("savanna")) return List.of("acacia");
        if (biome.contains("mangrove")) return List.of("mangrove");
        if (biome.contains("cherry")) return List.of("cherry");
        return List.of("oak","birch");
    }
}
