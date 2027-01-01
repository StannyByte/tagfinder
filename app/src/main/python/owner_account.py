"""Adapter for upstream tile-ble's unchanged, unofficial owner-account API.

No HA dependency, no logging, no stored credentials or session cookies.
Only the normal account login path is used and only the owner's tracker grants.
Source modules are byte-identical to the matching published MIT wheel.
"""
import asyncio
import base64
import json
import re
import ssl

import aiohttp
import certifi
from tile_legacy_compat.cloud import async_get_tiles
from tile_legacy_compat.exceptions import TileCloudAuthenticationError, TileCloudError


async def _origin_check(session, ctx, params):
    url = params.url
    if url.scheme != "https" or url.host != "production.tile-api.com" or url.port != 443 or url.user is not None or url.password is not None:
        raise TileCloudError("Unexpected Tile endpoint")


async def _deny_redirect(session, ctx, params):
    raise TileCloudError("Unexpected Tile redirect")


async def _login(email, password):
    trace = aiohttp.TraceConfig()
    trace.on_request_start.append(_origin_check)
    trace.on_request_redirect.append(_deny_redirect)
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=25, connect=8),
        connector=aiohttp.TCPConnector(ssl=ssl.create_default_context(cafile=certifi.where())),
        trust_env=False,
        trace_configs=[trace],
    ) as session:
        tiles = await async_get_tiles(session, email, password)
        records = []
        for tile in tiles:
            if not tile.auth_key or not re.fullmatch(r"[0-9a-f]{16}", tile.tile_id, re.I):
                continue
            try:
                raw = base64.b64decode(tile.auth_key, validate=True)
            except (ValueError, TypeError):
                continue
            if len(raw) != 16:
                continue
            title = str(tile.name).strip()[:100]
            if not title:
                continue
            records.append(dict(id=tile.tile_id.lower(), title=title, authKey=tile.auth_key))
        return records


def discover_owner_tiles(email, password):
    """Return a private in-memory JSON value, never print credentials or results."""
    try:
        rows = asyncio.run(_login(email, password))
        return json.dumps({"status": "ok", "collars": rows})
    except TileCloudAuthenticationError:
        return '{"status":"invalid_auth"}'
    except (TileCloudError, TimeoutError, aiohttp.ClientError):
        return '{"status":"unavailable"}'
    except Exception:
        # Do not forward upstream exceptions or response bodies to Android logs.
        return '{"status":"unavailable"}'
