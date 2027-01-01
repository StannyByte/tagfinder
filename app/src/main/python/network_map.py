"""Read-only, user-triggered Tile Network report and selected history adapter.

Uses the published, unchanged owner login request sequence from tile_legacy_compat.
Map retrieval intersects locally enrolled IDs with the authenticated owner
account inventory on every explicit refresh, then fetches details for that intersection only.
History is a separate explicit bounded read of one enrolled account member.
No password retention, reporter identity, background polling, or raw logging.
"""
import asyncio
import hashlib
import json
import math
import re
import ssl
import time
from datetime import timezone
from email.utils import parsedate_to_datetime
from http.cookies import CookieError, SimpleCookie
from uuid import UUID, uuid4

import aiohttp
import certifi
from yarl import URL
from owner_account import _origin_check, _deny_redirect, authenticated_subject, _canonical_uuid
from tracker_device_info import extract_device_info
from tile_legacy_compat.cloud import API_URL, API_VERSION, APP_ID, APP_VERSION, USER_AGENT
from tile_legacy_compat.exceptions import TileCloudError

ID_RE = re.compile(r"^[0-9a-f]{16}$")
MAX_TIMESTAMP_MS = (1 << 63) - 1  # JSON/Kotlin signed Long interoperability, not a session TTL
MAX_RESPONSE_BYTES = 256 * 1024
MAX_HISTORY_RANGE_MS = 30 * 24 * 60 * 60 * 1000
HISTORY_CLOCK_TOLERANCE_MS = 60_000
MAX_HISTORY_RAW_ROWS = 2048
MAX_HISTORY_POINTS = 128


class AuthExpired(Exception):
    pass


class HistoryNotAvailable(Exception):
    """Specific provider rejection of the selected history read, not a guessed entitlement."""
    pass


def _now():
    return int(time.time() * 1000)


def validate_ids(values):
    if not isinstance(values, list) or not 1 <= len(values) <= 16 or len(set(values)) != len(values):
        raise ValueError("Invalid enrolled set")
    if any(not isinstance(value, str) or not ID_RE.fullmatch(value) for value in values):
        raise ValueError("Invalid enrolled identity")
    return values


def _finite_number(n):
    return type(n) in (float, int) and math.isfinite(n)


def _canonical_id(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-fA-F]{16}", value):
        return None
    return value.lower()


def enrolled_members(ids, states):
    """Scope detail requests to the intersection of the current local grants
    and the freshly authenticated account inventory. Non-enrolled IDs are
    ignored, not fetched, returned, logged or retained.
    """
    requested = set(validate_ids(ids))
    if not isinstance(states, list):
        return frozenset()
    matches = set()
    for row in states:
        if isinstance(row, dict):
            ident = _canonical_id(row.get("tile_id"))
            if ident in requested:
                matches.add(ident)
    return frozenset(matches)


def _owned_detail(owned_id, result, members):
    if not ID_RE.fullmatch(owned_id) or owned_id not in members or not isinstance(result, dict):
        return False
    # Account membership was established from GET tiles/tile_states under
    # this very session, and only a currently enrolled ID is requested.
    if _canonical_id(result.get("tile_uuid")) != owned_id or ("owned" in result and result["owned"] is not True):
        return False
    state = result.get("last_tile_state")
    if isinstance(state, dict):
        # Valid published pytile examples and the owner's real response have
        # last_tile_state.owned == false. This is observation metadata, not
        # proof of account membership. Never use it for authorisation.
        if _canonical_id(state.get("tile_uuid")) != owned_id:
            return False
    return True


def owner_subject_digest(subject, client):
    """Session-scoped, non-reversible identity comparison; never return UUID."""
    subject = _canonical_uuid(subject)
    if subject is None:
        return None
    try:
        if str(UUID(client)) != client:
            return None
    except (ValueError, TypeError, AttributeError):
        return None
    return hashlib.sha256((client + ":" + subject).encode("ascii")).hexdigest()


def parse_device_info(owned_id, result, now, members, client, subject_digest):
    if not _owned_detail(owned_id, result, members) or result.get("tile_type") not in (None, "TILE"):
        return None
    owner = owner_subject_digest(result.get("owner_user_uuid"), client)
    if subject_digest is None or owner is None or subject_digest != owner:
        return None
    info = extract_device_info(result, now, owned_id)
    return {"id": owned_id, "deviceInfo": info} if info is not None else None


def parse_battery(owned_id, result, now, members):
    """Existing account-reported coarse battery status. No percentage inference.
    fetchedAt denotes retrieval, not a proven physical measurement timestamp.
    """
    if not _owned_detail(owned_id, result, members):
        return None
    status = result.get("battery_status")
    if status not in ("NONE", "LEVEL2", "LEVEL1"):
        return None
    return {"id": owned_id, "reportedStatus": status, "fetchedAt": now}


def parse_report(owned_id, result, now, members):
    """Returns sanitised data only; no key, reporter identity, or unrelated fields."""
    if not _owned_detail(owned_id, result, members):
        return None
    state = result.get("last_tile_state")
    if not isinstance(state, dict):
        return None
    lat, lon, accuracy, ts = (state.get(k) for k in ("latitude", "longitude", "h_accuracy", "timestamp"))
    if not (_finite_number(lat) and -90 <= lat <= 90 and _finite_number(lon) and -180 <= lon <= 180):
        return None
    if type(ts) is not int or not 0 < ts <= now + 60_000:
        return None
    if accuracy is not None and (not _finite_number(accuracy) or accuracy <= 0):
        accuracy = None
    return {"id": owned_id, "latitude": lat, "longitude": lon,
            "accuracyMetres": accuracy, "reportedAt": ts, "fetchedAt": now}


def parse_session(saved, now):
    if not isinstance(saved, dict):
        return None
    try:
        client = saved["clientUuid"]
        if not isinstance(client, str) or str(UUID(client)) != client:
            return None
        expires = saved["expiresAt"]
        cookie = saved["cookie"]
        if type(expires) is not int or not now < expires <= MAX_TIMESTAMP_MS:
            return None
        if not isinstance(cookie, str) or not 1 <= len(cookie) <= 8192 or any(ord(c) < 32 or ord(c) == 127 for c in cookie):
            return None
        parsed = SimpleCookie()
        parsed.load(cookie)
        if not parsed:
            return None
        result = {"clientUuid": client, "expiresAt": expires, "cookie": cookie}
        digest = saved.get("ownerSubjectDigest")
        if isinstance(digest, str) and re.fullmatch(r"[a-f0-9]{64}", digest):
            result["ownerSubjectDigest"] = digest
        return result
    except (CookieError, ValueError, TypeError, KeyError):
        return None


def capture_session(client, expiry, jar, scoped_ids, request_started, now, extra_endpoints=(), owner_digest=None):
    """Persist only the same server cookies for membership and owned details.

    The login result supplies a provider expiry (epoch milliseconds). Never
    extend it, invent a lifetime, or discard an earlier HTTP-cookie expiry.
    For relative Max-Age, the current fetch start is a conservative lower bound
    on the receipt time. Previously restored cookies have already been bounded
    by their original effective expiry in the saved envelope.
    """
    if type(expiry) is not int or not now < expiry <= MAX_TIMESTAMP_MS:
        return None
    try:
        endpoints = ["tiles/tile_states"] + [f"tiles/{owned_id}" for owned_id in scoped_ids] + list(extra_endpoints)
        filtered = [jar.filter_cookies(URL(f"{API_URL}/{endpoint}")) for endpoint in endpoints]
        headers = {cookies.output(header="", sep=";").strip() for cookies in filtered}
        if len(headers) != 1 or not filtered[0]:
            return None
        selected = {(cookie.key, cookie.value) for cookie in filtered[0].values()}
        matched = set()
        for cookie in jar:
            identity = (cookie.key, cookie.value)
            if identity not in selected:
                continue
            matched.add(identity)
            if cookie["max-age"]:
                expiry = min(expiry, request_started + int(cookie["max-age"]) * 1000)
            elif cookie["expires"]:
                date = parsedate_to_datetime(cookie["expires"])
                if date.tzinfo is None:
                    date = date.replace(tzinfo=timezone.utc)
                expiry = min(expiry, int(date.timestamp() * 1000))
        if matched != selected:
            return None
        return parse_session({"clientUuid": client, "expiresAt": expiry,
                              "cookie": next(iter(headers)), "ownerSubjectDigest": owner_digest}, now)
    except (CookieError, ValueError, TypeError, OverflowError, OSError, AttributeError):
        # Unknown cookie metadata is not a reason to extend a provider session.
        return None


def validate_history_range(start_ms, end_ms, now):
    # Explicit current window up to 30 days: the published pytile history read
    # accepts arbitrary start_ts/end_ts milliseconds (its own example spans a
    # month), and the official app advertises up to 30 days for entitled plans.
    # No pagination, chunking or conversion of unverified seconds/dates.
    # Validate before network access.
    if type(start_ms) is not int or type(end_ms) is not int:
        raise ValueError("Invalid history range")
    if not (0 < start_ms < end_ms <= MAX_TIMESTAMP_MS
            and end_ms - start_ms <= MAX_HISTORY_RANGE_MS
            and abs(end_ms - now) <= HISTORY_CLOCK_TOLERANCE_MS
            and start_ms >= now - MAX_HISTORY_RANGE_MS - HISTORY_CLOCK_TOLERANCE_MS):
        raise ValueError("Invalid history range")
    return start_ms, end_ms


def parse_history(owned_id, result, members, start_ms, end_ms):
    """Authorised selected item only, without invented accuracy or reporter data.

    Reject an unexpected identity for the entire response; never allow points
    from another account/member to be silently mixed with the selected item.
    Drop malformed/out-of-range observations, including seconds and booleans.
    Returns rows, whether the local point cap truncated them, the total number
    of distinct valid provider points, and the provider's completion hint
    (True for Y, False for N, None when unknown).
    """
    if owned_id not in members or not isinstance(result, dict):
        raise TileCloudError("History unavailable")
    complete = result.get("complete_history")
    raw = result.get("location_updates")
    if not isinstance(complete, str) or not isinstance(raw, list) or len(raw) > MAX_HISTORY_RAW_ROWS:
        raise TileCloudError("Unexpected history result")
    provider_complete = True if complete == "Y" else False if complete == "N" else None
    points = set()
    for row in raw:
        if not isinstance(row, dict) or _canonical_id(row.get("tile_uuid")) != owned_id:
            raise TileCloudError("History ownership mismatch")
        at, lat, lon = row.get("location_timestamp"), row.get("latitude"), row.get("longitude")
        if type(at) is not int or not start_ms <= at <= end_ms:
            continue
        if not (_finite_number(lat) and -90 <= lat <= 90 and _finite_number(lon) and -180 <= lon <= 180):
            continue
        points.add((at, float(lat), float(lon)))
    if raw and not points:
        raise TileCloudError("No valid history observations")
    # Stable descending timestamp; deterministic ties; exact duplicate points
    # removed, with neither interpolation nor sequence/precision speculation.
    ordered = sorted(points, reverse=True)
    total = len(ordered)
    return ([{"id": owned_id, "latitude": lat, "longitude": lon, "reportedAt": at}
             for at, lat, lon in ordered[:MAX_HISTORY_POINTS]],
            total > MAX_HISTORY_POINTS, total, provider_complete)


async def _fetch(ids, saved_session, email, password, remember_session, history_range=None):
    ids = validate_ids(ids)
    now = _now()
    if history_range is not None:
        if len(ids) != 1:
            raise ValueError("Select one history tracker")
        history_range = validate_history_range(*history_range, now)
    prior = parse_session(saved_session, now)
    if prior is None and not (email and password):
        return {"status": "sign_in_required"}
    trace = aiohttp.TraceConfig()
    trace.on_request_start.append(_origin_check)
    trace.on_request_redirect.append(_deny_redirect)
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=12, connect=6),
        connector=aiohttp.TCPConnector(ssl=ssl.create_default_context(cafile=certifi.where())),
        trust_env=False, trace_configs=[trace],
    ) as session:
        client = prior["clientUuid"] if prior else str(uuid4())
        expiry = prior["expiresAt"] if prior else None
        subject_digest = prior.get("ownerSubjectDigest") if prior else None
        headers = {"User-Agent": USER_AGENT, "tile_api_version": API_VERSION,
                   "tile_app_id": APP_ID, "tile_app_version": APP_VERSION, "tile_client_uuid": client}

        if prior:
            parsed = SimpleCookie()
            parsed.load(prior["cookie"])
            # Scope restored cookie jar to a single HTTPS origin. No requests to any other host.
            session.cookie_jar.update_cookies(parsed, response_url=URL(API_URL + "/"))

        async def request(method, endpoint, history_read=False, **kwargs):
            async with session.request(method, f"{API_URL}/{endpoint}", headers=headers, **kwargs) as resp:
                if resp.status == 401 or (resp.status == 403 and not history_read):
                    raise AuthExpired()
                # History may be a provider entitlement. A 403 or any other
                # rejection of this particular read is not a reason to try
                # another account, token, endpoint or registration.
                if history_read and resp.status in (403, 412):
                    raise HistoryNotAvailable()
                if history_read and resp.status != 200:
                    raise TileCloudError("History unavailable")
                resp.raise_for_status()
                # Limit decoded body size, including automatically decompressed
                # responses. Do not expose a raw response in exception/log data.
                body = bytearray()
                async for chunk in resp.content.iter_chunked(16_384):
                    if len(body) + len(chunk) > MAX_RESPONSE_BYTES:
                        raise TileCloudError("Response exceeds local limit")
                    body.extend(chunk)
                data = json.loads(body)
                if not isinstance(data, dict) or "result" not in data:
                    raise TileCloudError("Unexpected response")
                if data.get("result_code", 0) != 0 or (history_read and type(data.get("result_code")) is not int):
                    raise TileCloudError("Rejected response")
                return data["result"]

        if not prior:
            # Same normal client registration + password sign-in sequence as
            # the published upstream client. Never fetch unrelated details.
            await request("put", f"clients/{client}",
                          data={"app_id": APP_ID, "app_version": APP_VERSION, "locale": "en-GB"})
            login = await request("post", f"clients/{client}/sessions", data={"email": email, "password": password})
            if isinstance(login, dict):
                expiry = login.get("session_expiration_timestamp")
                subject_digest = owner_subject_digest(authenticated_subject(login), client)
            # No password used in subsequent requests.
            email = password = None

        # The normal published Tile inventory endpoint is the account
        # membership proof, not a location report's nested owned flag.
        members = enrolled_members(ids, await request("get", "tiles/tile_states"))
        scoped_ids = [value for value in ids if value in members]
        if history_range is not None:
            if not scoped_ids:
                return {"status": "unavailable", **({"sessionInvalidated": True} if prior else {})}
            if type(expiry) is int and expiry <= _now():
                return {"status": "sign_in_required"}
            start_ms, end_ms = history_range
            endpoint = f"tiles/location/history/{scoped_ids[0]}"
            try:
                data = await request("get", endpoint, history_read=True, allow_redirects=False,
                                     params={"aggregation": "False", "start_ts": start_ms, "end_ts": end_ms})
                rows, truncated, provider_points, provider_complete = parse_history(
                    scoped_ids[0], data, members, start_ms, end_ms)
                result = {"status": "ok", "history": rows, "truncated": truncated,
                          "providerPoints": provider_points, "providerComplete": provider_complete,
                          "rangeStart": start_ms, "rangeEnd": end_ms, "fetchedAt": _now()}
            except AuthExpired:
                raise
            except HistoryNotAvailable:
                result = {"status": "not_available"}
            except (TileCloudError, aiohttp.ClientError, TimeoutError, ValueError, OverflowError):
                result = {"status": "unavailable"}
            if remember_session:
                captured = capture_session(client, expiry, session.cookie_jar, scoped_ids, now, _now(),
                                           extra_endpoints=(endpoint,), owner_digest=subject_digest)
                if captured:
                    result["session"] = captured
                elif prior:
                    result["sessionInvalidated"] = True
            return result
        rows = []
        batteries = []
        device_infos = []
        unavailable_count = len(ids) - len(scoped_ids)
        authorised_details = 0
        for owned_id in scoped_ids:
            try:
                detail = await request("get", f"tiles/{owned_id}")
                fetched_at = _now()
                authorised_details += int(_owned_detail(owned_id, detail, members))
                row = parse_report(owned_id, detail, fetched_at, members)
                battery = parse_battery(owned_id, detail, fetched_at, members)
                if battery:
                    batteries.append(battery)
                info = parse_device_info(owned_id, detail, fetched_at, members, client, subject_digest)
                if info:
                    device_infos.append(info)
                if row:
                    rows.append(row)
                else:
                    unavailable_count += 1
            except AuthExpired:
                raise
            except (TileCloudError, aiohttp.ClientError, TimeoutError, ValueError):
                unavailable_count += 1

        result = {"status": "ok" if authorised_details else "unavailable", "reports": rows, "batteries": batteries, "deviceInfos": device_infos, "unavailableCount": unavailable_count}
        if remember_session:
            captured = capture_session(client, expiry, session.cookie_jar, scoped_ids, now, _now(),
                                       owner_digest=subject_digest) if scoped_ids else None
            if captured:
                result["session"] = captured
            elif prior:
                # We reached the service but the previous cookie is no longer
                # safely resumable (expired, removed, or no owned scope).
                # Never fall back to the stale encrypted copy. A transport
                # failure before this point does not invalidate a valid token.
                result["sessionInvalidated"] = True
        return result


def refresh_network_map(ids_json, session_json, email, password, remember_session):
    """Only JSON envelopes with sanitised rows and optionally scoped session, no logs."""
    try:
        async def bounded():
            return await asyncio.wait_for(
                _fetch(json.loads(ids_json), json.loads(session_json) if session_json else None,
                       email, password, bool(remember_session)), timeout=35)
        return json.dumps(asyncio.run(bounded()), allow_nan=False, separators=(",", ":"))
    except AuthExpired:
        return '{"status":"sign_in_required"}'
    except Exception:
        return '{"status":"unavailable"}'


def refresh_location_history(tileId, session_json, email, password, remember, start_ms, end_ms):
    """One explicitly requested owner history read (24h/7d/30d bounded by the
    caller and validated here); never polls, paginates or retries denials.

    Kotlin revalidates current local assignment and consent when accepting
    this scoped result. No coordinates, IDs or account data in diagnostics.
    """
    try:
        async def bounded():
            return await asyncio.wait_for(
                _fetch([tileId], json.loads(session_json) if session_json else None,
                       email, password, bool(remember), history_range=(start_ms, end_ms)), timeout=35)
        return json.dumps(asyncio.run(bounded()), allow_nan=False, separators=(",", ":"))
    except AuthExpired:
        return '{"status":"sign_in_required"}'
    except Exception:
        return '{"status":"unavailable"}'
