"""Bounded account-reported product info: called only for verified owners.

Schema evidence: pytile/tile.py and its tile_details_response.json fixture.
Retail model names are accepted literally, not inferred from internal codenames.
No tracker, account, serial, address, auth key, image URL or location returned.
"""
import re

MIN_DATE_MS = 1_357_084_800_000  # 2013-01-01, before tracked battery replacements
MODELS = {"MATE", "PRO", "SLIM", "STICKER", "TILE_MATE", "TILE_PRO",
          "TILE_SLIM", "TILE_STICKER"}
FAMILIES = {"KEYS", "WALLET", "BAG", "LUGGAGE", "PURSE", "OTHER", "PET"}
VERSION = re.compile(r"\d{1,4}(?:\.\d{1,4}){1,3}", re.ASCII)


def _model(value):
    if not isinstance(value, str) or len(value) > 24:
        return None
    candidate = value.upper().replace(" ", "_")
    if candidate not in MODELS:
        return None
    return "Tile " + candidate.removeprefix("TILE_").title()


def _family(value):
    return value.title() if isinstance(value, str) and value in FAMILIES else None


def _version(value):
    return value if isinstance(value, str) and VERSION.fullmatch(value) else None


def _date(value, fetched_at, allow_string=False):
    if allow_string and isinstance(value, str) and re.fullmatch(r"\d{13}", value, re.ASCII):
        value = int(value)
    return value if type(value) is int and MIN_DATE_MS <= value <= fetched_at else None


def _bool(value):
    return value if type(value) is bool else None


def extract_device_info(detail, fetched_at, tracker_id):
    if not isinstance(detail, dict) or type(fetched_at) is not int or fetched_at < MIN_DATE_MS:
        return None
    row = {"fetchedAt": fetched_at}
    metadata = detail.get("metadata")
    state = detail.get("last_tile_state")
    nested_id = state.get("tile_uuid") if isinstance(state, dict) else None
    state = state if isinstance(nested_id, str) and nested_id.lower() == tracker_id else {}
    # Missing observation is unknown, not lost. Conflicting provider flags
    # must not be guessed or used to determine physical tracking/eligibility.
    root_lost = _bool(detail.get("is_lost"))
    state_lost = _bool(state.get("is_lost"))
    lost = root_lost if state_lost is None else state_lost if root_lost is None or root_lost == state_lost else None
    visible = _bool(detail.get("visible"))
    fields = {
        "model": _model(detail.get("product")),
        "family": _family(detail.get("archetype")),
        "hardware": _version(detail.get("hw_version")),
        "firmware": _version(detail.get("firmware_version")),
        "batteryReplacedAt": _date(metadata.get("battery_replaced_at"), fetched_at, True)
            if isinstance(metadata, dict) else None,
        "lost": lost,
        "lostAt": _date(state.get("lost_timestamp"), fetched_at) if lost is True else None,
        "hidden": not visible if visible is not None else None,
        "inactive": _bool(detail.get("is_dead")),
    }
    row.update({key: val for key, val in fields.items() if val is not None})
    return row if len(row) > 1 else None
