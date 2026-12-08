#!/usr/bin/env python3
"""Generate functional test blueprints in the existing .bp format.

Builder MCP is unavailable in this session, so the assets are produced directly in the
established format rather than by placing blocks in Minecraft. This does not introduce a second
blueprint system: the output is the same line-per-block text format the mod already reads.

Dimensions match BuildingDefinitions exactly, because CityLand rejects a site whose blueprint size
disagrees with its reserved plot. Every asset declares a floor layer at y=0, an entrance on the
footprint edge, and the metadata the simulation contract requires.
"""
import os
import sys

OUT = sys.argv[1] if len(sys.argv) > 1 else "src/main/resources/data/livingcity/blueprints"

# name -> (kind, width, height, depth, beds, description)
# Width and depth must match BuildingDefinitions exactly: CityLand refuses a site whose blueprint
# disagrees with its reserved plot. HOUSE is 7x9, the service buildings are 9x9, the civic
# buildings are 16x16 and CASTLE is 24x24.
#
# The large-footprint test asset uses the existing CASTLE kind rather than a new mechanism type,
# because BuildingKind is a red line: "MVP 3 mechanism types, appearance variants are assets and
# do not add types". A 24x24 footprint cannot share a 28-clear cell with anything else, so it is
# the honest way to exercise aggregation.
ASSETS = {
    "house_small_test": ("HOUSE", 7, 7, 9, 4, "small residential house"),
    "workshop_test": ("SAWMILL", 9, 7, 9, 0, "workshop"),
    "warehouse_test": ("WAREHOUSE", 9, 8, 9, 0, "warehouse"),
    "market_test": ("TRADE_POST", 9, 7, 9, 0, "market"),
    "town_hall_test": ("PLAZA", 16, 12, 16, 0, "town hall"),
    "plaza_well_test": ("WELL", 16, 6, 16, 0, "public well and small plaza"),
    "large_industrial_test": ("CASTLE", 24, 12, 24, 0, "large-footprint test building for aggregation"),
}


def emit(name, kind, width, height, depth, beds, description):
    lines = []
    lines.append("@id          %s" % name)
    lines.append("@kind        %s" % kind)
    lines.append("@size        %dx%dx%d" % (width, height, depth))
    lines.append("@floor_y     0")
    lines.append("@origin      bottom-center")
    lines.append("@author      LivingCity test asset generator")
    lines.append("@license     CC0")
    lines.append("@beds        %d" % beds)
    lines.append("# %s" % description)
    lines.append("# Functional test asset, not final art. Blocks are ordinary Minecraft blocks.")
    blocks = []

    def put(x, y, z, block, category="S"):
        blocks.append((y, x, z, block, category))

    # Floor layer must be complete at y=0.
    for z in range(depth):
        for x in range(width):
            put(x, 0, z, "minecraft:cobblestone")
    # Walls: four sides, height 1..h-2, leaving the top open as a simple roof line.
    wall_top = max(2, height - 1)
    for y in range(1, wall_top):
        for x in range(width):
            put(x, y, 0, "minecraft:oak_planks")
            put(x, y, depth - 1, "minecraft:oak_planks")
        for z in range(1, depth - 1):
            put(0, y, z, "minecraft:oak_planks")
            put(width - 1, y, z, "minecraft:oak_planks")
    # Roof layer.
    for z in range(depth):
        for x in range(width):
            put(x, wall_top, z, "minecraft:oak_slab")

    # Entrance: a door on the south edge (z = depth-1), centred. A real door occupies two layers.
    door_x = width // 2
    put(door_x, 1, depth - 1, "minecraft:oak_door[facing=south,half=lower,hinge=left,open=false,powered=false]")
    put(door_x, 2, depth - 1, "minecraft:oak_door[facing=south,half=upper,hinge=left,open=false,powered=false]")
    # Entrance metadata must sit on the footprint edge and touch the road.
    entrance = "%d,0,%d" % (door_x, depth - 1)

    # Interior fixtures by kind.
    if kind == "HOUSE":
        # A bed occupies two blocks (head and foot), so @beds N needs exactly 2N bed blocks.
        # Block ids follow the existing assets: minecraft:white_bed with facing, occupied and part.
        # Each bed is laid along z, then the next column is used.
        placed = 0
        for x in range(1, width - 1):
            z = 1
            while z + 1 <= depth - 2 and placed < beds:
                put(x, 1, z, "minecraft:white_bed[facing=south,occupied=false,part=foot]")
                put(x, 1, z + 1, "minecraft:white_bed[facing=south,occupied=false,part=head]")
                placed += 1
                z += 2
            if placed >= beds:
                break
        if placed != beds:
            raise SystemExit("%s: placed %d beds, declared %d" % (name, placed, beds))
    elif kind in ("SAWMILL", "SMELTER"):
        put(width // 2, 1, depth // 2, "minecraft:crafting_table")
        put(1, 1, 1, "minecraft:barrel", "C")
    elif kind == "WAREHOUSE":
        put(1, 1, 1, "minecraft:chest", "C")
        put(width - 2, 1, 1, "minecraft:chest", "C")
        put(1, 1, depth - 2, "minecraft:barrel", "C")
        put(width - 2, 1, depth - 2, "minecraft:barrel", "C")
    elif kind == "TRADE_POST":
        put(1, 1, 1, "minecraft:barrel", "C")
        put(width - 2, 1, 1, "minecraft:barrel", "C")
        put(width // 2, 1, 1, "minecraft:crafting_table")
    elif kind == "WELL":
        cx, cz = width // 2, depth // 2
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                if dx == 0 and dz == 0:
                    put(cx, 1, cz, "minecraft:water", "D")
                else:
                    put(cx + dx, 1, cz + dz, "minecraft:cobblestone")
    elif kind == "PLAZA":
        # A town hall keeps a clear assembly floor in the middle.
        for y in (1, 2):
            put(width // 2, y, 0, "minecraft:glass", "S")

    # Insert the entrance line after the @beds metadata block.
    header_end = next(i for i, line in enumerate(lines) if line.startswith("# Functional"))
    lines.insert(header_end, "@entrance    %s" % entrance)

    # Dependency order: supporting blocks first. Sort by layer then by position, which keeps the
    # floor below the walls and the walls below anything attached to them.
    blocks.sort(key=lambda row: (row[0], row[2], row[1]))
    seen = set()
    for y, x, z, block, category in blocks:
        key = (x, y, z)
        if key in seen:
            continue
        seen.add(key)
        lines.append("%d,%d,%d %s %s" % (x, y, z, block, category))
    return "\n".join(lines) + "\n"


def main():
    os.makedirs(OUT, exist_ok=True)
    for name, (kind, width, height, depth, beds, description) in ASSETS.items():
        text = emit(name, kind, width, height, depth, beds, description)
        path = os.path.join(OUT, name + ".bp")
        with open(path, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
        print("wrote %s (%dx%dx%d, %d beds)" % (path, width, height, depth, beds))


if __name__ == "__main__":
    main()
