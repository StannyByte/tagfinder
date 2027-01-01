"""Owner-side Tile sharing helpers with safe, offline-testable boundaries.

Routes and forms mirror the official Android package 2.147.0:
  * PUT    users/{userUuid}/user_tiles/{tileUuid}
      form: mode=INVITER, otherUserEmail
  * DELETE users/{userUuid}/user_tiles/{tileUuid}
      form body: otherUserEmail
  * POST   users/user_tiles/link_share_token      form: tile_uuid
  * POST   users/user_tiles/accept_tile_share     form: token

The APK declares extra signed headers on these routes, but that annotation is
not proof that the server rejects the ordinary owner session; legacy owner
headers have worked on similarly annotated routes. Invite and unshare are
therefore an explicit experimental path using the ordinary owner session, with
no fabricated signed headers and a single attempt per user action (no automatic
retry). Accepting a share link stays disabled because Tag Finder cannot enrol
or use shared trackers yet.

Read-only listing uses only the ordinary login / ``tiles/tile_states`` /
``tiles/{tileUuid}`` sequence already used by owner inventory. It parses
relationship metadata and recipient emails only from that owner detail, keeps
nothing on disk, and never emits account UUIDs, keys, emails or tokens in
errors or returned statuses. There is no logging in this module.

Unsharing is a cloud share removal only. It does not rotate the Tile's BLE
authorization secret or erase offline grants already held by a recipient.
"""
import asyncio
import json
import re
import ssl
import time
from uuid import uuid4

import aiohttp
import certifi
from owner_account import (
    MAX_INVENTORY_BYTES,
    _canonical_tile_id,
    _canonical_uuid,
    _deny_redirect,
    _origin_check,
    authenticated_subject,
    inventory_ids,
)
from tile_legacy_compat.cloud import (
    API_URL,
    API_VERSION,
    APP_ID,
    APP_VERSION,
    USER_AGENT,
)
from tile_legacy_compat.exceptions import TileCloudError


# Experimental owner-side invite/unshare through the ordinary owner session.
MUTATIONS_ENABLED = True
# Shared trackers cannot be enrolled (or used offline) by Tag Finder yet, so
# accepting a share link remains off regardless of the invite/unshare flag.
ACCEPT_SHARE_ENABLED = False

MAX_RELATIONSHIPS = 64
MAX_EMAIL_LENGTH = 254
MAX_LOCAL_LENGTH = 64
MAX_TOKEN_LENGTH = 2048
MAX_NAME_LENGTH = 100
MAX_RESPONSE_BYTES = MAX_INVENTORY_BYTES

OUTGOING_MODES = frozenset({"GRANTER", "INVITER"})
INCOMING_MODES = frozenset({"GRANTEE", "INVITEE"})

_EMAIL_RE = re.compile(
    r"^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@"
    r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
    r"(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"
)
_LOCAL_RE = re.compile(r"^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+$")


class SharingAuthError(TileCloudError):
    """Sign-in rejected or session expired (401/419)."""


class SharingForbidden(TileCloudError):
    """Provider refused access (403)."""


class SharingNotFound(TileCloudError):
    """Provider reported the resource or recipient was not found (404)."""


class SharingRejected(TileCloudError):
    """Provider rejected the request or returned a non-zero result code."""


def normalise_email(value):
    """Return a conservative ASCII recipient address, or None.

    The domain is lower-cased; the local part keeps its original case because
    RFC 5321 local parts are technically case-sensitive. Comparisons must use
    [same_email].
    """
    if not isinstance(value, str):
        return None
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        return None
    value = value.strip()
    if not 3 <= len(value) <= MAX_EMAIL_LENGTH or value.count("@") != 1:
        return None
    if any(ord(char) < 33 or ord(char) > 126 for char in value):
        return None
    local, domain = value.rsplit("@", 1)
    if (
        not 1 <= len(local) <= MAX_LOCAL_LENGTH
        or not _LOCAL_RE.fullmatch(local)
        or local.startswith(".")
        or local.endswith(".")
        or ".." in local
        or not _EMAIL_RE.fullmatch(value)
    ):
        return None
    labels = domain.split(".")
    if len(labels) < 2 or any(
        not label or len(label) > 63 or label.startswith("-") or label.endswith("-")
        for label in labels
    ):
        return None
    # Require a plausible alphabetic or punycode final label; single-letter
    # TLDs and numeric-only final labels are not valid account addresses here.
    tld = labels[-1]
    if len(tld) < 2 or not (
        tld.isalpha() or (tld.startswith("xn--") and len(tld) >= 6)
    ):
        return None
    return f"{local}@{domain.lower()}"


def same_email(left, right):
    return (
        isinstance(left, str)
        and isinstance(right, str)
        and left.strip().casefold() == right.strip().casefold()
    )


def normalise_token(value):
    """Validate an opaque share token without retaining or logging it."""
    if not isinstance(value, str):
        return None
    value = value.strip()
    if not 1 <= len(value) <= MAX_TOKEN_LENGTH:
        return None
    if any(ord(char) < 33 or ord(char) > 126 for char in value):
        return None
    return value


def _valid_title(detail):
    title = detail.get("name")
    return isinstance(title, str) and bool(title.strip()) and len(title.strip()) <= MAX_NAME_LENGTH


def owner_detail_valid(tile_id, member_ids, subject, detail):
    """Require exact current membership and positively matched owner evidence."""
    ident = _canonical_tile_id(tile_id)
    subject = _canonical_uuid(subject)
    if (
        ident is None
        or subject is None
        or ident not in member_ids
        or not isinstance(detail, dict)
        or _canonical_tile_id(detail.get("tile_uuid")) != ident
        or detail.get("tile_type") not in (None, "TILE")
        or not _valid_title(detail)
    ):
        return False
    if _canonical_uuid(detail.get("owner_user_uuid")) != subject:
        return False
    explicit_owned = detail.get("owned")
    if "owned" in detail and not explicit_owned is True:
        return False
    return True


def _user_email_index(detail):
    """Collect optional embedded user records keyed by canonical user UUID.

    The detail endpoint may omit user records entirely. When it provides a
    ``users`` map (or a group-embedded users map), only the id/email pair is
    used. Names, images and timestamps are discarded.
    """
    index = {}
    if not isinstance(detail, dict):
        return index
    sources = [detail.get("users")]
    group = detail.get("group")
    if isinstance(group, dict):
        sources.append(group.get("users"))
    for source in sources:
        if isinstance(source, dict):
            rows = list(source.items())
        elif isinstance(source, list):
            rows = [(None, row) for row in source]
        else:
            continue
        for key, row in rows:
            if not isinstance(row, dict):
                continue
            uid = _canonical_uuid(row.get("id"))
            if uid is None and isinstance(key, str):
                uid = _canonical_uuid(key)
            if uid is None:
                continue
            email = normalise_email(row.get("email"))
            if email is not None:
                index[uid] = email
    return index


def parse_relationships(detail, subject, tile_id=None):
    """Parse only sharing relationships for the authenticated subject's tile.

    Returns UI-safe dicts with direction, mode, pending flag and recipient email
    when the provider included it. Account UUIDs, relation IDs, keys and raw
    provider objects are never returned.
    """
    if not isinstance(detail, dict):
        raise TileCloudError("Unexpected sharing detail")
    subject = _canonical_uuid(subject)
    if subject is None:
        raise TileCloudError("Unexpected sharing subject")
    ident = _canonical_tile_id(tile_id if tile_id is not None else detail.get("tile_uuid"))
    if ident is None:
        raise TileCloudError("Unexpected sharing target")
    raw = detail.get("all_user_node_relationships")
    if raw is None:
        return []
    if isinstance(raw, dict):
        rows = list(raw.values())
    elif isinstance(raw, list):
        rows = raw
    else:
        raise TileCloudError("Unexpected sharing relationships")
    if len(rows) > MAX_RELATIONSHIPS:
        raise TileCloudError("Unexpected sharing relationships")

    emails = _user_email_index(detail)
    result = []
    seen = set()
    for row in rows:
        if not isinstance(row, dict):
            raise TileCloudError("Unexpected sharing relationship")
        node = _canonical_tile_id(row.get("node_id"))
        if node is not None and node != ident:
            continue
        if node is None:
            continue
        mode = row.get("mode")
        if not isinstance(mode, str):
            continue
        mode = mode.upper()
        if mode in OUTGOING_MODES:
            direction = "outgoing"
        elif mode in INCOMING_MODES:
            direction = "incoming"
        else:
            continue
        if _canonical_uuid(row.get("user_id")) != subject:
            continue
        other = _canonical_uuid(row.get("other_user_id"))
        email = emails.get(other) if other is not None else None
        dedupe = (direction, mode, email or other)
        if dedupe in seen:
            continue
        seen.add(dedupe)
        entry = {
            "direction": direction,
            "mode": mode,
            "pending": mode in ("INVITER", "INVITEE"),
        }
        if email is not None:
            entry["email"] = email
        result.append(entry)
    return result


def outgoing_emails(relationships):
    return {
        row["email"].casefold()
        for row in relationships
        if row.get("direction") == "outgoing" and isinstance(row.get("email"), str)
    }


async def _request_with_session(session, headers, method, endpoint, *, expect_json=True,
                                allow_not_found=False, allow_detail_denial=False, **kwargs):
    async with session.request(
        method, f"{API_URL}/{endpoint}", headers=headers, allow_redirects=False, **kwargs
    ) as response:
        if response.status in (401, 419):
            raise SharingAuthError("Authentication rejected")
        if response.status == 403:
            raise SharingForbidden("Provider refused request")
        if response.status == 404:
            if allow_not_found:
                return None
            if allow_detail_denial:
                return None
            raise SharingNotFound("Provider did not find resource")
        if allow_detail_denial and response.status == 412:
            return None
        if 300 <= response.status < 400:
            raise TileCloudError("Unexpected account redirect")
        if response.status == 429 or 500 <= response.status < 600:
            raise TileCloudError("Provider service unavailable")
        if response.status not in (200, 201, 204):
            raise SharingRejected("Provider rejected request")
        if response.status == 204:
            if expect_json:
                raise SharingRejected("Unexpected empty response")
            return None
        body = bytearray()
        async for chunk in response.content.iter_chunked(16_384):
            if len(body) + len(chunk) > MAX_RESPONSE_BYTES:
                raise TileCloudError("Unexpected account response size")
            body.extend(chunk)
        if not body:
            if expect_json:
                raise SharingRejected("Unexpected empty response")
            return None
        try:
            decoded = json.loads(bytes(body))
        except (ValueError, UnicodeDecodeError) as err:
            raise TileCloudError("Unexpected account response") from err
        if not isinstance(decoded, dict):
            raise TileCloudError("Unexpected account response")
        result_code = decoded.get("result_code")
        if type(result_code) is int and result_code != 0:
            raise SharingRejected("Provider rejected request")
        if "result" not in decoded:
            raise TileCloudError("Unexpected account response")
        if not expect_json:
            return None
        return decoded["result"]


async def _open_session(email, password, action, timeout=35):
    trace = aiohttp.TraceConfig()
    trace.on_request_start.append(_origin_check)
    trace.on_request_redirect.append(_deny_redirect)
    client = str(uuid4())
    headers = {
        "User-Agent": USER_AGENT,
        "tile_api_version": API_VERSION,
        "tile_app_id": APP_ID,
        "tile_app_version": APP_VERSION,
        "tile_client_uuid": client,
    }
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=12, connect=6),
        connector=aiohttp.TCPConnector(ssl=ssl.create_default_context(cafile=certifi.where())),
        trust_env=False,
        trace_configs=[trace],
    ) as session:
        async def request(method, endpoint, **kwargs):
            return await _request_with_session(session, headers, method, endpoint, **kwargs)

        await request(
            "put",
            f"clients/{client}",
            data={"app_id": APP_ID, "app_version": APP_VERSION, "locale": "en-GB"},
        )
        login = await request(
            "post",
            f"clients/{client}/sessions",
            data={"email": email, "password": password},
        )
        subject = authenticated_subject(login)
        if subject is None:
            raise SharingAuthError("Sign-in did not provide a subject")
        # Drop local credential references as soon as the login completes.
        email = password = None
        member_ids = frozenset(inventory_ids(await request("get", "tiles/tile_states")))
        return await asyncio.wait_for(action(request, subject, member_ids), timeout=timeout)


async def _owner_detail(request, tile_id, subject, member_ids):
    ident = _canonical_tile_id(tile_id)
    if ident is None or ident not in member_ids:
        return "invalid_target", None, None
    detail = await request("get", f"tiles/{ident}", allow_detail_denial=True)
    if detail is None:
        return "target_unavailable", None, None
    if not owner_detail_valid(ident, member_ids, subject, detail):
        return "not_owner", None, None
    return "ok", ident, detail


async def _list_action(request, subject, member_ids, tile_id):
    state, ident, detail = await _owner_detail(request, tile_id, subject, member_ids)
    if state != "ok":
        return {"status": state}
    return {"status": "ok", "sharing": parse_relationships(detail, subject, ident)}


async def _invite_action(request, subject, member_ids, tile_id, recipient):
    state, ident, detail = await _owner_detail(request, tile_id, subject, member_ids)
    if state != "ok":
        return {"status": state}
    relationships = parse_relationships(detail, subject, ident)
    if recipient.casefold() in outgoing_emails(relationships):
        return {"status": "already_shared"}
    try:
        await request(
            "put",
            f"users/{subject}/user_tiles/{ident}",
            data={"mode": "INVITER", "otherUserEmail": recipient},
            expect_json=False,
        )
    except SharingNotFound:
        # Official app treats 404 as the pending-invite path.
        return {"status": "invited"}
    return {"status": "ok"}


async def _unshare_action(request, subject, member_ids, tile_id, recipient):
    state, ident, detail = await _owner_detail(request, tile_id, subject, member_ids)
    if state != "ok":
        return {"status": state}
    relationships = parse_relationships(detail, subject, ident)
    if recipient.casefold() not in outgoing_emails(relationships):
        return {"status": "not_shared"}
    try:
        await request(
            "delete",
            f"users/{subject}/user_tiles/{ident}",
            data={"otherUserEmail": recipient},
            expect_json=False,
        )
    except SharingNotFound:
        return {"status": "not_shared"}
    return {"status": "ok"}


async def _accept_action(request, subject, member_ids, token):
    del subject, member_ids
    await request(
        "post",
        "users/user_tiles/accept_tile_share",
        data={"token": token},
        expect_json=False,
    )
    return {"status": "ok"}


def _json_result(result):
    return json.dumps(result, separators=(",", ":"), ensure_ascii=True)


def _auth_inputs(email, password):
    return isinstance(email, str) and email.strip() and isinstance(password, str) and password


def _run(action, timeout=45):
    """Run one foreground attempt. Failures never schedule or trigger a retry."""
    try:
        async def bounded():
            return await asyncio.wait_for(action(), timeout=timeout)

        result = asyncio.run(bounded())
        return _json_result(result)
    except SharingAuthError:
        return '{"status":"invalid_auth"}'
    except SharingForbidden:
        return '{"status":"forbidden"}'
    except SharingRejected:
        return '{"status":"rejected"}'
    except TileCloudError:
        return '{"status":"unavailable"}'
    except Exception:
        return '{"status":"unavailable"}'


def list_sharing_relationships(email, password, tile_id):
    """Read-only current sharing list from the owner's ordinary Tile session."""
    if not _auth_inputs(email, password) or _canonical_tile_id(tile_id) is None:
        return '{"status":"invalid_target"}'

    async def action():
        return await _open_session(
            email.strip(), password,
            lambda request, subject, ids: _list_action(request, subject, ids, tile_id),
        )
    return _run(action)


def invite_tile_share(email, password, tile_id, recipient_email):
    """Experimental single-attempt owner invite by recipient email."""
    recipient = normalise_email(recipient_email)
    if recipient is None:
        return '{"status":"invalid_email"}'
    if not _auth_inputs(email, password) or _canonical_tile_id(tile_id) is None:
        return '{"status":"invalid_target"}'
    if same_email(email, recipient):
        return '{"status":"self_share"}'
    if not MUTATIONS_ENABLED:
        return '{"status":"disabled"}'

    async def action():
        return await _open_session(
            email.strip(), password,
            lambda request, subject, ids: _invite_action(
                request, subject, ids, tile_id, recipient
            ),
        )
    return _run(action)


def unshare_tile_share(email, password, tile_id, recipient_email):
    """Experimental single-attempt cloud unshare by recipient email."""
    recipient = normalise_email(recipient_email)
    if recipient is None:
        return '{"status":"invalid_email"}'
    if not _auth_inputs(email, password) or _canonical_tile_id(tile_id) is None:
        return '{"status":"invalid_target"}'
    if same_email(email, recipient):
        return '{"status":"self_share"}'
    if not MUTATIONS_ENABLED:
        return '{"status":"disabled"}'

    async def action():
        return await _open_session(
            email.strip(), password,
            lambda request, subject, ids: _unshare_action(
                request, subject, ids, tile_id, recipient
            ),
        )
    return _run(action)


def accept_tile_share(email, password, token):
    """Share-token acceptance stays disabled because shared roles cannot enrol."""
    normalised = normalise_token(token)
    if normalised is None:
        return '{"status":"invalid_token"}'
    if not _auth_inputs(email, password):
        return '{"status":"invalid_target"}'
    if not MUTATIONS_ENABLED or not ACCEPT_SHARE_ENABLED:
        return '{"status":"accept_disabled"}'

    async def action():
        return await _open_session(
            email.strip(), password,
            lambda request, subject, ids: _accept_action(
                request, subject, ids, normalised
            ),
        )
    return _run(action)
