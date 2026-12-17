"""Extract fuel and enforcement evidence from one Geofabrik OSM snapshot."""

from collections.abc import Iterable
from datetime import datetime
from pathlib import Path

import osmium
from osmium.osm import NODE, RELATION, WAY

from compass.fuels import OSM_FUEL_TAGS

KINDS = {"n": "node", "w": "way", "r": "relation"}


def _element(obj, kind: str) -> dict:
    item = {"type": kind, "id": obj.id, "tags": dict(obj.tags)}
    if kind == "node" and obj.location.valid():
        item.update(lat=obj.location.lat, lon=obj.location.lon)
    elif kind == "way":
        item["nodes"] = [node.ref for node in obj.nodes]
    elif kind == "relation":
        item["members"] = [
            {"type": KINDS[member.type], "ref": member.ref, "role": member.role}
            for member in obj.members
        ]
    return item


def _is_fuel(obj) -> bool:
    return obj.tags.get("amenity") == "fuel" and any(
        obj.tags.get(key) == value for key, value in OSM_FUEL_TAGS
    )


def _members(relations: Iterable[dict], kind: str) -> set[int]:
    return {
        member["ref"] for relation in relations for member in relation["members"]
        if member["type"] == kind
    }


def _relation_children(path: Path, relations: dict[int, dict]) -> dict[int, dict]:
    pending = _members(relations.values(), "relation") - relations.keys()
    while pending:
        children = osmium.FileProcessor(path, RELATION).with_filter(osmium.filter.IdFilter(pending))
        loaded = {item.id: _element(item, "relation") for item in children}
        relations.update(loaded)
        # Missing members at the extract boundary remain unresolved.
        pending = _members(loaded.values(), "relation") - relations.keys() - pending
    return relations


def _center(
    element: dict, nodes: dict[int, dict], ways: dict[int, dict],
    relations: dict[int, dict], visiting: frozenset[int] = frozenset(),
) -> list[tuple[float, float]]:
    if element["type"] == "node":
        return [(element["lat"], element["lon"])] if "lat" in element else []
    if element["type"] == "way":
        return [point for ref in element["nodes"]
                for point in _center(nodes.get(ref, {"type": "node"}), nodes, ways, relations)]
    relation_id = element["id"]
    if relation_id in visiting:
        return []
    objects = {"node": nodes, "way": ways, "relation": relations}
    return [
        point for member in element["members"]
        if (child := objects[member["type"]].get(member["ref"])) is not None
        for point in _center(child, nodes, ways, relations, visiting | {relation_id})
    ]


def extract(path: Path) -> tuple[dict, dict]:
    with osmium.io.Reader(path) as reader:
        observed_at = reader.header().get("osmosis_replication_timestamp")
    if not observed_at or datetime.fromisoformat(observed_at).utcoffset() is None:
        raise ValueError("PBF has no valid replication timestamp")

    nodes = {}
    fuel = []
    controls = []
    control_relations = {}
    fuel_relations = {}
    for obj in osmium.FileProcessor(path, NODE).with_filter(
        osmium.filter.TagFilter(*OSM_FUEL_TAGS, ("highway", "speed_camera"))
    ):
        node = _element(obj, "node")
        if _is_fuel(obj):
            fuel.append(node)
        if obj.tags.get("highway") == "speed_camera":
            controls.append(node)
            nodes[obj.id] = node
    for obj in osmium.FileProcessor(path, RELATION).with_filter(
        osmium.filter.TagFilter(*OSM_FUEL_TAGS, ("type", "enforcement"))
    ):
        if _is_fuel(obj):
            fuel_relations[obj.id] = _element(obj, "relation")
        if obj.tags.get("type") == "enforcement" and obj.tags.get("enforcement") in {
            "maxspeed", "average_speed",
        }:
            control_relations[obj.id] = _element(obj, "relation")

    # Preserve complete relation members and all incident highway ways at control anchors.
    roots = {**fuel_relations, **control_relations}
    relations = _relation_children(path, dict(roots))
    relation_ways = _members(relations.values(), "way")
    anchors = set(nodes) | _members(control_relations.values(), "node")
    needed_nodes = _members(relations.values(), "node")
    ways = {}
    control_ways = {}
    for obj in osmium.FileProcessor(path, WAY):
        is_fuel = _is_fuel(obj)
        incident = bool(obj.tags.get("highway")) and any(
            node.ref in anchors for node in obj.nodes
        )
        if is_fuel or obj.id in relation_ways or incident:
            way = _element(obj, "way")
            ways[obj.id] = way
            needed_nodes.update(way["nodes"])
            if is_fuel:
                fuel.append(way)
            if incident or obj.id in relation_ways:
                control_ways[obj.id] = way
    for obj in osmium.FileProcessor(path, NODE).with_filter(
        osmium.filter.IdFilter(needed_nodes - nodes.keys())
    ):
        nodes[obj.id] = _element(obj, "node")

    fuel.extend(fuel_relations.values())
    for item in fuel:
        if item["type"] != "node":
            points = _center(item, nodes, ways, relations)
            if points:
                lat, lon = zip(*points, strict=True)
                item["center"] = {"lat": (min(lat) + max(lat)) / 2,
                                  "lon": (min(lon) + max(lon)) / 2}

    control_node_ids = anchors | _members(relations.values(), "node")
    for way in control_ways.values():
        control_node_ids.update(way["nodes"])
    control_elements = [
        *[nodes[ref] for ref in sorted(control_node_ids) if ref in nodes],
        *control_ways.values(), *relations.values(),
    ]
    # A boundary relation can legitimately have unresolved members; pass them to quarantine.
    if not fuel or not (controls or control_relations):
        raise ValueError("Incomplete OSM extraction: fuel or enforcement inventory is empty")
    return ({"observed_at": observed_at, "elements": fuel},
            {"elements": control_elements})
