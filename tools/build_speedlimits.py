"""
Packs the roads of an OpenStreetMap extract into a small SQLite file the app reads offline.

    tools/.venv/bin/python tools/build_speedlimits.py IN.osm.pbf OUT.db [MORE_IN.osm ...]

Extra inputs are read into the same file, e.g. a separate download of speed cameras.

What goes in the file:
  roads       one row per drivable road: the tags the app needs to work out the limit,
              and its shape as little-endian int32 pairs (lat, lon in millionths of a degree).
  road_tiles  which roads pass through each map square (zoom-14 tile, about 2.4 km wide),
              so the app reads only the roads of the square it is in.
  cameras     fixed speed cameras (OSM highway=speed_camera) with their limit when tagged.
              Cameras closer than CAMERA_MERGE_M are kept once (OSM often has one per carriageway).
  meta        when the data was made.

The speed limit itself is worked out on the phone by RoadLimits.limitFor(), so the rules
live in one place. Tile numbering must match SpeedLimitProvider.tileKey() in the app.
"""
import math
import os
import sqlite3
import struct
import sys
import time

import osmium

ROAD_TYPES = {
    "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified",
    "residential", "living_street",
    "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link",
}
ZOOM = 14
MARGIN_M = 40.0  # a road this close to a square's edge is listed in the neighbouring square too
CAMERA_MERGE_M = 30.0


def tile_xy(lat: float, lon: float) -> tuple[int, int]:
    n = 1 << ZOOM
    lat_r = math.radians(lat)
    x = int((lon + 180.0) / 360.0 * n)
    y = int((1.0 - math.log(math.tan(lat_r) + 1.0 / math.cos(lat_r)) / math.pi) / 2.0 * n)
    return x, y


def tile_key(x: int, y: int) -> int:
    return x * (1 << ZOOM) + y


def distance_m(a, b) -> float:
    k = 111_320.0 * math.cos(math.radians((a[0] + b[0]) / 2))
    return math.hypot((a[1] - b[1]) * k, (a[0] - b[0]) * 110_540.0)


def parse_kmh(value):
    try:
        return int(value.split()[0]) if value and not value.endswith("mph") else None
    except ValueError:
        return None


def tiles_for_segment(a, b) -> set[int]:
    dlat = MARGIN_M / 110_540.0
    dlon = MARGIN_M / (111_320.0 * math.cos(math.radians(a[0])))
    lat0, lat1 = min(a[0], b[0]) - dlat, max(a[0], b[0]) + dlat
    lon0, lon1 = min(a[1], b[1]) - dlon, max(a[1], b[1]) + dlon
    x0, y0 = tile_xy(lat1, lon0)  # north-west corner (y grows southwards)
    x1, y1 = tile_xy(lat0, lon1)  # south-east corner
    return {tile_key(x, y) for x in range(x0, x1 + 1) for y in range(y0, y1 + 1)}


class RoadPacker(osmium.SimpleHandler):
    def __init__(self, db: sqlite3.Connection):
        super().__init__()
        self.db = db
        self.roads = []
        self.links = []
        self.cameras = []
        self.count = 0

    def node(self, n):
        if n.tags.get("highway") != "speed_camera":
            return
        p = (n.location.lat, n.location.lon)
        if any(distance_m(p, (c[1], c[2])) < CAMERA_MERGE_M for c in self.cameras):
            return
        self.cameras.append((n.id, p[0], p[1], parse_kmh(n.tags.get("maxspeed")), n.tags.get("ref")))

    def way(self, w):
        tags = w.tags
        if tags.get("highway") not in ROAD_TYPES:
            return
        try:
            pts = [(n.location.lat, n.location.lon) for n in w.nodes]
        except osmium.InvalidLocationError:
            return  # road crosses the edge of the extract
        if len(pts) < 2:
            return
        blob = struct.pack(f"<{len(pts) * 2}i", *(round(v * 1e6) for p in pts for v in p))
        self.roads.append((
            w.id, tags.get("highway"), tags.get("maxspeed"), tags.get("maxspeed:motorcar"),
            tags.get("oneway"), tags.get("lanes"), tags.get("dual_carriageway"), blob,
        ))
        tiles = set()
        for a, b in zip(pts, pts[1:]):
            tiles |= tiles_for_segment(a, b)
        self.links.extend((t, w.id) for t in tiles)
        self.count += 1
        if len(self.roads) >= 50_000:
            self.flush()

    def flush(self):
        self.db.executemany("INSERT OR IGNORE INTO roads VALUES (?,?,?,?,?,?,?,?)", self.roads)
        self.db.executemany("INSERT OR IGNORE INTO road_tiles VALUES (?,?)", self.links)
        self.roads.clear()
        self.links.clear()
        print(f"  {self.count:,} roads", flush=True)


def main(dst: str, sources: list[str]):
    if os.path.exists(dst):
        os.remove(dst)
    db = sqlite3.connect(dst)
    db.executescript("""
        PRAGMA journal_mode = OFF;
        PRAGMA synchronous = OFF;
        CREATE TABLE roads (
            id INTEGER PRIMARY KEY, highway TEXT NOT NULL, maxspeed TEXT, maxspeed_motorcar TEXT,
            oneway TEXT, lanes TEXT, dual_carriageway TEXT, points BLOB NOT NULL
        );
        CREATE TABLE road_tiles (tile INTEGER NOT NULL, road INTEGER NOT NULL,
                                 PRIMARY KEY (tile, road)) WITHOUT ROWID;
        CREATE TABLE cameras (id INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL,
                              maxspeed INTEGER, ref TEXT);
        CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
    """)
    started = time.time()
    packer = RoadPacker(db)
    for src in sources:
        packer.apply_file(src, locations=True, idx="flex_mem")
    packer.flush()
    db.executemany("INSERT INTO cameras VALUES (?,?,?,?,?)", packer.cameras)
    db.execute("CREATE INDEX cameras_lat ON cameras(lat)")
    src = sources[0]
    header = osmium.io.Reader(src, osmium.osm.osm_entity_bits.NOTHING).header()
    db.executemany("INSERT INTO meta VALUES (?,?)", [
        ("source", " + ".join(os.path.basename(s) for s in sources)),
        ("data_timestamp", header.get("osmosis_replication_timestamp", "")),
        ("built_at", time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())),
        ("zoom", str(ZOOM)),
    ])
    db.commit()
    db.execute("VACUUM")
    db.close()
    mb = os.path.getsize(dst) / 1e6
    print(f"Done: {packer.count:,} roads, {len(packer.cameras)} cameras, {mb:.1f} MB, {time.time() - started:.0f} s -> {dst}")


if __name__ == "__main__":
    main(sys.argv[2], [sys.argv[1], *sys.argv[3:]])
