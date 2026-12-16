package citysim;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Exports the v2 prototype state as a standalone SVG for offline review (no browser needed). */
public final class HierarchyVisualizer {
    private HierarchyVisualizer() {}

    public static void export(Path file, CityPlan plan) throws IOException {
        var g = plan.grid();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (var u : plan.units()) {
            var c = u.cell();
            minX = Math.min(minX, g.west(c)); maxX = Math.max(maxX, g.east(c));
            minZ = Math.min(minZ, g.north(c)); maxZ = Math.max(maxZ, g.south(c));
        }
        if (minX == Integer.MAX_VALUE) { Files.writeString(file, "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"20\"/>"); return; }
        int pad = 24, scale = 6;
        int x0 = minX - pad, z0 = minZ - pad, w = maxX - minX + 1 + 2 * pad, d = maxZ - minZ + 1 + 2 * pad;
        var svg = new StringBuilder();
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(w * scale).append("\" height=\"").append(d * scale)
                .append("\" viewBox=\"").append(x0).append(' ').append(z0).append(' ').append(w).append(' ').append(d).append("\">");
        svg.append("<rect x=\"").append(x0).append("\" y=\"").append(z0).append("\" width=\"").append(w).append("\" height=\"").append(d).append("\" fill=\"#f4f2e8\"/>");
        svg.append("<title>LivingCity v2 hierarchical spatial prototype</title>");
        // parcels (zoned: residential green)
        for (var p : plan.parcels()) {
            var r = p.rect();
            svg.append("<rect x=\"").append(r.x()).append("\" y=\"").append(r.z()).append("\" width=\"").append(r.width())
                    .append("\" height=\"").append(r.depth()).append("\" fill=\"#b5cc9e\" stroke=\"#5a7a48\" stroke-width=\"0.3\"/>");
        }
        // reserved corridors (drawn semi-transparent; higher levels darker)
        String[] colors = {"", "#9aa7b0", "#7d8ea0", "#5f7590", "#46607f", "#2f4a6e"};
        for (var s : plan.streets()) {
            var r = s.corridor();
            svg.append("<rect x=\"").append(r.x()).append("\" y=\"").append(r.z()).append("\" width=\"").append(r.width())
                    .append("\" height=\"").append(r.depth()).append("\" fill=\"").append(colors[Math.min(s.level(), 5)])
                    .append("\" opacity=\"0.55\"/>");
            // built way (agricultural)
            var b = s.built();
            svg.append("<rect x=\"").append(b.x()).append("\" y=\"").append(b.z()).append("\" width=\"").append(b.width())
                    .append("\" height=\"").append(b.depth()).append("\" fill=\"#3b3b3b\"/>");
        }
        // grid lines (light) to show the hierarchy lattice
        for (var u : plan.units()) {
            var c = u.cell();
            svg.append("<rect x=\"").append(g.west(c)).append("\" y=\"").append(g.north(c)).append("\" width=\"").append(c.size())
                    .append("\" height=\"").append(c.size()).append("\" fill=\"none\" stroke=\"#c9c2a8\" stroke-width=\"0.25\" stroke-dasharray=\"1 1\"/>");
        }
        svg.append("</svg>");
        Files.writeString(file, svg.toString());
    }
}
