"""Official Tone catalogue metadata and selected-asset cache foundation.

The catalogue request uses only the legacy client headers already present in
the vendored cloud adapter. It never uses an app signing secret, account
cookie, email or password. Parsed output contains only the catalogue fields
needed by the ringtone chooser; unrelated provider data is discarded.

The optional downloader resolves a selected catalogue song for a product and
fetches only that song's ``fw_asset`` from the expected HTTPS asset host. It
uses no legacy/auth headers or cookies, refuses redirects, enforces timeout and
size limits, requires ``audio/tsong``, and writes atomically into a caller
supplied app-private cache directory. Assets are never bundled, rehosted,
logged, printed or sent to a tracker by this module.
"""
import asyncio
import hashlib
import json
import os
import re
import ssl
import tempfile
from urllib.parse import urlsplit
from uuid import uuid4

import aiohttp
import certifi
from owner_account import _deny_redirect, _origin_check
from tile_legacy_compat.cloud import (
    API_URL,
    API_VERSION,
    APP_ID,
    APP_VERSION,
    USER_AGENT,
)
from tile_legacy_compat.exceptions import TileCloudError

CATALOG_URL = f"{API_URL}/products"
ASSET_HOST = "assets.ctfassets.net"
ASSET_MEDIA_TYPE = "audio/tsong"
MAX_CATALOG_BYTES = 1024 * 1024
MAX_DOWNLOAD_BYTES = 4 * 1024 * 1024
MAX_SONGS = 512
MAX_PRODUCTS = 512
MAX_CAPABILITIES = 256
MAX_NAME = 200
MAX_PRODUCT_CODE = 100
MAX_ASSET_URL = 2048
MAX_INT = 2**31 - 1
DENSITIES = frozenset({"ldpi", "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"})
_LOCALE_RE = re.compile(r"^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$")
_CAPABILITY_KEY_RE = re.compile(r"^[a-z][a-z0-9_]{0,99}$")
_MEDIA_TYPE_RE = re.compile(
    r"^[a-z0-9][a-z0-9!#$&^_.+-]{0,63}/[a-z0-9][a-z0-9!#$&^_.+-]{0,63}$"
)


def _asset_url(value):
    if (
        not isinstance(value, str)
        or not 1 <= len(value) <= MAX_ASSET_URL
        or any(ord(char) < 33 or ord(char) > 126 for char in value)
        or "\\" in value
    ):
        raise TileCloudError("Unexpected catalogue asset URL")
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError as err:
        raise TileCloudError("Unexpected catalogue asset URL") from err
    if (
        parsed.scheme.lower() != "https"
        or parsed.username is not None
        or parsed.password is not None
        or parsed.hostname is None
        or parsed.hostname.lower() != ASSET_HOST
        or port not in (None, 443)
        or not parsed.path
        or parsed.path == "/"
    ):
        raise TileCloudError("Unexpected catalogue asset URL")
    return value


def _media_type(value):
    if not isinstance(value, str) or not 1 <= len(value) <= 200:
        return None
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        return None
    media = value.split(";", 1)[0].strip().lower()
    return media if _MEDIA_TYPE_RE.fullmatch(media) else None


def _parse_asset(value):
    if not isinstance(value, dict):
        raise TileCloudError("Unexpected catalogue asset")
    url = _asset_url(value.get("url"))
    content_type = _media_type(value.get("content_type"))
    if content_type is None:
        raise TileCloudError("Unexpected catalogue asset type")
    return {"url": url, "contentType": content_type}


def parse_catalogue(result):
    """Parse and minimise the unwrapped ProductCatalogResponse object."""
    if not isinstance(result, dict):
        raise TileCloudError("Unexpected catalogue response")
    last_modified = result.get("last_modified_timestamp", 0)
    if type(last_modified) is not int or not 0 <= last_modified <= (2**63 - 1):
        raise TileCloudError("Unexpected catalogue timestamp")
    raw_songs = result.get("songs")
    raw_products = result.get("products")
    if not isinstance(raw_songs, list) or len(raw_songs) > MAX_SONGS:
        raise TileCloudError("Unexpected catalogue songs")
    if not isinstance(raw_products, list) or len(raw_products) > MAX_PRODUCTS:
        raise TileCloudError("Unexpected catalogue products")

    songs = []
    seen_song_ids = set()
    for row in raw_songs:
        if not isinstance(row, dict):
            raise TileCloudError("Unexpected catalogue song")
        song_id = row.get("id")
        if (
            type(song_id) is not int
            or not 0 <= song_id <= MAX_INT
            or song_id in seen_song_ids
        ):
            raise TileCloudError("Unexpected catalogue song id")
        name = row.get("name")
        if not isinstance(name, str):
            raise TileCloudError("Unexpected catalogue song name")
        name = name.strip()
        if (
            not name
            or len(name) > MAX_NAME
            or any(ord(char) < 32 or ord(char) == 127 for char in name)
        ):
            raise TileCloudError("Unexpected catalogue song name")
        songs.append(
            {
                "id": song_id,
                "name": name,
                "fwAsset": _parse_asset(row.get("fw_asset")),
            }
        )
        seen_song_ids.add(song_id)

    products = []
    seen_codes = set()
    for row in raw_products:
        if not isinstance(row, dict):
            raise TileCloudError("Unexpected catalogue product")
        code = row.get("code")
        if not isinstance(code, str):
            raise TileCloudError("Unexpected catalogue product code")
        code = code.strip()
        if (
            not code
            or len(code) > MAX_PRODUCT_CODE
            or any(ord(char) < 33 or ord(char) > 126 for char in code)
            or code in seen_codes
        ):
            raise TileCloudError("Unexpected catalogue product code")
        raw_ids = row.get("songs")
        if raw_ids is None:
            raw_ids = []
        if not isinstance(raw_ids, list) or len(raw_ids) > MAX_SONGS:
            raise TileCloudError("Unexpected catalogue product songs")
        song_ids = []
        for song_id in raw_ids:
            if type(song_id) is not int or not 0 <= song_id <= MAX_INT:
                raise TileCloudError("Unexpected catalogue product song id")
            # Unknown references are dropped rather than inventing eligibility.
            if song_id in seen_song_ids and song_id not in song_ids:
                song_ids.append(song_id)
        capabilities = row.get("capabilities")
        if capabilities is None:
            can_program_songs = False
        else:
            if not isinstance(capabilities, dict) or len(capabilities) > MAX_CAPABILITIES:
                raise TileCloudError("Unexpected catalogue capabilities")
            for key, value in capabilities.items():
                if not isinstance(key, str) or not _CAPABILITY_KEY_RE.fullmatch(key):
                    raise TileCloudError("Unexpected catalogue capability")
                if type(value) is not bool:
                    raise TileCloudError("Unexpected catalogue capability")
            can_program_songs = capabilities.get("can_program_songs", False) is True
        products.append(
            {
                "code": code,
                "songIds": song_ids,
                "canProgramSongs": can_program_songs,
            }
        )
        seen_codes.add(code)

    return {
        "lastModifiedTimestamp": last_modified,
        "songs": songs,
        "products": products,
    }


parse_song_catalogue = parse_catalogue


def _validated_catalogue(catalogue):
    if (
        not isinstance(catalogue, dict)
        or not isinstance(catalogue.get("songs"), list)
        or not isinstance(catalogue.get("products"), list)
    ):
        raise TileCloudError("Unexpected catalogue")
    return catalogue


def programmable_song_intersection(catalogue):
    """Song IDs supported by every can_program_songs product.

    When a tracker product code is unavailable this is the conservative
    fallback: never infer support for a specific model. Returns sorted IDs.
    """
    catalogue = _validated_catalogue(catalogue)
    known_song_ids = {
        row.get("id")
        for row in catalogue["songs"]
        if isinstance(row, dict) and type(row.get("id")) is int
    }
    programmable = [
        row
        for row in catalogue["products"]
        if isinstance(row, dict) and row.get("canProgramSongs") is True
    ]
    if not programmable:
        return []
    common = None
    for product in programmable:
        raw_ids = product.get("songIds")
        if not isinstance(raw_ids, list):
            raise TileCloudError("Unexpected catalogue product songs")
        current = {
            value
            for value in raw_ids
            if type(value) is int and value in known_song_ids
        }
        common = current if common is None else common & current
    return sorted(common or ())


def eligible_songs(catalogue, product_code=None):
    """Return catalogue songs eligible for a product code.

    A present product code is honoured exactly: unknown or non-programmable
    products yield no songs. A missing/blank product code uses the conservative
    intersection across all programmable products instead of guessing a model.
    """
    catalogue = _validated_catalogue(catalogue)
    songs = [
        row
        for row in catalogue["songs"]
        if isinstance(row, dict) and type(row.get("id")) is int
    ]
    if product_code is None or (
        isinstance(product_code, str) and not product_code.strip()
    ):
        eligible_ids = set(programmable_song_intersection(catalogue))
    elif not isinstance(product_code, str):
        raise TileCloudError("Unexpected product code")
    else:
        wanted = product_code.strip()
        matches = [
            row
            for row in catalogue["products"]
            if isinstance(row, dict) and row.get("code") == wanted
        ]
        if len(matches) > 1:
            raise TileCloudError("Unexpected catalogue products")
        if not matches or matches[0].get("canProgramSongs") is not True:
            return []
        raw_ids = matches[0].get("songIds")
        if not isinstance(raw_ids, list):
            raise TileCloudError("Unexpected catalogue product songs")
        eligible_ids = {
            value
            for value in raw_ids
            if type(value) is int and any(song["id"] == value for song in songs)
        }
    return [row for row in songs if row.get("id") in eligible_ids]


resolve_eligible_songs = eligible_songs
songs_for_product = eligible_songs
intersection_song_ids = programmable_song_intersection
conservative_song_ids = programmable_song_intersection


def _validate_catalogue_request(locale, image_density, last_modified_timestamp):
    if not isinstance(locale, str) or not _LOCALE_RE.fullmatch(locale):
        raise ValueError("Invalid locale")
    if not isinstance(image_density, str) or image_density not in DENSITIES:
        raise ValueError("Invalid density")
    if (
        type(last_modified_timestamp) is not int
        or not 0 <= last_modified_timestamp <= (2**63 - 1)
    ):
        raise ValueError("Invalid timestamp")


async def fetch_catalogue(
    *, locale="en-GB", image_density="xxhdpi", last_modified_timestamp=0
):
    """Fetch and parse the official catalogue with only legacy headers."""
    _validate_catalogue_request(locale, image_density, last_modified_timestamp)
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
    params = {
        "last_modified_timestamp": str(last_modified_timestamp),
        "locale": locale,
        "image_density": image_density,
        "unpublished": "false",
    }
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=12, connect=6),
        connector=aiohttp.TCPConnector(
            ssl=ssl.create_default_context(cafile=certifi.where())
        ),
        cookie_jar=aiohttp.DummyCookieJar(),
        trust_env=False,
        trace_configs=[trace],
    ) as session:
        async with session.request(
            "get",
            CATALOG_URL,
            headers=headers,
            params=params,
            allow_redirects=False,
        ) as response:
            if response.status != 200:
                raise TileCloudError("Catalogue unavailable")
            body = bytearray()
            async for chunk in response.content.iter_chunked(16_384):
                if len(body) + len(chunk) > MAX_CATALOG_BYTES:
                    raise TileCloudError("Unexpected catalogue response size")
                body.extend(chunk)
            try:
                decoded = json.loads(bytes(body))
            except (ValueError, UnicodeDecodeError) as err:
                raise TileCloudError("Unexpected catalogue response") from err
            if not isinstance(decoded, dict) or "result" not in decoded:
                raise TileCloudError("Unexpected catalogue response")
            if type(decoded.get("result_code")) is not int or decoded["result_code"] != 0:
                raise TileCloudError("Catalogue request rejected")
            return parse_catalogue(decoded["result"])


def refresh_catalogue(locale="en-GB", image_density="xxhdpi"):
    """Kotlin/Chaquopy entry point returning a generic-status JSON envelope."""
    try:
        async def bounded():
            return await asyncio.wait_for(
                fetch_catalogue(locale=locale, image_density=image_density), timeout=20
            )

        catalogue = asyncio.run(bounded())
        return json.dumps(
            {"status": "ok", "catalogue": catalogue},
            separators=(",", ":"),
            ensure_ascii=True,
        )
    except Exception:
        return '{"status":"unavailable"}'


refresh_ringtone_catalogue = refresh_catalogue


async def _asset_origin_check(session, context, params):
    url = params.url
    if (
        url.scheme != "https"
        or url.host is None
        or url.host.lower() != ASSET_HOST
        or url.port not in (None, 443)
        or url.user is not None
        or url.password is not None
    ):
        raise TileCloudError("Unexpected asset endpoint")


def _prepare_cache_dir(cache_dir):
    if (
        not isinstance(cache_dir, str)
        or not cache_dir
        or "\x00" in cache_dir
        or not os.path.isabs(cache_dir)
    ):
        raise TileCloudError("Unexpected cache directory")
    root = os.path.realpath(cache_dir)
    if not os.path.isdir(root):
        raise TileCloudError("Unexpected cache directory")
    target = os.path.join(root, "ringtone-assets")
    if os.path.lexists(target):
        if os.path.islink(target) or not os.path.isdir(target):
            raise TileCloudError("Unexpected cache directory")
    else:
        try:
            os.mkdir(target, 0o700)
        except OSError as err:
            raise TileCloudError("Unexpected cache directory") from err
    resolved = os.path.realpath(target)
    if (
        resolved != target
        or os.path.commonpath([root, resolved]) != root
        or resolved == root
    ):
        raise TileCloudError("Unexpected cache directory")
    return resolved


def _write_private_file(asset_dir, final_path, data):
    fd = None
    temp_path = None
    try:
        fd, temp_path = tempfile.mkstemp(
            prefix=".ringtone-", suffix=".part", dir=asset_dir
        )
        os.chmod(temp_path, 0o600)
        stream = os.fdopen(fd, "wb")
        fd = None
        with stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp_path, final_path)
        temp_path = None
        try:
            os.chmod(final_path, 0o600)
        except OSError:
            pass
    finally:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass
        if temp_path is not None:
            try:
                os.unlink(temp_path)
            except OSError:
                pass


def _download_asset_metadata(asset):
    if not isinstance(asset, dict):
        raise TileCloudError("Unexpected asset metadata")
    url = _asset_url(asset.get("url"))
    raw_type = asset.get("contentType", asset.get("content_type"))
    if _media_type(raw_type) != ASSET_MEDIA_TYPE:
        raise TileCloudError("Unexpected asset type")
    return url


def _header(headers, name):
    if headers is None:
        return None
    try:
        value = headers.get(name)
        if value is not None:
            return value
        wanted = name.lower()
        for key, candidate in headers.items():
            if isinstance(key, str) and key.lower() == wanted:
                return candidate
    except AttributeError:
        return None
    return None


async def download_asset(asset, cache_dir, *, song_id=None, timeout_seconds=20):
    """Download one validated fw_asset into the app-private cache."""
    if song_id is not None and (
        type(song_id) is not int or not 0 <= song_id <= MAX_INT
    ):
        raise TileCloudError("Unexpected song id")
    if type(timeout_seconds) not in (int, float) or not 0 < timeout_seconds <= 60:
        raise TileCloudError("Unexpected asset timeout")
    url = _download_asset_metadata(asset)
    asset_dir = _prepare_cache_dir(cache_dir)
    if song_id is not None:
        filename = f"fw-{song_id}.tsong"
    else:
        filename = "fw-" + hashlib.sha256(url.encode("ascii")).hexdigest()[:16] + ".tsong"
    final_path = os.path.join(asset_dir, filename)

    trace = aiohttp.TraceConfig()
    trace.on_request_start.append(_asset_origin_check)
    trace.on_request_redirect.append(_deny_redirect)
    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=timeout_seconds, connect=6),
        connector=aiohttp.TCPConnector(
            ssl=ssl.create_default_context(cafile=certifi.where())
        ),
        cookie_jar=aiohttp.DummyCookieJar(),
        trust_env=False,
        trace_configs=[trace],
    ) as session:
        async with session.request(
            "get",
            url,
            headers={"Accept": ASSET_MEDIA_TYPE},
            allow_redirects=False,
        ) as response:
            if response.status != 200:
                raise TileCloudError("Asset unavailable")
            headers = response.headers
            content_type = _header(headers, "Content-Type")
            if _media_type(content_type) != ASSET_MEDIA_TYPE:
                raise TileCloudError("Unexpected asset type")
            declared = _header(headers, "Content-Length")
            if declared is not None:
                if (
                    not isinstance(declared, str)
                    or not declared.isascii()
                    or not declared.isdigit()
                ):
                    raise TileCloudError("Unexpected asset size")
                if int(declared) > MAX_DOWNLOAD_BYTES:
                    raise TileCloudError("Unexpected asset size")
            body = bytearray()
            async for chunk in response.content.iter_chunked(16_384):
                if len(body) + len(chunk) > MAX_DOWNLOAD_BYTES:
                    raise TileCloudError("Unexpected asset size")
                body.extend(chunk)
            if not body:
                raise TileCloudError("Unexpected asset size")
            _write_private_file(asset_dir, final_path, bytes(body))
            return {"songId": song_id, "path": final_path, "bytes": len(body)}


async def download_song_for_product(catalogue, product_code, song_id, cache_dir):
    """Resolve an eligible catalogue song, then download only its fw_asset."""
    if type(song_id) is not int or not 0 <= song_id <= MAX_INT:
        raise TileCloudError("Unexpected song id")
    songs = eligible_songs(catalogue, product_code)
    matches = [row for row in songs if row.get("id") == song_id]
    if len(matches) != 1:
        raise TileCloudError("Selected song not eligible")
    asset = matches[0].get("fwAsset")
    return await download_asset(asset, cache_dir, song_id=song_id)


def download_ringtone_asset(catalogue_json, product_code, song_id, cache_dir):
    """Kotlin/Chaquopy entry point for one explicitly selected eligible song."""
    try:
        if not isinstance(catalogue_json, str):
            raise TileCloudError("Unexpected catalogue")
        catalogue = json.loads(catalogue_json)
        if product_code is not None and not isinstance(product_code, str):
            raise TileCloudError("Unexpected product code")
        async def bounded():
            return await asyncio.wait_for(
                download_song_for_product(
                    catalogue, product_code, song_id, cache_dir
                ),
                timeout=35,
            )

        result = asyncio.run(bounded())
        return json.dumps(
            {"status": "ok", **result}, separators=(",", ":"), ensure_ascii=True
        )
    except Exception:
        return '{"status":"unavailable"}'
