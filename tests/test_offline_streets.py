import osmium
from osmium.osm import mutable

from compass.etl.offline_streets import build, normalize, read_header


def write_pbf(path):
    header = osmium.io.Header()
    header.set("osmosis_replication_timestamp", "2026-12-20T00:00:00Z")
    nodes = {
        # Comune Alfa: square 10.0-10.1 x 45.0-45.1, boundary split across two ways.
        1: (10.0, 45.0), 2: (10.1, 45.0), 3: (10.1, 45.1), 4: (10.0, 45.1),
        # Comune Beta: square 10.1-10.2, one closed way sharing the Alfa edge.
        5: (10.2, 45.0), 6: (10.2, 45.1),
        # Label and places.
        10: (10.05, 45.05),
        11: (10.02, 45.08),
        12: (10.15, 45.08),
        # Via Roma in Alfa as two connected ways: 101 far from the centre, 104 near it.
        101: (10.01, 45.01), 102: (10.02, 45.02), 103: (10.03, 45.03), 104: (10.049, 45.049),
        # Via Roma in Beta.
        111: (10.15, 45.05), 112: (10.16, 45.06),
        # Via Dante, unnamed road, footway.
        121: (10.07, 45.07), 122: (10.08, 45.08), 123: (10.06, 45.02), 124: (10.07, 45.02),
        # Piazza Grande in Beta drawn as two unconnected pieces 40 m apart.
        131: (10.150, 45.030), 132: (10.151, 45.030), 133: (10.1515, 45.0303),
        134: (10.1525, 45.0303),
        # A second, distant Via Dante in Alfa: a different street with the same name.
        141: (10.010, 45.090), 142: (10.015, 45.090),
    }
    tags = {
        10: {"place": "village", "name": "Alfa"},
        11: {"place": "hamlet", "name": "Frazione Ò"},
        12: {"place": "village", "name": "Bèta/Beta", "name:it": "Beta"},
    }
    with osmium.SimpleWriter(str(path), header=header) as writer:
        for node_id, location in sorted(nodes.items()):
            writer.add_node(mutable.Node(id=node_id, location=location,
                                         tags=tags.get(node_id, {})))
        ways = [
            (1, [1, 2, 3], {}), (2, [3, 4, 1], {}), (3, [2, 5, 6, 3, 2], {}),
            (4, [1, 5, 6, 4, 1], {}),
            (201, [101, 102, 103], {"highway": "residential", "name": "Via Roma"}),
            (202, [103, 104], {"highway": "residential", "name": "Via Roma"}),
            (203, [111, 112], {"highway": "tertiary", "name": "Via Roma - Romstraße",
                               "name:it": "Via Roma"}),
            (204, [121, 122], {"highway": "residential", "name": "Via Dante",
                               "alt_name": "Via D. Alighieri"}),
            (205, [123, 124], {"highway": "residential"}),
            (206, [123, 124], {"highway": "footway", "name": "Sentiero"}),
            (207, [131, 132], {"highway": "pedestrian", "name": "Piazza Grande"}),
            (208, [133, 134], {"highway": "pedestrian", "name": "Piazza Grande"}),
            (209, [141, 142], {"highway": "residential", "name": "Via Dante"}),
        ]
        for way_id, refs, way_tags in ways:
            writer.add_way(mutable.Way(id=way_id, nodes=refs, tags=way_tags))
        boundary = {"type": "boundary", "boundary": "administrative"}
        writer.add_relation(mutable.Relation(
            id=301, members=[("w", 1, "outer"), ("w", 2, "outer"), ("n", 10, "label")],
            tags={**boundary, "admin_level": "8", "name": "Alfa"},
        ))
        writer.add_relation(mutable.Relation(
            id=302, members=[("w", 3, "outer")],
            tags={**boundary, "admin_level": "8", "name": "Bèta/Beta", "name:it": "Beta"},
        ))
        writer.add_relation(mutable.Relation(
            id=303, members=[("w", 4, "outer")],
            tags={**boundary, "admin_level": "6", "name": "Provincia", "ref": "PR"},
        ))


def parse(path):
    rows = [line.rstrip("\n").split("\t") for line in path.read_text().splitlines()]
    return rows[0], {kind: [r[1:] for r in rows[1:] if r[0] == kind] for kind in "CLS"}


def test_index_merges_streets_by_comune_and_picks_start_near_centre(tmp_path):
    pbf = tmp_path / "italy.osm.pbf"
    write_pbf(pbf)
    output = tmp_path / "streets.tsv"
    counts = build(pbf, output, pbf_sha256="a" * 64)
    header, rows = parse(output)
    assert read_header(output) == {
        "schemaVersion": "1", "generatedAt": header[2],
        "observedAt": "2026-12-20T00:00:00Z", "pbfSha256": "a" * 64,
    }
    comuni = {row[1]: (int(row[0]), row[2]) for row in rows["C"]}
    assert comuni == {"Alfa": (comuni["Alfa"][0], "PR"), "Beta": (comuni["Beta"][0], "PR")}
    names = sorted((row[1], int(row[2])) for row in rows["S"])
    assert names == sorted([
        ("Via Roma", comuni["Alfa"][0]), ("Via Roma", comuni["Beta"][0]),
        ("Via Dante", comuni["Alfa"][0]), ("Via Dante", comuni["Alfa"][0]),
        ("Piazza Grande", comuni["Beta"][0]),
    ])
    streets = {(row[1], int(row[2])): row for row in rows["S"] if row[0] != "w209"}
    alfa_roma = streets["Via Roma", comuni["Alfa"][0]]
    assert alfa_roma[0] == "w201"
    assert (alfa_roma[3], alfa_roma[4]) == ("45.049000", "10.049000")
    assert streets["Via Dante", comuni["Alfa"][0]][5] == "Via D. Alighieri"
    assert streets["Via Roma", comuni["Beta"][0]][5] == "Via Roma - Romstraße"
    localities = {(row[1], row[2]): int(row[3]) for row in rows["L"]}
    assert localities == {
        ("Alfa", "village"): comuni["Alfa"][0],
        ("Frazione Ò", "hamlet"): comuni["Alfa"][0],
        ("Beta", "village"): comuni["Beta"][0],
    }
    assert counts == {"comuni": 2, "localities": 3, "streets": 5}


def test_normalize_is_case_accent_and_punctuation_insensitive():
    assert normalize("  Piazza  Sant'Àngelo ") == "piazza sant angelo"
    assert normalize("VIA DEL CORSO") == normalize("via del còrso")
