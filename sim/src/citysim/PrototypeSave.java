package citysim;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Prototype binary save for the v2 spatial model. It persists exactly the two things the model
 * treats as durable — the {@link SpatialConfig} and the committed units (cells, zone, parcels) —
 * and nothing derived. Reloading rebuilds streets, corridors and clear areas from those numbers.
 * The format is the prototype's own; production save integration is Stage B.
 */
public final class PrototypeSave {
    private static final int MAGIC = 0x4C435632; // "LCV2"
    private static final int VERSION = 1;

    private PrototypeSave() {}

    public static void save(Path file, CityPlan plan) throws IOException {
        try (var out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            var cfg = plan.config();
            out.writeLong(cfg.seed());
            out.writeInt(cfg.originX());
            out.writeInt(cfg.originZ());
            out.writeUTF(cfg.strategy().name());
            out.writeInt(cfg.baseSize());
            out.writeInt(cfg.generatorVersion());
            for (int level = 0; level <= 5; level++) { out.writeInt(cfg.roadSpec().reserved(level)); out.writeInt(cfg.roadSpec().built(level)); }
            var units = plan.units();
            out.writeInt(units.size());
            for (var u : units) {
                out.writeLong(u.id());
                out.writeUTF(u.zone().name());
                out.writeInt(1); // one own-level cell per unit; base coverage is derived from its level
                out.writeInt(u.cell().level()); out.writeInt(u.cell().i()); out.writeInt(u.cell().j());
                out.writeBoolean(u.rebuilt());
                out.writeInt(u.parcels().size());
                for (var p : u.parcels()) {
                    out.writeLong(p.id());
                    writeRect(out, p.rect());
                    out.writeUTF(p.frontage().name());
                    out.writeLong(p.frontageStreet());
                    out.writeInt(p.frontageLength());
                }
            }
        }
    }

    public static CityPlan load(Path file) throws IOException {
        try (var in = new DataInputStream(Files.newInputStream(file))) {
            if (in.readInt() != MAGIC) throw new IOException("not a v2 prototype save");
            if (in.readInt() != VERSION) throw new IOException("unsupported version");
            long seed = in.readLong(); int ox = in.readInt(), oz = in.readInt();
            var strategy = SpatialConfig.Strategy.valueOf(in.readUTF());
            int base = in.readInt(), gen = in.readInt();
            int[] reserved = new int[6], built = new int[6];
            for (int level = 0; level <= 5; level++) { reserved[level] = in.readInt(); built[level] = in.readInt(); }
            var plan = new CityPlan(new SpatialConfig(seed, ox, oz, strategy, base, gen, new SpatialConfig.RoadSpec(reserved, built)));
            int unitCount = in.readInt();
            for (int u = 0; u < unitCount; u++) {
                long id = in.readLong();
                var zone = Zone.valueOf(in.readUTF());
                int cellCount = in.readInt();
                var cells = new ArrayList<HierarchicalGrid.Cell>(cellCount);
                for (int k = 0; k < cellCount; k++) cells.add(new HierarchicalGrid.Cell(in.readInt(), in.readInt(), in.readInt()));
                boolean rebuilt = in.readBoolean();
                int parcelCount = in.readInt();
                var parcels = new ArrayList<Parcel>(parcelCount);
                for (int i = 0; i < parcelCount; i++) {
                    long pid = in.readLong();
                    var rect = readRect(in);
                    var side = Parcel.Side.valueOf(in.readUTF());
                    long road = in.readLong();
                    int length = in.readInt();
                    parcels.add(new Parcel(pid, id, zone, rect, side, road, length));
                }
                plan.restoreUnit(id, zone, cells.get(0), parcels, rebuilt);
            }
            return plan;
        }
    }

    private static void writeRect(DataOutputStream out, SpatialIndex.Rect r) throws IOException {
        out.writeInt(r.x()); out.writeInt(r.z()); out.writeInt(r.width()); out.writeInt(r.depth());
    }

    private static SpatialIndex.Rect readRect(DataInputStream in) throws IOException {
        return new SpatialIndex.Rect(in.readInt(), in.readInt(), in.readInt(), in.readInt());
    }
}
