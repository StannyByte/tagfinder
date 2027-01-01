# Audited Tag Finder dark map palette

The previous dark endpoint rendered correctly but looked broken due to its
intrinsic low contrast. Actual downloaded legacy style: 47 layers, blackish
background rgb(12,12,12), road body #181818, water/path rgb(27,27,29),
minor road labels rgb(80,78,78); actual Android map screenshot verified this
near-black appearance. OpenFreeMap's style maintainer explains the older Dark
and Fiord styles largely follow abandoned upstream styles, unlike carefully
updated Bright, Liberty and Positron:
https://github.com/hyperknot/openfreemap-styles/issues/16
https://github.com/hyperknot/openfreemap-styles

**Fix:** built-in style derived solely from the same richer Bright cartography
that already works in Light mode (119 layers). Slate land; distinct dark blue
water, muted green parks, dark building footprints, brighter grey road hierarchy,
warm motorways, high contrast labels with charcoal halo. This is a new palette,
not copied proprietary map design. Bright's original layer IDs, filters,
widths, opacity, zoom expressions, source schema and resource URLs are preserved.
Only map paint colors (and explicit label halo when absent) are adapted.
No tiles, owner data or coordinates are bundled. Light stays on the existing
live Bright URL. Same provider/attribution and separate opt-in, existing HTTPS
host allowlist and no cache/credentials/telemetry policy unchanged. Local style
requires network for the provider's viewport resources and is not an offline map.

## Provenance

Source snapshot: [OpenFreeMap Bright](https://tiles.openfreemap.org/styles/bright),
retrieved 2027-01-01 as HTTP 200 application/json, 48,762 bytes.
SHA256=eae9c78988bb3a4697c8b23a71064b85a75d1ea6f058f98164836406f739f672.
This is an exact byte-pinned runtime provider snapshot rather than an inferred
Git version; it has MapLibre style version 8, no published version string.
Resources exactly the verified HTTPS OpenFreeMap host: planet vector metadata,
natural_earth/ne2sr raster source (original style has no raster layer),
sprites/ofm_f384/ofm and fonts/{fontstack}/{range}.pbf. No provider login,
alternate host, userinfo, query string, redirect, owner coordinates or other
unrelated network target. Source schema and attribution strings unchanged.
Live TileJSON metadata checked at retrieval: 3.0.0, 16 vector layers;
its tile template was https://tiles.openfreemap.org/planet/20261227_080001_pt/{z}/{x}/{y}.pbf
(the provider updates this versioned tile path, while the pinned local style
continues to request the same host's planet metadata). Runtime HTTPS allowlist
still validates each actual request.

License: OpenFreeMap styles MIT; Bright's OSM Bright upstream code BSD 3-Clause
and design CC BY 4.0, allowing the adaptation with attribution. Full license
notices and modified-design credit in app's THIRD_PARTY_LICENSES.txt; existing
map attribution OpenFreeMap, © OpenMapTiles and © OpenStreetMap contributors
remains visible.
https://github.com/hyperknot/openfreemap-styles/blob/main/LICENSE.md
https://github.com/openmaptiles/osm-bright-gl-style/blob/master/LICENSE.md

## Reproduce (no network or dependencies)

    python3 tools/map-style/build-dark.py
    python3 tools/map-style/build-dark.py --check

The generator verifies the source SHA exactly, and refuses unreviewed layers,
schema/filter/geometry changes, non-palette paint changes, unknown resource
origins and low label contrast. The old upstream dark style has minor road
contrast ~1.10:1 against its background; new base minor road contrast ~4.12:1,
plain label contrast ~11.05:1 against land (not a full rendered accessibility
conformance claim). All chosen freestanding label colors exceed 4.5:1 against
the principal dark land, park, water and building palette. Road shields remain
their original sprites/text combinations.

MapLibre Android documents bundled assets as a supported style URI:
https://maplibre.org/maplibre-native/android/api/-map-libre%20-native%20-android/org.maplibre.android.maps/-style/-builder/from-uri.html
No SDK/dependency change; no build or actual render claim until Android17
synthetic city test.

## QA gate

Fresh exact APK, public-city demo at the same viewport in Light and Dark; actual
fully rendered map screenshot in each, road/water/park/building separation,
labels/attribution legible, two local marker/accuracy overlays. Toggle theme
while Map visible and ensure no leaked/duplicate requests or stale old style,
then select/pan marker, leave, revoke and verify cached report fallback offline.
No private owner coordinates or actual account needed. Keep Light unchanged.
