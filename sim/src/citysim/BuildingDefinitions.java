package citysim;

import java.util.*;

/** Mechanical definition independent of a Minecraft blueprint. */
public final class BuildingDefinitions {
    public record Definition(BuildingKind kind, String name, int width, int depth, int maxLevel,
                             double hours, int planks, int stone, int storage, double defense, String blueprint) {}
    private static final Map<BuildingKind, Definition> TYPES = new EnumMap<>(BuildingKind.class);
    static {
        add(BuildingKind.HOUSE,"住宅",7,9,3,60,16,8,0,0,"house_4bed_compact");
        add(BuildingKind.WELL,"水井",16,16,1,240,16,8,0,0,"well");
        add(BuildingKind.PLAZA,"广场",16,16,1,480,16,8,0,0,"chapel");
        add(BuildingKind.PORT,"港口",20,16,1,12,8,4,0,0,"port");
        add(BuildingKind.WAREHOUSE,"仓库",9,9,3,40,8,4,54,0,null);
        add(BuildingKind.TRADE_POST,"商栈",9,9,2,80,24,12,0,0,null);
        add(BuildingKind.CASTLE,"城堡",24,24,2,240,64,96,0,.12,null);
        add(BuildingKind.WALL,"城墙段",16,3,2,30,8,16,0,.025,null);
        add(BuildingKind.SAWMILL,"锯木场",9,9,2,70,24,12,0,0,null);
        add(BuildingKind.MINE,"矿场",9,9,2,90,24,24,0,0,null);
        add(BuildingKind.SMELTER,"冶炼工坊",9,9,2,90,24,24,0,0,null);
        add(BuildingKind.SMITHY,"铁匠铺",9,9,2,120,32,32,0,0,null);
    }
    private static void add(BuildingKind kind,String name,int width,int depth,int max,double hours,int planks,int stone,int storage,double defense,String blueprint) {
        TYPES.put(kind,new Definition(kind,name,width,depth,max,hours,planks,stone,storage,defense,blueprint));
    }
    public static Definition get(BuildingKind kind) { return TYPES.get(kind); }
    public static boolean exists(BuildingKind kind) { return TYPES.containsKey(kind); }
    public static String blueprint(BuildingEntry entry) {
        var definition = get(entry.kind);
        return definition == null || entry.level > 1 ? null : definition.blueprint;
    }
    public static int beds(int level, CityConfig config) { return config.houseBeds * level; }
    public static double hours(BuildingKind kind, CityConfig config) {
        return switch(kind) {
            case HOUSE -> config.houseBuildHours; case WELL -> config.wellBuildHours;
            case PLAZA -> config.plazaBuildHours; default -> get(kind).hours;
        };
    }
    private BuildingDefinitions() {}
}
