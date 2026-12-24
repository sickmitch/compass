"""Derive a compact offline street and locality index from one Geofabrik snapshot.

The index is a UTF-8, tab-separated, line-oriented file so that the package splitter and
Android can stream it without materializing a document tree. Records:

    #compass-street-index <TAB> 1 <TAB> generatedAt <TAB> observedAt <TAB> pbfSha256
    C <TAB> index <TAB> comune <TAB> province
    L <TAB> id <TAB> name <TAB> kind <TAB> comuneIndex <TAB> lat <TAB> lon
    S <TAB> id <TAB> name <TAB> comuneIndex <TAB> lat <TAB> lon <TAB> alias|alias

House numbers and POIs are intentionally absent. A street point is the start of the named
street: the end of its connected chain closest to the comune centre, the usual Italian
house-numbering origin. ``comuneIndex`` is ``-1`` outside every known municipality.
"""

from __future__ import annotations

import math
import os
import unicodedata
from array import array
from collections import defaultdict
from datetime import UTC, datetime
from pathlib import Path
from tempfile import NamedTemporaryFile

import osmium
from osmium.osm import NODE, RELATION, WAY

SCHEMA_VERSION = 1
FILENAME = "streets.tsv"
HEADER = "#compass-street-index"
STREET_HIGHWAYS = frozenset({
    "motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential",
    "living_street", "pedestrian", "service", "road",
})
PLACE_KINDS = frozenset({"city", "town", "village", "hamlet", "suburb", "quarter"})
ALIAS_KEYS = ("alt_name", "official_name", "old_name")
MAX_NAME = 120
MAX_ALIASES = 4
MAX_BYTES = 512 * 1024**2
CELL = 500_000  # 0.05 degrees in osmium's 1e-7 fixed-point coordinates.
# Same-name pieces of one comune closer than this are one street: dual carriageways,
# roundabouts, squares drawn as several ways, or chains broken at another way's node.
JOIN_METRES = 250.0


def normalize(text: str) -> str:
    """Case- and accent-insensitive key shared by the extractor and Android search."""
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    plain = "".join(char for char in decomposed if not unicodedata.combining(char))
    return " ".join("".join(c if c.isalnum() else " " for c in plain).split())


def read_header(path: Path) -> dict[str, str]:
    """Return the header fields of an index file, or an empty mapping if it is not one."""
    with path.open(encoding="utf-8") as file:
        fields = file.readline().rstrip("\n").split("\t")
    if len(fields) != 5 or fields[0] != HEADER or fields[1] != str(SCHEMA_VERSION):
        return {}
    return dict(zip(("schemaVersion", "generatedAt", "observedAt", "pbfSha256"),
                    fields[1:], strict=True))


def _clean(text: str | None) -> str | None:
    if not text:
        return None
    value = " ".join(text.replace("|", " ").split())[:MAX_NAME].strip()
    return value or None


class _Boundary:
    """Even-odd point test over an unordered set of boundary segments.

    Member ways need not be assembled into rings: parity across all outer and inner
    segments gives the same answer for closed boundaries and stays cheap per point.
    """

    __slots__ = ("bands", "key", "max_x", "max_y", "min_x", "min_y", "name", "ref", "step")

    def __init__(
        self, key: int, name: str, ref: str | None, segments: list[tuple[int, int, int, int]],
    ):
        self.key = key
        self.name = name
        self.ref = ref
        xs = [v for s in segments for v in (s[0], s[2])]
        ys = [v for s in segments for v in (s[1], s[3])]
        self.min_x, self.max_x, self.min_y, self.max_y = min(xs), max(xs), min(ys), max(ys)
        count = max(1, min(512, len(segments) // 8))
        self.step = (self.max_y - self.min_y) // count + 1
        self.bands = [array("i") for _ in range(count)]
        for x1, y1, x2, y2 in segments:
            first = (min(y1, y2) - self.min_y) // self.step
            last = (max(y1, y2) - self.min_y) // self.step
            for band in range(first, last + 1):
                self.bands[band].extend((x1, y1, x2, y2))

    def contains(self, x: int, y: int) -> bool:
        if not (self.min_x <= x <= self.max_x and self.min_y <= y <= self.max_y):
            return False
        band = self.bands[(y - self.min_y) // self.step]
        inside = False
        for i in range(0, len(band), 4):
            x1, y1, x2, y2 = band[i], band[i + 1], band[i + 2], band[i + 3]
            if (y1 > y) != (y2 > y) and x < x1 + (y - y1) * (x2 - x1) / (y2 - y1):
                inside = not inside
        return inside

    @property
    def centre(self) -> tuple[int, int]:
        return (self.min_x + self.max_x) // 2, (self.min_y + self.max_y) // 2


class _Index:
    def __init__(self, boundaries: list[_Boundary]):
        self.boundaries = boundaries
        self.cells: dict[tuple[int, int], list[int]] = defaultdict(list)
        for number, item in enumerate(boundaries):
            for cx in range(item.min_x // CELL, item.max_x // CELL + 1):
                for cy in range(item.min_y // CELL, item.max_y // CELL + 1):
                    self.cells[cx, cy].append(number)

    def find(self, x: int, y: int) -> int:
        for number in self.cells.get((x // CELL, y // CELL), ()):
            if self.boundaries[number].contains(x, y):
                return number
        return -1


def _boundaries(relations: dict, way_refs: dict, locations) -> list[_Boundary]:
    result = []
    for key, (name, ref, members) in sorted(relations.items()):
        segments = []
        for way_id in members:
            refs = way_refs.get(way_id)
            if refs is None:
                continue
            points = [_xy(locations, node) for node in refs]
            segments.extend(
                (a[0], a[1], b[0], b[1]) for a, b in zip(points, points[1:], strict=False)
                if a is not None and b is not None and a[1] != b[1]
            )
        if segments:
            result.append(_Boundary(key, name, ref, segments))
    return result


def _xy(locations, node: int) -> tuple[int, int] | None:
    try:
        location = locations.get(node)
    except KeyError:
        return None
    return (location.x, location.y) if location.valid() else None


def _distance(a: tuple[int, int], b: tuple[int, int]) -> int:
    return (a[0] - b[0]) ** 2 + (a[1] - b[1]) ** 2


class _Streets:
    """Columnar storage: national extracts hold millions of named ways."""

    def __init__(self) -> None:
        self.ids = array("q")
        self.first = array("q")
        self.last = array("q")
        self.middle = array("q")
        self.name = array("i")
        self.names: list[str] = []
        self.name_numbers: dict[str, int] = {}
        self.aliases: dict[int, tuple[str, ...]] = {}

    def add(self, way_id: int, name: str, aliases: tuple[str, ...], ends: tuple[int, int, int]):
        number = self.name_numbers.get(name)
        if number is None:
            number = self.name_numbers[name] = len(self.names)
            self.names.append(name)
        if aliases:
            self.aliases[len(self.ids)] = aliases
        self.ids.append(way_id)
        self.name.append(number)
        self.first.append(ends[0])
        self.last.append(ends[1])
        self.middle.append(ends[2])

    def components(self, members: list[int], locations=None) -> list[list[int]]:
        parent = {member: member for member in members}

        def root(i: int) -> int:
            while parent[i] != i:
                parent[i] = parent[parent[i]]
                i = parent[i]
            return i

        by_end: dict[int, int] = {}
        for member in members:
            for end in (self.first[member], self.last[member]):
                if end in by_end:
                    parent[root(member)] = root(by_end[end])
                else:
                    by_end[end] = member
        if locations is not None and len(members) > 1:
            # Join pieces whose end points are close, through a grid of JOIN_METRES cells.
            # Cells must span JOIN_METRES of longitude up to 53N, which covers Italy.
            size = int(JOIN_METRES / 111_320 * 1e7 / 0.6) + 1
            cells: dict[tuple[int, int], list[tuple[int, int, int]]] = defaultdict(list)
            for member in members:
                for end in (self.first[member], self.last[member]):
                    xy = _xy(locations, end)
                    if xy is None:
                        continue
                    cx, cy = xy[0] // size, xy[1] // size
                    for dx in (-1, 0, 1):
                        for dy in (-1, 0, 1):
                            for other, ox, oy in cells.get((cx + dx, cy + dy), ()):
                                if _metres(xy, (ox, oy)) <= JOIN_METRES:
                                    parent[root(member)] = root(other)
                    cells[cx, cy].append((member, *xy))
        groups: dict[int, list[int]] = defaultdict(list)
        for member in members:
            groups[root(member)].append(member)
        return list(groups.values())

    def start(self, component: list[int], centre: tuple[int, int] | None, locations):
        degree: dict[int, int] = defaultdict(int)
        for member in component:
            degree[self.first[member]] += 1
            degree[self.last[member]] += 1
        ends = sorted(node for node, count in degree.items() if count == 1)
        candidates = [(node, xy) for node in ends if (xy := _xy(locations, node)) is not None]
        if not candidates:
            first = min(component, key=self.ids.__getitem__)
            return _xy(locations, self.first[first])
        if centre is None:
            return candidates[0][1]
        return min(candidates, key=lambda item: (_distance(item[1], centre), item[0]))[1]

    def row(self, component: list[int]) -> tuple[int, str, list[str]]:
        names = [self.names[self.name[member]] for member in component]
        display = max(sorted(set(names)), key=names.count)
        aliases = list(dict.fromkeys(
            alias for member in component
            for alias in (*self.aliases.get(member, ()), self.names[self.name[member]])
            if alias != display
        ))[:MAX_ALIASES]
        return min(self.ids[member] for member in component), display, aliases


def _metres(a: tuple[int, int], b: tuple[int, int]) -> float:
    lat = math.radians((a[1] + b[1]) / 2e7)
    dx = math.radians((a[0] - b[0]) / 1e7) * math.cos(lat)
    dy = math.radians((a[1] - b[1]) / 1e7)
    return 6_371_000.0 * math.hypot(dx, dy)


def _coordinate(value: int) -> str:
    return f"{value / 1e7:.6f}"


def build(pbf: Path, output: Path, *, pbf_sha256: str) -> dict[str, int]:
    """Write the index atomically to ``output`` and return record counts."""
    with osmium.io.Reader(str(pbf)) as reader:
        observed_at = reader.header().get("osmosis_replication_timestamp")
    if not observed_at:
        raise ValueError("PBF has no replication timestamp")

    comuni: dict[int, tuple[str, str | None, list[int]]] = {}
    provinces: dict[int, tuple[str, str | None, list[int]]] = {}
    labels: dict[int, int] = {}
    for obj in osmium.FileProcessor(str(pbf), RELATION).with_filter(
        osmium.filter.TagFilter(("boundary", "administrative"))
    ):
        level = obj.tags.get("admin_level")
        # Bilingual areas tag e.g. "Casteddu/Cagliari"; the Italian name reads better as context.
        name = _clean(obj.tags.get("name:it")) or _clean(obj.tags.get("name"))
        if level not in {"6", "8"} or not name:
            continue
        members = sorted({m.ref for m in obj.members if m.type == "w"
                          and m.role in {"outer", "inner", ""}})
        if level == "8":
            comuni[obj.id] = (name, None, members)
            label = next((m.ref for m in obj.members if m.type == "n"
                          and m.role in {"label", "admin_centre"}), None)
            if label is not None:
                labels[obj.id] = label
        else:
            short = _clean(obj.tags.get("ref") or obj.tags.get("short_name"))
            provinces[obj.id] = (name, short if short and len(short) <= 4 else None, members)

    boundary_ways = array("q", sorted({w for _, _, m in (*comuni.values(), *provinces.values())
                                       for w in m}))
    needed = array("q", labels.values())
    way_refs: dict[int, array] = {}
    if boundary_ways:
        for obj in osmium.FileProcessor(str(pbf), WAY).with_filter(
            osmium.filter.IdFilter(boundary_ways)
        ):
            refs = array("q", (node.ref for node in obj.nodes))
            way_refs[obj.id] = refs
            needed.extend(refs)

    streets = _Streets()
    for obj in osmium.FileProcessor(str(pbf), WAY).with_filter(
        osmium.filter.KeyFilter("highway")
    ):
        if obj.tags.get("highway") not in STREET_HIGHWAYS or len(obj.nodes) < 2:
            continue
        local = _clean(obj.tags.get("name"))
        name = _clean(obj.tags.get("name:it")) or local
        if not name or obj.tags.get("area") == "yes":
            continue
        # The full local name (e.g. "Via Roma - Romstraße") stays searchable as an alias.
        aliases = tuple(dict.fromkeys(
            alias for key in ("name", *ALIAS_KEYS) for part in (obj.tags.get(key) or "").split(";")
            if (alias := _clean(part)) and alias != name
        ))[:MAX_ALIASES]
        nodes = obj.nodes
        first, last, middle = nodes[0].ref, nodes[len(nodes) - 1].ref, nodes[len(nodes) // 2].ref
        streets.add(obj.id, name, aliases, (first, last, middle))
        needed.extend((first, last, middle))

    locations = osmium.index.create_map("sparse_mem_array")
    places = []
    for obj in osmium.FileProcessor(str(pbf), NODE).with_filter(osmium.filter.IdFilter(needed)):
        locations.set(obj.id, obj.location)
    del needed
    for obj in osmium.FileProcessor(str(pbf), NODE).with_filter(
        osmium.filter.KeyFilter("place")
    ):
        kind = obj.tags.get("place")
        local = _clean(obj.tags.get("name"))
        name = _clean(obj.tags.get("name:it")) or local
        if kind in PLACE_KINDS and name and obj.location.valid():
            places.append((obj.id, name, local or name, kind, obj.location.x, obj.location.y))

    comune_index = _Index(_boundaries(comuni, way_refs, locations))
    province_index = _Index(_boundaries(provinces, way_refs, locations))
    del way_refs

    place_rows = []
    named_places: dict[tuple[int, str], tuple[int, int]] = {}
    for node_id, name, local, kind, x, y in places:
        number = comune_index.find(x, y)
        place_rows.append((f"n{node_id}", name, kind, number, x, y))
        # Match the comune by Italian or local name so it does not get a second row.
        for label in {name, local}:
            named_places.setdefault((number, normalize(label)), (x, y))

    centres: list[tuple[int, int]] = []
    comune_rows = []
    for number, boundary in enumerate(comune_index.boundaries):
        label = labels.get(boundary.key)
        centre = ((_xy(locations, label) if label is not None else None)
                  or named_places.get((number, normalize(boundary.name)))
                  or boundary.centre)
        centres.append(centre)
        province = province_index.find(*centre)
        comune_rows.append((boundary.name, province_index.boundaries[province].ref
                            if province >= 0 else None))
        if (number, normalize(boundary.name)) not in named_places:
            place_rows.append((f"c{number}", boundary.name, "municipality", number, *centre))

    keys = [normalize(name) for name in streets.names]
    grouped: dict[tuple[str, int], list[int]] = defaultdict(list)
    for member, node in enumerate(streets.middle):
        middle = _xy(locations, node)
        if middle is not None:
            grouped[keys[streets.name[member]], comune_index.find(*middle)].append(member)
    del keys

    output.parent.mkdir(parents=True, exist_ok=True)
    counts = {"comuni": len(comune_rows), "localities": len(place_rows), "streets": 0}
    with NamedTemporaryFile(
        "w", encoding="utf-8", newline="\n", dir=output.parent, prefix=".streets-",
        suffix=".tmp", delete=False,
    ) as file:
        temporary = Path(file.name)
        try:
            generated = datetime.now(UTC).isoformat(timespec="seconds")
            file.write(f"{HEADER}\t{SCHEMA_VERSION}\t{generated}\t{observed_at}\t{pbf_sha256}\n")
            for number, (name, province) in enumerate(comune_rows):
                file.write(f"C\t{number}\t{name}\t{province or ''}\n")
            for row_id, name, kind, number, x, y in sorted(place_rows):
                file.write(f"L\t{row_id}\t{name}\t{kind}\t{number}\t"
                           f"{_coordinate(y)}\t{_coordinate(x)}\n")
            for (_, number), members in sorted(grouped.items()):
                centre = centres[number] if number >= 0 else None
                written: list[tuple[int, int]] = []
                for component in streets.components(members, locations):
                    start = streets.start(component, centre, locations)
                    # Pieces that still start next to a written street duplicate it.
                    if start is None or any(_metres(start, p) <= JOIN_METRES for p in written):
                        continue
                    written.append(start)
                    way_id, display, aliases = streets.row(component)
                    file.write(f"S\tw{way_id}\t{display}\t{number}\t{_coordinate(start[1])}\t"
                               f"{_coordinate(start[0])}\t{'|'.join(aliases)}\n")
                    counts["streets"] += 1
            file.flush()
            if file.tell() > MAX_BYTES:
                raise ValueError("Offline street index exceeds size limit")
            os.fsync(file.fileno())
            temporary.replace(output)
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
    return counts
