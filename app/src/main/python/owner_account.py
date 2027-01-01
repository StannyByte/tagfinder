"""Account-authorized inventory and owner-only enrollment, no account IDs exported.

The normal legacy login/inventory/detail sequence matches the public MIT
python-tile-ble cloud adapter. The authenticated subject/owner comparison is
from pytile's published login and detail schemas. Its role information is
unofficial, not a vendor-guaranteed permission API. No new shared or unverified
key is released to the app. The upstream modules remain unmodified.
"""
import asyncio
import base64
import json
import re
import ssl
import time
from tracker_device_info import extract_device_info
from uuid import UUID, uuid4

import aiohttp
import certifi
from tile_legacy_compat.cloud import API_URL, API_VERSION, APP_ID, APP_VERSION, USER_AGENT
from tile_legacy_compat.exceptions import TileCloudAuthenticationError, TileCloudError


TILE_ID_RE = re.compile(r"^[0-9a-fA-F]{16}$")
MAX_MEMBERS = 32
MAX_INVENTORY_BYTES = 256 * 1024


async def _origin_check(session, ctx, params):
    url = params.url
    if url.scheme != "https" or url.host != "production.tile-api.com" or url.port != 443 or url.user is not None or url.password is not None:
        raise TileCloudError("Unexpected Tile endpoint")


async def _deny_redirect(session, ctx, params):
    raise TileCloudError("Unexpected Tile redirect")


def _canonical_uuid(value):
    if not isinstance(value, str) or len(value) != 36:
        return None
    try:
        parsed = UUID(value)
    except (ValueError, AttributeError):
        return None
    return str(parsed) if parsed.int != 0 and str(parsed) == value.lower() else None


def _canonical_tile_id(value):
    return value.lower() if isinstance(value, str) and TILE_ID_RE.fullmatch(value) else None


def authenticated_subject(login):
    """Use only the just-authenticated session's published subject field."""
    if not isinstance(login, dict) or not isinstance(login.get("user"), dict):
        return None
    return _canonical_uuid(login["user"].get("user_uuid"))


def inventory_ids(states):
    """The current authenticated inventory is mandatory, not a caller's arbitrary ID."""
    if not isinstance(states, list) or len(states) > MAX_MEMBERS * 2:
        raise TileCloudError("Unexpected account inventory")
    result = []
    for state in states:
        ident = _canonical_tile_id(state.get("tile_id")) if isinstance(state, dict) else None
        if ident is not None:
            if ident in result:
                raise TileCloudError("Duplicate inventory tracker")
            result.append(ident)
            if len(result) > MAX_MEMBERS:
                raise TileCloudError("Account inventory too large")
    return result


def inventory_row(requested_id, members, subject, detail):
    """Classify selected membership evidence; never trust observation 'owned'.

    A differing owner UUID on an account member is a candidate shared item,
    not proof of a specific sharing entitlement. Missing/conflicting ownership
    evidence is unknown. Existing local grants are not altered by this read.
    """
    ident = _canonical_tile_id(requested_id)
    if (ident is None or ident not in members or not isinstance(detail, dict)
            or _canonical_tile_id(detail.get("tile_uuid")) != ident):
        return None
    if detail.get("tile_type") not in (None, "TILE"):
        return None
    title = detail.get("name")
    if not isinstance(title, str) or not title.strip():
        return None
    title = title.strip()[:100]
    owner = _canonical_uuid(detail.get("owner_user_uuid"))
    subject = _canonical_uuid(subject)
    explicit_owned = detail.get("owned")
    role = "unknown"
    if owner is not None and subject is not None:
        # A top-level legacy 'owned' flag is not independently documented as
        # role proof. If present and contradictory, fail closed; nested
        # last_tile_state.owned is observation metadata and not consulted.
        if owner == subject and ("owned" not in detail or explicit_owned is True):
            role = "owner"
        elif owner != subject and ("owned" not in detail or explicit_owned is False):
            role = "shared"
    row = {"id": ident, "title": title, "role": role}
    # Do not export a shared/unknown key even if the service provided it.
    if role == "owner":
        # Only the authenticated subject's own member detail may contribute
        # device information; no new read, relation data or credentials.
        device_info = extract_device_info(detail, int(time.time() * 1000), ident)
        if device_info is not None:
            row["deviceInfo"] = device_info
        key = detail.get("auth_key")
        if isinstance(key, str) and len(key) == 24:
            try:
                raw = base64.b64decode(key, validate=True)
            except (ValueError, TypeError):
                pass
            else:
                if len(raw) == 16 and base64.b64encode(raw).decode("ascii") == key:
                    row["authKey"] = key
    return row


async def _inventory(request, client, email, password):
    """Use only known read operations after the standard owner sign-in."""
    await request("put", f"clients/{client}", data={"app_id": APP_ID, "app_version": APP_VERSION, "locale": "en-GB"})
    subject = authenticated_subject(await request("post", f"clients/{client}/sessions",
                                                   data={"email": email, "password": password}))
    # No need to retain passwords or either account identity beyond this call.
    email = password = None
    ids = inventory_ids(await request("get", "tiles/tile_states"))
    members = frozenset(ids)
    limiter = asyncio.Semaphore(4)

    async def member(ident):
        async with limiter:
            detail = await request("get", f"tiles/{ident}", detail_read=True)
            return inventory_row(ident, members, subject, detail)

    # Bounded concurrency; never repeated login or unlimited endpoint fan-out.
    rows = await asyncio.gather(*(member(ident) for ident in ids))
    return [row for row in rows if row is not None]


async def _login(email, password):
    trace = aiohttp.TraceConfig()
    trace.on_request_start.append(_origin_check)
    trace.on_request_redirect.append(_deny_redirect)
    client = str(uuid4())
    headers = {"User-Agent": USER_AGENT, "tile_api_version": API_VERSION,
               "tile_app_id": APP_ID, "tile_app_version": APP_VERSION,
               "tile_client_uuid": client}
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=12, connect=6),
        connector=aiohttp.TCPConnector(ssl=ssl.create_default_context(cafile=certifi.where())),
        trust_env=False,
        trace_configs=[trace],
    ) as session:
        async def request(method, endpoint, detail_read=False, **kwargs):
            async with session.request(method, f"{API_URL}/{endpoint}", headers=headers,
                                       allow_redirects=False, **kwargs) as response:
                if response.status in (401, 419) or (response.status == 403 and not detail_read):
                    raise TileCloudAuthenticationError("Tile sign-in rejected or expired")
                if detail_read and response.status in (403, 404, 412):
                    # Provider denied or does not expose this particular detail.
                    # Never guess a role, reuse a revoked grant or try elsewhere.
                    return None
                if response.status not in (200, 201):
                    raise TileCloudError("Account service unavailable")
                body = bytearray()
                async for chunk in response.content.iter_chunked(16_384):
                    if len(body) + len(chunk) > MAX_INVENTORY_BYTES:
                        raise TileCloudError("Unexpected account response size")
                    body.extend(chunk)
                decoded = json.loads(body)
                if not isinstance(decoded, dict) or "result" not in decoded:
                    raise TileCloudError("Unexpected account response")
                result_code = decoded.get("result_code")
                if type(result_code) is not int or result_code != 0:
                    raise TileCloudError("Account service rejected request")
                return decoded["result"]
        # Cap the entire multi-request exchange, not merely each HTTP call.
        return await asyncio.wait_for(_inventory(request, client, email, password), timeout=35)


def discover_owner_tiles(email, password):
    """Only returns names, scoped tracker IDs, role, and proven-owner grants."""
    try:
        rows = asyncio.run(_login(email, password))
        return json.dumps({"status": "ok", "collars": rows})
    except TileCloudAuthenticationError:
        return '{"status":"invalid_auth"}'
    except Exception:
        return '{"status":"unavailable"}'
