package citysim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stage A.3 / A3-3: the real bundled Minecraft blueprints, parsed from
 * {@code src/main/resources/data/livingcity/blueprints/*.bp} (format: {@code @id}, {@code @kind},
 * {@code @size WxHxD}, optional {@code @floor_y}, {@code @entrance x,y,z}, then {@code x,y,z block}
 * lines; see {@code CityBlueprint.read}). Only footprint (width x depth) and entrance are used
 * here; heights and blocks are not.
 *
 * <p>The parser is independent of Minecraft and reads the repo's resource directory directly.
 * {@code footprint} is the horizontal projection of the {@code @size} box; {@link #facing()}
 * is the edge the entrance lies on (EAST if x==width-1, WEST if x==0, SOUTH if z==depth-1, NORTH
 * otherwise), matching CityBlueprint. All four quarter turns are allowed, so a footprint of WxD
 * can be placed as WxD or DxW.
 */
public final class BlueprintSizes {
    /** One blueprint's horizontal footprint and entrance. */
    public record Blueprint(String id, String kind, int width, int depth, int height, int entranceX, int entranceZ,
                            String facing, boolean entranceOnEdge, boolean hasBlocks) {
        /** True when the building fits an axis-aligned build envelope after optional 90° rotation. */
        public boolean fits(int envW, int envD) { return (width <= envW && depth <= envD) || (depth <= envW && width <= envD); }
        public int minSide() { return Math.min(width, depth); }
        public int maxSide() { return Math.max(width, depth); }
        public String footprint() { return width + "x" + depth; }
    }

    private BlueprintSizes() {}

    /** Parses every *.bp in the given directory (UTF-8). */
    public static List<Blueprint> load(Path blueprintsDir) throws IOException {
        var out = new ArrayList<Blueprint>();
        try (var stream = Files.list(blueprintsDir)) {
            var files = stream.filter(p -> p.getFileName().toString().endsWith(".bp")).sorted().toList();
            for (var f : files) out.add(parse(Files.readString(f, StandardCharsets.UTF_8)));
        }
        return out;
    }

    /** Parses one blueprint text (LF or CRLF). */
    public static Blueprint parse(String text) {
        String id = null, kind = null, facing = "?";
        int width = 0, depth = 0, height = 0, ex = -1, ez = -1, floorY = -1;
        boolean blocks = false;
        for (var raw : text.split("\n")) {
            var line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("@id")) id = line.split("\\s+")[1];
            else if (line.startsWith("@kind")) kind = line.split("\\s+")[1];
            else if (line.startsWith("@size")) {
                var parts = line.split("\\s+")[1].split("x");
                width = Integer.parseInt(parts[0]); height = Integer.parseInt(parts[1]); depth = Integer.parseInt(parts[2]);
            } else if (line.startsWith("@entrance")) {
                var parts = line.split("\\s+")[1].split(",");
                ex = Integer.parseInt(parts[0]); ez = Integer.parseInt(parts[2]);
            } else if (line.startsWith("@floor_y")) floorY = Integer.parseInt(line.split("\\s+")[1]);
            else if (Character.isDigit(line.charAt(0))) blocks = true;
        }
        if (id == null || width <= 0 || depth <= 0) throw new IllegalStateException("bad blueprint: missing id/size");
        boolean onEdge = ex >= 0 && (ex == 0 || ex == width - 1 || ez == 0 || ez == depth - 1);
        if (ex >= 0) {
            facing = ex == width - 1 ? "EAST" : ex == 0 ? "WEST" : ez == depth - 1 ? "SOUTH" : "NORTH";
        }
        return new Blueprint(id, kind == null ? "?" : kind, width, depth, height, ex, ez, facing, onEdge, blocks);
    }

    /** A summary count of how many blueprints fit at least one parcel buildable envelope of a plan. */
    public record FitReport(int units, int parcels, int unitsWithFittingParcel, Map<String, Integer> blueprintHits,
                            Map<String, Integer> blueprintParcelCounts) {}

    /** For every unit whose parcels have buildable envelopes (parcel eroded by setback), count blueprints that fit. */
    public static FitReport fit(CityPlan plan, int setback, List<Blueprint> blueprints) {
        int units = 0, parcels = 0, unitsFitting = 0;
        var hits = new LinkedHashMap<String, Integer>();
        var counts = new LinkedHashMap<String, Integer>();
        for (var b : blueprints) { hits.put(b.id(), 0); counts.put(b.id(), 0); }
        for (var u : plan.units()) {
            units++;
            boolean any = false;
            for (var p : u.parcels()) {
                parcels++;
                int ew = p.width() - 2 * setback, ed = p.depth() - 2 * setback;
                if (ew <= 0 || ed <= 0) continue;
                for (var b : blueprints) {
                    if (b.fits(ew, ed)) {
                        counts.merge(b.id(), 1, Integer::sum);
                        any = true;
                    }
                }
            }
            if (any) unitsFitting++;
        }
        for (var b : blueprints) hits.put(b.id(), Integer.valueOf(counts.get(b.id())));
        return new FitReport(units, parcels, unitsFitting, hits, counts);
    }

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args.length > 0 ? args[0] : "src/main/resources/data/livingcity/blueprints");
        var list = load(dir);
        System.out.println("id,kind,footprint,height,facing,entrance");
        for (var b : list) System.out.printf("%s,%s,%s,%d,%s,%d,%d%n", b.id(), b.kind(), b.footprint(), b.height(), b.facing(), b.entranceX(), b.entranceZ());
        System.out.println("total=" + list.size());
    }
}
