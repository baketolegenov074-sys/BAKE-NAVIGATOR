#!/usr/bin/env python3
"""Build a Kazakhstan offline address database for BAKE-NAVIGATOR.

Input: OSM XML (.osm) or PBF (.osm.pbf). Requires: pip install osmium
Output: addresses.db (SQLite + FTS5 + B-tree geographic grid).
"""
from __future__ import annotations

import argparse
import math
import os
import sqlite3
import sys
from pathlib import Path
from typing import Iterable

try:
    import osmium
except ImportError as exc:
    raise SystemExit("Missing dependency. Install it with: python -m pip install osmium") from exc

CELL_SIZE = 0.001
POI_TAGS = {
    ("amenity", "school"): "Школа",
    ("amenity", "hospital"): "Больница",
    ("amenity", "clinic"): "Поликлиника",
    ("amenity", "doctors"): "Медцентр",
    ("office", "government"): "ЦОН / госучреждение",
    ("shop", "mall"): "ТРЦ",
    ("leisure", "marketplace"): "Рынок",
    ("amenity", "marketplace"): "Рынок",
}
KAZAKH_FOLD = str.maketrans({
    "ә": "а", "ғ": "г", "қ": "к", "ң": "н", "ө": "о",
    "ұ": "у", "ү": "у", "һ": "х", "і": "и",
})
PREFIXES = {
    "ул": "улица", "улица": "улица", "көше": "улица", "кошеси": "улица", "көшесі": "улица",
    "пр": "проспект", "просп": "проспект", "проспект": "проспект", "дангылы": "проспект",
    "даңғылы": "проспект", "мкр": "микрорайон", "микрорайон": "микрорайон",
    "жм": "жилой массив", "ж/м": "жилой массив", "жилмассив": "жилой массив",
    "шағын": "микрорайон",
}


def norm(value: str) -> str:
    import re
    value = value.lower().translate(KAZAKH_FOLD).replace("ё", "е")
    value = value.replace("ж/м", " жилой массив ")
    value = re.sub(r"[^0-9a-zа-я]+", " ", value)
    words = [PREFIXES.get(w, w) for w in value.split()]
    return " ".join(words)


def first_name(tags) -> str:
    for key in ("name:ru", "name", "name:kk", "official_name", "alt_name"):
        value = tags.get(key)
        if value:
            return value.strip()
    return ""


def coords_for_way(way) -> list[tuple[float, float]]:
    result = []
    for node in way.nodes:
        try:
            if node.location.valid():
                result.append((node.location.lat, node.location.lon))
        except Exception:
            continue
    return result


def centroid(coords: list[tuple[float, float]]) -> tuple[float, float] | None:
    if not coords:
        return None
    if len(coords) < 3:
        return (sum(p[0] for p in coords) / len(coords), sum(p[1] for p in coords) / len(coords))
    # Polygon centroid in a local lon/lat plane; adequate for building footprints.
    ring = coords if coords[0] == coords[-1] else coords + [coords[0]]
    area2 = cx = cy = 0.0
    for a, b in zip(ring, ring[1:]):
        cross = a[1] * b[0] - b[1] * a[0]
        area2 += cross
        cx += (a[1] + b[1]) * cross
        cy += (a[0] + b[0]) * cross
    if abs(area2) < 1e-14:
        return (sum(p[0] for p in coords) / len(coords), sum(p[1] for p in coords) / len(coords))
    return (cy / (3.0 * area2), cx / (3.0 * area2))


def classify(tags) -> tuple[str, str]:
    place = tags.get("place")
    if place in ("city", "town", "village", "hamlet", "municipality", "isolated_dwelling"):
        return "place", ""
    if place in ("suburb", "neighbourhood", "quarter"):
        return "suburb", ""
    if tags.get("addr:housenumber") and (tags.get("addr:street") or tags.get("addr:place") or tags.get("name")):
        return "house", ""
    for (key, value), label in POI_TAGS.items():
        if tags.get(key) == value:
            return "poi", label
    if tags.get("amenity") == "place_of_worship" and tags.get("religion") == "muslim":
        return "poi", "Мечеть"
    if tags.get("building") and tags.get("addr:housenumber"):
        return "house", ""
    if tags.get("highway") and first_name(tags):
        return "street", ""
    return "", ""


def make_record(tags, lat: float, lon: float, object_id: str):
    kind, poi_label = classify(tags)
    if not kind:
        return None
    name = first_name(tags)
    street = tags.get("addr:street", "") or (name if kind == "street" else "")
    number = tags.get("addr:housenumber", "")
    district = tags.get("addr:suburb", "") or tags.get("addr:district", "") or tags.get("addr:neighbourhood", "")
    city = tags.get("addr:city", "") or tags.get("is_in:city", "")
    place = tags.get("addr:place", "")
    if kind == "house":
        title = f"{street or place or name}, {number}".strip(", ")
        if not street and place:
            title = f"мкр. {place}, {number}"
        subtitle = ", ".join(x for x in (district, city) if x)
    elif kind == "street":
        title = name
        subtitle = ", ".join(x for x in (district, city) if x)
    elif kind == "suburb":
        title = name
        subtitle = city
        district = name
    elif kind == "place":
        title = name
        subtitle = tags.get("place", "")
        city = name
    else:
        title = name or poi_label
        subtitle = ", ".join(x for x in (street, district, city) if x)
        name = title
    if not title:
        return None
    variants = [title, name, street, number, place, district, city,
                tags.get("name:ru", ""), tags.get("name:kk", ""),
                tags.get("official_name", ""), tags.get("alt_name", "")]
    # Add local abbreviations and their expanded equivalents to the same FTS text.
    variants.extend((f"улица {street}", f"ул {street}", f"{street} көшесі",
                     f"проспект {street}", f"даңғылы {street}",
                     f"микрорайон {district}", f"мкр {district}",
                     f"жилой массив {district}", f"жм {district}"))
    search_text = " ".join(norm(v) for v in variants if v)
    priority = {"house": 100, "poi": 80, "street": 55, "suburb": 45, "place": 35}[kind]
    return (kind, city, district, street, number, name, title, subtitle,
            lat, lon, priority, search_text, math.floor(lat / CELL_SIZE),
            math.floor(lon / CELL_SIZE), object_id)


class Handler(osmium.SimpleHandler):
    def __init__(self, db: sqlite3.Connection):
        super().__init__()
        self.db = db
        self.insert = db.cursor()
        self.count = 0

    def save(self, tags, lat: float, lon: float, object_id: str):
        record = make_record(tags, lat, lon, object_id)
        if record is None:
            return
        self.insert.execute("""
            INSERT INTO places(type,city,district,street,housenumber,name,display_title,
              subtitle,lat,lon,priority,search_text,lat_cell,lon_cell,osm_id)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, record)
        self.count += 1
        if self.count % 10000 == 0:
            self.db.commit()
            print(f"Imported {self.count:,} address objects...", file=sys.stderr)

    def node(self, node):
        if node.location.valid():
            self.save(node.tags, node.location.lat, node.location.lon, f"n{node.id}")

    def way(self, way):
        kind, _ = classify(way.tags)
        if not kind:
            return
        coords = coords_for_way(way)
        point = centroid(coords)
        if point:
            self.save(way.tags, point[0], point[1], f"w{way.id}")


def create_schema(db: sqlite3.Connection):
    db.executescript("""
      PRAGMA journal_mode=WAL;
      PRAGMA synchronous=NORMAL;
      PRAGMA temp_store=MEMORY;
      CREATE TABLE places(
        id INTEGER PRIMARY KEY,
        type TEXT NOT NULL,
        city TEXT, district TEXT, street TEXT, housenumber TEXT,
        name TEXT, display_title TEXT NOT NULL, subtitle TEXT,
        lat REAL NOT NULL, lon REAL NOT NULL, priority INTEGER NOT NULL DEFAULT 0,
        search_text TEXT NOT NULL,
        lat_cell INTEGER NOT NULL, lon_cell INTEGER NOT NULL,
        osm_id TEXT
      );
      CREATE INDEX places_grid_idx ON places(lat_cell,lon_cell);
      CREATE INDEX places_type_idx ON places(type,priority);
      CREATE INDEX places_name_idx ON places(display_title);
      CREATE VIRTUAL TABLE places_fts USING fts5(
        search_text, content='places', content_rowid='id',
        tokenize='unicode61 remove_diacritics 0'
      );
    """)


def main():
    parser = argparse.ArgumentParser(description="Create Bake Geocoder addresses.db from OSM.")
    parser.add_argument("input", type=Path, help="OSM .osm or .osm.pbf source file")
    parser.add_argument("-o", "--output", type=Path, default=Path("addresses.db"))
    args = parser.parse_args()
    if not args.input.is_file():
        parser.error(f"OSM input does not exist: {args.input}")
    if args.output.exists():
        backup = args.output.with_suffix(args.output.suffix + ".old")
        if backup.exists():
            backup.unlink()
        args.output.replace(backup)
        print(f"Previous database preserved as {backup}", file=sys.stderr)
    db = sqlite3.connect(args.output)
    try:
        create_schema(db)
        handler = Handler(db)
        print(f"Reading {args.input}...", file=sys.stderr)
        handler.apply_file(str(args.input), locations=True)
        db.commit()
        db.execute("INSERT INTO places_fts(rowid,search_text) SELECT id,search_text FROM places")
        db.commit()
        db.execute("PRAGMA optimize")
        db.execute("PRAGMA journal_mode=DELETE")
        db.commit()
        total = db.execute("SELECT COUNT(*) FROM places").fetchone()[0]
        print(f"Created {args.output}: {total:,} objects, {args.output.stat().st_size / 1024 / 1024:.1f} MiB")
        print("FTS5 and B-tree geographic grid are ready.")
    finally:
        db.close()


if __name__ == "__main__":
    main()
