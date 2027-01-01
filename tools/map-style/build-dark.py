#!/usr/bin/env python3
"""Deterministic Aurora dark cartography based on audited OpenFreeMap Bright.

No network; this transforms paint only. The source style snapshot is pinned,
not a new provider or an arbitrary remote style. See README.md and licences.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[2]
SOURCE = Path(__file__).with_name("openfreemap-bright-2027-01-01.json")
OUTPUT = ROOT / "app/src/main/assets/tagfinder-dark-style.json"
SHA256 = "eae9c78988bb3a4697c8b23a71064b85a75d1ea6f058f98164836406f739f672"
HOST = "tiles.openfreemap.org"

# Slate land and distinct blue water/green park; roads retain actual cartographic
# classes. Text brighter than roads, with a charcoal halo to ensure legibility.
BACKGROUND = "#232B36"
WATER = "#173D56"
WATER_EDGE = "#457C9E"
PARK = "#29483F"
WOOD = "#385648"
BUILDING = "#3E4857"
OUTLINE = "#526071"
ROAD_MINOR = "#7E8B9B"
ROAD_MAJOR = "#ABB5C0"
MOTORWAY = "#CEB991"
ROAD_CASING = "#404B5C"
MOTORWAY_CASING = "#776B57"
PATH = "#81998E"
RAIL = "#718195"
TEXT = "#DCE3ED"
TEXT_MUTED = "#B7C4D4"
WATER_TEXT = "#9AC7E5"
HALO = "#232B36"

FILL = {
    "landcover-glacier": "#718391",
    "landcover-ice-shelf": "#718391",
    "landcover-sand": "#4D4940",
    "landuse-residential": "#35404D",
    "landuse-suburb": "#35404D",
    "landuse-commercial": "#403B49",
    "landuse-industrial": "#43404B",
    "landuse-cemetery": PARK,
    "landuse-hospital": "#503E48",
    "landuse-school": "#39465C",
    "landuse-railway": "#38414F",
    "park": PARK,
    "landcover-wood": WOOD,
    "landcover-grass": PARK,
    "landcover-grass-park": PARK,
    "water": WATER,
    "water-intermittent": WATER,
    "building": BUILDING,
    "building-top": BUILDING,
    "aeroway-area": "#465261",
    "road_area_pier": BACKGROUND,
    "highway-area": ROAD_CASING,
}

CSS_COLOR = re.compile(r"^(?:#[0-9a-fA-F]{3,8}|(?:rgb|rgba|hsl|hsla)\(.*\))$")
CSS_ALPHA = re.compile(r"^(?:rgba|hsla)\(.*?,\s*([0-9.]+)\s*\)$")


def checked_source() -> dict:
    raw = SOURCE.read_bytes()
    if hashlib.sha256(raw).hexdigest() != SHA256:
        raise ValueError("Pinned Bright source changed; re-audit layers/resources/license")
    source = json.loads(raw)
    assert source["version"] == 8 and len(source["layers"]) == 119
    assert set(source["sources"]) == {"ne2_shaded", "openmaptiles"}
    return source


def recolor(value, target: str):
    """Preserve expression tree, numeric stops and original CSS alpha."""
    if isinstance(value, list):
        return [recolor(v, target) for v in value]
    if not isinstance(value, str) or not CSS_COLOR.fullmatch(value):
        return value
    alpha = CSS_ALPHA.fullmatch(value)
    if alpha:
        r, g, b = (int(target[i:i+2], 16) for i in (1, 3, 5))
        return f"rgba({r},{g},{b},{alpha.group(1)})"
    if value.startswith("#") and len(value) in (5, 9):
        return target + (value[-1]*2 if len(value)==5 else value[-2:])
    return target


def color(paint: dict, key: str, target: str):
    paint[key] = recolor(paint[key], target) if key in paint else target


def line_color(layer: dict) -> str:
    name = layer["id"]
    source_layer = layer["source-layer"]
    if source_layer == "waterway" or name == "ferry":
        return WATER_EDGE
    if source_layer == "boundary":
        return "#778496"
    if source_layer == "aeroway":
        return ROAD_CASING if "casing" in name else ROAD_MAJOR
    assert source_layer == "transportation", f"Unreviewed line class {name}"
    if name == "road_pier":
        return BACKGROUND
    if "railway" in name or "cablecar" in name:
        return RAIL
    if "path" in name:
        return BACKGROUND if "casing" in name else PATH
    if "casing" in name:
        return MOTORWAY_CASING if "motorway" in name else ROAD_CASING
    if "motorway" in name:
        return MOTORWAY
    if "minor" in name or "service" in name:
        return ROAD_MINOR
    return ROAD_MAJOR


def transform(source: dict) -> dict:
    # JSON deep copy so assertions can compare exact immutable original tree.
    result = json.loads(json.dumps(source))
    for layer in result["layers"]:
        kind = layer["type"]
        name = layer["id"]
        if kind == "background":
            color(layer.setdefault("paint", {}), "background-color", BACKGROUND)
        elif kind == "fill":
            paint = layer.setdefault("paint", {})
            color(paint, "fill-color", FILL[name])
            if "fill-outline-color" in paint:
                color(paint, "fill-outline-color", OUTLINE if "building" in name else FILL[name])
        elif kind == "line":
            color(layer.setdefault("paint", {}), "line-color", line_color(layer))
        elif kind == "symbol":
            paint = layer.get("paint", {})
            # Preserve road-shield icons/black text on their existing sprites,
            # and icon-only one-way arrows. All actual freestanding text in
            # Bright already declares text-color and receives a readable tint.
            if "text-color" in paint:
                tint = WATER_TEXT if name.startswith("water") else (
                    TEXT_MUTED if name.startswith("poi") or name == "highway-name-path" else TEXT)
                color(paint, "text-color", tint)
                color(paint, "text-halo-color", HALO)
                # Explicit small dark halo for roads where the original
                # omitted halo colour; do not blow up label geometry.
                if "text-halo-width" not in paint:
                    paint["text-halo-width"] = 1
        else:
            raise ValueError(f"Unreviewed style layer type {kind}")
    return result


def validate_origins(style: dict):
    # The style snapshot contains no other hosts, file URLs, tile/label query
    # parameters, or credentials. Check every URL string (including nested).
    def walk(value):
        if isinstance(value, dict):
            for x in value.values():
                walk(x)
        elif isinstance(value, list):
            for x in value:
                walk(x)
        elif isinstance(value, str) and "://" in value:
            u = urlsplit(value)
            if u.scheme != "https" or u.hostname != HOST or u.port not in (None, 443) or u.username or u.password or u.query or u.fragment:
                raise ValueError("Unreviewed style resource origin")
    # Attribution deliberately remains the unchanged exact upstream string.
    walk({k: v for k, v in style.items() if k != "sources"})
    for source in style["sources"].values():
        walk({k: v for k, v in source.items() if k != "attribution"})


def validate(original: dict, generated: dict):
    assert {k: v for k, v in original.items() if k != "layers"} == {
        k: v for k, v in generated.items() if k != "layers"}
    assert len(original["layers"]) == len(generated["layers"]) == 119
    for old, new in zip(original["layers"], generated["layers"]):
        assert {k: v for k, v in old.items() if k != "paint"} == {
            k: v for k, v in new.items() if k != "paint"}
        # Every non-colour paint property except explicitly added halo width
        # retains exact value, including opacity, zoom, widths, dashes.
        nonpalette = lambda p: {k:v for k,v in p.items()
                                if not k.endswith("-color") and k!="text-halo-width"}
        assert nonpalette(old.get("paint", {})) == nonpalette(new.get("paint", {}))
        if "text-halo-width" in old.get("paint", {}):
            assert old["paint"]["text-halo-width"] == new["paint"]["text-halo-width"]
    validate_origins(generated)


def luminance(rgb: str) -> float:
    v = [int(rgb[i:i+2],16)/255 for i in (1,3,5)]
    v = [n/12.92 if n<=0.04045 else ((n+0.055)/1.055)**2.4 for n in v]
    return sum(x*w for x,w in zip(v,(.2126,.7152,.0722)))


def contrast(a: str,b: str) -> float:
    la,lb = sorted([luminance(a),luminance(b)])
    return (lb+.05)/(la+.05)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--check", action="store_true", help="Verify generated asset without rewriting")
    args = p.parse_args()
    source = checked_source()
    dark = transform(source)
    validate(source,dark)
    rendered = (json.dumps(dark,separators=(",",":"),ensure_ascii=False)+"\n").encode()
    if args.check:
        assert OUTPUT.read_bytes() == rendered, "Dark style differs from audited deterministic source"
    else:
        OUTPUT.write_bytes(rendered)
    for foreground in (TEXT,TEXT_MUTED,WATER_TEXT):
        assert min(contrast(foreground,bg) for bg in (BACKGROUND,PARK,WATER,BUILDING)) >= 4.5
    print(f"119-layer dark style verified; {len(rendered)} bytes; road contrast {contrast(ROAD_MINOR,BACKGROUND):.2f}:1; text {contrast(TEXT,BACKGROUND):.2f}:1")


if __name__ == "__main__":
    main()
